#!/usr/bin/env python3
"""Compare a lossless Android RGB QA image with verified upstream ncnn tensors."""
import argparse
import hashlib
from io import BytesIO
import json
import math
from pathlib import Path
import subprocess
import tempfile
from zipfile import BadZipFile, ZipFile

import numpy as np
from PIL import Image, ImageCms

ROOT = Path(__file__).resolve().parents[2]
ASSETS = ROOT / "app/src/main/assets"
HALO = 10


def hash_file(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def model_files(args):
    stem = "realesr-animevideov3-x" if args.mode == "anime" else "realesrgan-x4plus"
    graph_scale = args.scale if args.mode == "anime" else 4
    graph = ASSETS / "models" / (stem + (str(graph_scale) if args.mode == "anime" else "") + ".param")
    weights = ASSETS / "models" / (stem + ("4" if args.mode == "anime" else "") + ".bin")
    hashes = dict(line.split()[::-1] for line in (ASSETS / "notices/REAL-ESRGAN-MODELS.sha256")
                  .read_text().splitlines() if line.strip())
    for path in (graph, weights):
        if hashes[path.name] != hash_file(path):
            raise ValueError("Asset does not match upstream manifest: " + path.name)
    if args.apk:
        with ZipFile(args.apk) as app:
            for path in (graph, weights):
                delivered = hashlib.sha256(app.read("assets/models/" + path.name)).hexdigest()
                if delivered != hashes[path.name]:
                    raise ValueError("APK asset does not match upstream manifest: " + path.name)
    return graph, weights, graph_scale, {p.name: hashes[p.name] for p in (graph, weights)}


def rgb_png(path):
    with Image.open(path) as im:
        if im.format != "PNG" or im.mode not in {"RGB", "RGBA"}:
            raise ValueError(f"{path.name} is not an 8-bit RGB/RGBA lossless PNG")
        # Geometry/color management of the input must not be a hidden confounder.
        profile = im.info.get("icc_profile")
        if profile:
            description = ImageCms.getProfileDescription(ImageCms.ImageCmsProfile(BytesIO(profile)))
            if "srgb" not in description.lower().replace(" ", ""):
                raise ValueError(f"{path.name} ICC profile is not tagged sRGB: {description.strip()}")
        if im.getexif().get(274, 1) != 1:
            raise ValueError(f"{path.name} has nontrivial EXIF orientation")
        if im.mode == "RGBA" and im.getchannel("A").getextrema() != (255, 255):
            raise ValueError(f"{path.name} has non-opaque alpha; alpha is a separate QA check")
        return np.asarray(im.convert("RGB"), dtype=np.uint8)


def formula_lanczos(tile_tensor, x, y, out_w, out_h, src_w, src_h, pad):
    # Antialiased Lanczos3, centered at 2j+0.5. Clamp to the actual graph image,
    # not to padded reflection when evaluating the global image edge.
    step = np.arange(12)
    t = (step - 5.5) / 2
    weights = np.sinc(t) * np.sinc(t / 3)
    weights /= weights.sum()
    x_taps = (pad + 2 * np.arange(out_w)[:, None] - 5 + step).clip(
        max(0, pad - 4 * x), min(tile_tensor.shape[2] - 1, pad + 4 * (src_w - x) - 1))
    y_taps = (pad + 2 * np.arange(out_h)[:, None] - 5 + step).clip(
        max(0, pad - 4 * y), min(tile_tensor.shape[1] - 1, pad + 4 * (src_h - y) - 1))
    horizontal = (tile_tensor[:, :, x_taps] * weights).sum(axis=-1)
    return (horizontal[:, y_taps, :] * weights[None, None, :, None]).sum(axis=2)


def run_reference(args, pixels, graph, weights, graph_scale):
    h, w, _ = pixels.shape
    out = np.empty((h * args.scale, w * args.scale, 3), dtype=np.uint8)
    with tempfile.TemporaryDirectory(prefix="esr-quality-") as tmp:
        inp, feats = (Path(tmp) / s for s in ("input.rgb", "features.f32"))
        inp.write_bytes(pixels.tobytes())
        subprocess.run(
            [str(args.reference.resolve()), str(graph), str(weights), str(inp), str(w), str(h),
             str(graph_scale), str(args.tile), str(args.halo), str(feats)],
            check=True, timeout=args.timeout)
        with feats.open("rb") as f:
            for y in range(0, h, args.tile):
                th = min(args.tile, h - y)
                for x in range(0, w, args.tile):
                    tw = min(args.tile, w - x)
                    ph, pw = (th + 2 * args.halo) * graph_scale, (tw + 2 * args.halo) * graph_scale
                    packed = f.read(3 * ph * pw * 4)
                    if len(packed) != 3 * ph * pw * 4:
                        raise ValueError("Truncated host feature data")
                    tensor = np.frombuffer(packed, dtype="<f4").reshape(3, ph, pw)
                    if not np.isfinite(tensor).all():
                        raise ValueError("Host graph emitted non-finite values")
                    nhw = tensor.clip(0, 1)
                    pad = args.halo * graph_scale
                    aw, ah = tw * args.scale, th * args.scale
                    if graph_scale == args.scale:
                        crop = nhw[:, pad:pad + ah, pad:pad + aw]
                    else:
                        crop = formula_lanczos(nhw, x, y, aw, ah, w, h, pad)
                    ox, oy = x * args.scale, y * args.scale
                    out[oy:oy + ah, ox:ox + aw] = (crop.transpose(1, 2, 0).clip(0, 1) * 255
                                                   + .5).astype(np.uint8)
            if f.read(1):
                raise ValueError("Host feature data contains an unexpected tail")
    return out


def describe(diff):
    mae = float(diff.mean())
    mse = float(np.square(diff.astype(np.float64)).mean())
    return {"mae_8bit": mae, "max_abs_8bit": int(diff.max()),
            "p99_abs_8bit": float(np.percentile(diff, 99)),
            "exact_rgb_pixel_fraction": float(np.mean((diff == 0).all(axis=2))),
            "psnr_db": None if mse == 0 else 20 * math.log10(255 / math.sqrt(mse))}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--reference", required=True, type=Path, help="binary from build-reference.sh")
    p.add_argument("--mode", choices=["anime", "photo"], required=True)
    p.add_argument("--scale", choices=[2, 4], type=int, required=True)
    p.add_argument("--tile", type=int, default=64, help="tile recorded by the Android ncnn session")
    p.add_argument("--halo", type=int, default=HALO,
                   help="input pixels of reflection, 10 for the release CPU path")
    p.add_argument("--fixture", type=Path, required=True, help="original, opaque, sRGB PNG")
    p.add_argument("--apk", type=Path, help="optional app APK whose bundled graph and weight must match")
    p.add_argument("--expected", type=Path, help="optional destination for host RGB PNG")
    p.add_argument("--android", type=Path, help="lossless Android output PNG or raw interleaved .rgb")
    p.add_argument("--maximum-allowed-error", type=int,
                   help="optional explicit per-channel 8-bit threshold; nonzero exit on exceed")
    p.add_argument("--timeout", type=int, default=240, help="timeout for host-only inference")
    args = p.parse_args()
    if not (args.expected or args.android):
        p.error("Specify --expected and/or --android")
    if args.expected and args.android and args.expected.resolve() == args.android.resolve():
        p.error("Host expected output cannot overwrite the Android output")
    if args.expected and args.expected.resolve() == args.fixture.resolve():
        p.error("Host expected output cannot overwrite the input fixture")
    try:
        graph, weights, graph_scale, hashes = model_files(args)
        pixels = rgb_png(args.fixture)
        expected = run_reference(args, pixels, graph, weights, graph_scale)
        if args.expected:
            Image.fromarray(expected).save(args.expected)
        result = {"fixture_sha256": hash_file(args.fixture), "upstream_model_sha256": hashes,
                  "shape_hwc": expected.shape, "host_backend": "CPU", "tile": args.tile,
                  "halo_reflect101": args.halo, "graph_scale": graph_scale, "output_scale": args.scale}
        if args.apk:
            result["bundle_checked_sha256"] = hash_file(args.apk)
        if args.android is None:
            result["status"] = "host reference only; Android output not provided"
        else:
            if args.android.suffix.lower() == ".rgb":
                android = np.fromfile(args.android, dtype=np.uint8)
                if android.size != expected.size:
                    raise ValueError(f"Raw Android RGB has {android.size} bytes; expected {expected.size}")
                android = android.reshape(expected.shape)
            else:
                android = rgb_png(args.android)
            if android.shape != expected.shape:
                raise ValueError(f"Android shape {android.shape}, expected {expected.shape}")
            diff = np.abs(expected.astype(np.int16) - android.astype(np.int16))
            result["comparison"] = describe(diff)
            result["per_channel_mae_rgb_8bit"] = diff.mean(axis=(0, 1)).tolist()
            result["android_output_sha256"] = hash_file(args.android)
            # Two output pixels on each side of every interior tile edge.
            stride = args.tile * args.scale
            seam = np.zeros(diff.shape[:2], dtype=bool)
            for x in range(stride, diff.shape[1], stride):
                seam[:, x - 2:x + 2] = True
            for y in range(stride, diff.shape[0], stride):
                seam[y - 2:y + 2, :] = True
            if seam.any():
                result["mean_abs_at_interior_tile_edges"] = float(diff[seam].mean())
            if args.maximum_allowed_error is not None:
                result["maximum_allowed_error"] = args.maximum_allowed_error
                result["pass"] = int(diff.max()) <= args.maximum_allowed_error
        print(json.dumps(result, indent=2, ensure_ascii=False))
        return 1 if result.get("pass") is False else 0
    except (OSError, ValueError, KeyError, BadZipFile, ImageCms.PyCMSError, subprocess.SubprocessError) as e:
        print(json.dumps({"status": "not compared", "error": str(e)}, ensure_ascii=False))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
