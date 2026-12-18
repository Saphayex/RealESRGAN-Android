# Android/host numerical check

This test does not require a physical device, ADB, or a network by itself. It compares an image previously exported by the **test-only** `EsrgQa` instrument with independently prepared host inputs to the upstream ncnn graphs. A host reference by itself is not an Android test.

Use the **Linux host** ncnn SDK 20250503 (not the Android library) and Python + NumPy + Pillow.

```sh
# Run at the project root. Here qa-pulled/outputs contains the instrument's files.
bash tests/compare/build-reference.sh /path/to/ncnn-20250503-ubuntu-2204 /tmp/esr-host-reference
python3 tests/compare/compare.py --reference /tmp/esr-host-reference \
  --mode anime --scale 4 --fixture tests/fixtures/esr-tile.png \
  --apk dist/RealESRGAN-1.0.0-x86_64.apk \
  --android qa-pulled/outputs/anime-4x-esr-tile.png --maximum-allowed-error 1
```

Use `esr-color.png` for `anime-2x-esr-color.png`, `anime-4x-esr-color.png`, `photo-2x-esr-color.png` and `photo-4x-esr-color.png`. `--expected` can save the host PNG; providing only that option prints “host reference only.” `--android` accepts a lossless PNG or tightly packed RGB888 `.rgb` in row order. The opaque input is read in RGB order; nontrivial source orientation and non-sRGB color are not treated as model error. The script checks the SHA-256 of both graph and weights, uses CPU ncnn, builds 10-pixel reflect101 halos, crops at the exact integer native graph scale and rounds to RGB8. Photo 2× runs the official 4× graph followed by the application's edge-clamped, antialiased Lanczos3 reduction. The host runner supplies float graph tensors; it doesn't invoke the app's JNI.

The CPU instrument forces tile 64. Report backend separately from the QA logs; use `--tile` for any non-64 Android run and first verify its actual tile. MAE, maximum absolute error, p99, exact-pixel share, per-channel MAE, PSNR, and interior tile-edge average are emitted; optionally choose a per-channel maximum error appropriate to the backend. `null` PSNR with zero error means mathematically infinite PSNR. Host-only checks and mismatches are visibly distinct. A passing CPU result cannot establish target Adreno FPS, utilization, or driver compatibility. A GPU session can use FP16 storage, so a CPU tolerance is not a pre-defined GPU tolerance.

This check does **not** verify PNG alpha interpolation, Android EXIF/ICC decoding, lossy JPEG encoding, architecture-specific runtimes, upstream PyTorch-vs-ncnn agreement, or subjective input quality. A match with the tiled host is not a claim that tiles are identical to full-image inference. For a separate host-only boundary probe, compare a normal reference with one large enough to cover the fixture in a single tile, with the same boundary halo. `--halo` defaults to 10 and is also available for that exploration.
