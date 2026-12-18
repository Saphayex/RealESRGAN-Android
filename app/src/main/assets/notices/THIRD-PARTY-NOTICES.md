# Third-party components and model provenance

## Real-ESRGAN models

The bundled `.param` and `.bin` files are unchanged from the upstream
[xinntao/Real-ESRGAN NCNN Vulkan 2022-04-24 release archive](https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-ubuntu.zip)
(release tag `v0.2.5.0`). Archive SHA-256:
`e5aa6eb131234b87c0c51f82b89390f5e3e642b7b70f2b9bbe95b6a285a40c96`.
The exact bundled file hashes are in `REAL-ESRGAN-MODELS.sha256`.

| Preset | Upstream graph | Bundled weights | Effective operation |
| --- | --- | --- | --- |
| Photo (4× neural) | `realesrgan-x4plus.param` | `realesrgan-x4plus.bin` | RealESRGAN_x4plus general-image restoration and 4× super-resolution |
| Photo (2× export) | `realesrgan-x4plus.param` | `realesrgan-x4plus.bin` | Same 4× neural model with resampling to the requested 2× output; not the independent RealESRGAN_x2plus weights |
| Anime (2×) | `realesr-animevideov3-x2.param` | `realesr-animevideov3-x4.bin` | animevideov3 4× neural network with the upstream graph's final bicubic half-size stage |
| Anime (4×) | `realesr-animevideov3-x4.param` | `realesr-animevideov3-x4.bin` | animevideov3 native 4× output |

The original animevideov3 2×, 3×, and 4× `.bin` files in the upstream archive
are byte-for-byte identical; the app bundles one copy. The original graph
input and output blob names are `data` and `output`.

[Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) is copyright (c) 2021,
Xintao Wang (BSD 3-Clause; `Real-ESRGAN-LICENSE.txt`). See the upstream
[model zoo](https://github.com/xinntao/Real-ESRGAN/blob/master/docs/model_zoo.md)
for models, and the associated
[NCNN Vulkan port](https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan) by Xintao
Wang and nihui (MIT; `Real-ESRGAN-ncnn-vulkan-LICENSE.txt`) for the native
packaging and reference inference implementation.

## Inference runtime

The Android inference runtime uses
[Tencent ncnn release 20250503](https://github.com/Tencent/ncnn/releases/tag/20250503).
The associated BSD 3-Clause and third-party notices are reproduced in
`ncnn-20250503-LICENSE.txt`. This app is an independent Android frontend;
it is not endorsed by the upstream authors.

The Vulkan build links the glslang libraries bundled with that ncnn release.
The corresponding [glslang submodule revision](https://github.com/nihui/glslang/tree/a9ac7d5f307e5db5b8c4fbf904bdba8fca6283bc)
is recorded with its notices in `glslang-LICENSE.txt`.

## Integrity check

From the app assets directory or an extracted APK:

```sh
cd models
sha256sum -c ../notices/REAL-ESRGAN-MODELS.sha256
```
