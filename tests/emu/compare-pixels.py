#!/usr/bin/env python3
"""Compare decoded RGB pixels, optionally isolating internal tile seams."""
import argparse
import json
from pathlib import Path

import numpy as np
from PIL import Image

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("reference", type=Path)
p.add_argument("candidate", type=Path)
p.add_argument("--tile-step", type=int, default=0, help="tile width in *output* pixels")
p.add_argument("--seam-margin", type=int, default=4, help="pixels each side of tile boundary")
p.add_argument("--difference-image", type=Path, help="RGB absolute difference, magnified 8x")
args = p.parse_args()

a = np.array(Image.open(args.reference).convert("RGB"), dtype=np.int16)
b = np.array(Image.open(args.candidate).convert("RGB"), dtype=np.int16)
if a.shape != b.shape:
    raise SystemExit(f"dimension mismatch: {a.shape} vs {b.shape}")
delta = np.abs(a - b)

def stats(values):
    rms = float(np.sqrt(np.mean(values.astype(np.float64) ** 2)))
    return {
        "mae_rgb": float(values.mean()),
        "p99_abs_channel": float(np.percentile(values, 99)),
        "max_abs_channel": int(values.max()),
        "exact_rgb_pixel_fraction": float((values == 0).all(axis=-1).mean()),
        "psnr_db": float(20 * np.log10(255 / rms)) if rms else None,
    }

data = {
    "reference": str(args.reference),
    "candidate": str(args.candidate),
    "width": a.shape[1],
    "height": a.shape[0],
    "identical_rgb": bool(np.all(delta == 0)),
    "whole": stats(delta),
}
if args.tile_step > 0:
    h, w = a.shape[:2]
    mask = np.zeros((h, w), dtype=bool)
    for x in range(args.tile_step, w, args.tile_step):
        mask[:, max(0, x - args.seam_margin):x + args.seam_margin] = True
    for y in range(args.tile_step, h, args.tile_step):
        mask[max(0, y - args.seam_margin):y + args.seam_margin, :] = True
    data["seam"] = stats(delta[mask]) if mask.any() else None
    data["off_seam"] = stats(delta[~mask]) if (~mask).any() else None
if args.difference_image:
    Image.fromarray(np.clip(delta * 8, 0, 255).astype(np.uint8), "RGB").save(args.difference_image)
print(json.dumps(data, indent=2, ensure_ascii=False))
