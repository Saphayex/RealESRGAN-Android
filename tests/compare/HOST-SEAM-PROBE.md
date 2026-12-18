# Host-only boundary sensitivity probe

This is a stress probe, not an expected-output assertion on Android, a subjective
photo-quality score, or an iQOO performance claim. All results use the verified
upstream graph and weights with ncnn 20250503, host x86-64 CPU, RGB8 output.

### Photo official 4× graph

Input: crop `(42, 39, 171, 138)` from `tests/fixtures/esr-tile.png` (Pillow
coordinates; 129×99). It is a synthetic sharp edge and stripe fixture, not a
natural-image corpus. The 64-input-pixel tile run uses 6 tiles. Its control is
one block spanning the entire fixture, obtained with `--tile 256`. Each
control uses the **same** 10, 16, or 24-pixel global reflection halo as its
tiled case, so the comparison does not count a changed global boundary condition.
The seam band is four output pixels on each side of every internal boundary.

| Halo (input px) | Whole MAE (8-bit) | Seam MAE (8-bit) | Seam P99 / max (8-bit) | Total padded input px | Median host process s |
|---:|---:|---:|---:|---:|---:|
| 10 (default) | 0.670 | 1.204 | 9 / 35 | 26,271 | 3.681 |
| 16 | 0.435 | 0.846 | 6 / 25 | 36,675 | 5.435 |
| 24 | 0.263 | 0.583 | 4 / 14 | 53,235 | 8.298 |

Host process times in cohort order: 10 px [3.427, 4.087, 3.681] s; 16 px
[5.538, 5.435, 5.294] s; 24 px [8.570, 8.198, 8.298] s. One run per halo in
each rotation (10,16,24), (16,24,10), (24,10,16). Times include process/model
startup and writing raw tile tensors; they are not Java battery/run time, not
batch-throughput figures, and not target GPU results. For full-sized 64px
tiles away from remainder edges, padded input area grows 30.6% at halo 16
and 77.8% at halo 24 versus halo 10.

Anime 4×, same tile dimensions and default halo 10, used a different crop
`(0, 0, 251, 193)` from the same fixture. Tiled vs single-block MAE is
0.030 across the image and 0.178 at the seam band; max is 4 in 8-bit RGB.

For batch-first use, retain the faster default. If seam artifacts are visible
in representative photos on the target phone, test 96/128-size tiles when
memory allows and a photo-only 16px high-quality option before choosing a new
default. A matching tiled Android/host result alone would not establish
whole-image equivalence.
