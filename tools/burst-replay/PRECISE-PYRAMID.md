# Precise pyramid alignment

The precise pyramid is now the default for accurate Halide alignment when a valid
shot/read noise model is provided before the reference pyramid. The existing
`Halide accurate subpixel` switch remains enabled by default. There is no new
experiment switch, no denser motion grid, and no change to CFA reconstruction.
Gyro, the optional global coarse seed and dense flow refinement keep their
existing defaults and separate paths.

## What changed

The old 8-bit pyramid repeatedly rounded away faint structure and fractional
motion. The selected recipe retains three fractional encoded bits in a u16
pyramid (Q3), downsamples with separable `[1,4,6,4,1]/16`, searches half-texel
candidates at the coarsest level, and performs three bounded Gauss–Newton steps
at levels 4, 3 and 2. The intermediate 3×3 searches carry fractional parent shifts.
At the finest level, a weak/flat fit can retain the parent fraction when its
integer seed wins instead of snapping it back to a four-raw-pixel plateau.
The existing coupled final fit and 3×3 vector median remain.

Refinement requires measurable texture above propagated noise, a conditioned
normal matrix, and a lower matching cost before acceptance. The small Gaussian
shift-score preference remains noise/texture gated. Variance propagation includes
the 2×2 CFA average, sqrt encoding, exposure scaling and the exact squared kernel
norm after each repeated five-tap downsample. Matching scores are converted back
to the original encoded units so the existing significance thresholds retain
their scale. The five-tap filter affects alignment inputs only, not merged raw
samples. Coarsest search still spans ±4 texels; intermediate spatial search
radii and output vector density are unchanged.

Both new ARM libraries are added alongside the existing ones. JNI retains the old
u8 reference pyramid for invalid/missing/overflowing model fallback and the dense
path. Supplying a model only after reference preparation retains the previous u8
noise-aware scorer. Normal ESD4D bursts supply it beforehand and use the precise
recipe. For 4096×3072, the additional persistent reference buffers total 13,931,688
bytes (13.29 MiB); per-frame workspace also increases.

## Accuracy checks

Held-out analytic CFA set: 264 independently sampled/noised pairs, 22 scenes,
seeds 3101–3112, 1536×1024. Ground-truth displacement is independent of the
aligner's resampling. Same output grid and vector median for both variants.
Numbers below are mean endpoint error in raw pixels, averaged over seeds.

| Scene | Previous default | Precise pyramid |
| --- | ---: | ---: |
| clean fractional | 0.160 | 0.118 |
| day noise | 0.130 | 0.097 |
| night noise | 0.187 | 0.152 |
| high noise | 0.359 | 0.306 |
| rotation | 0.132 | 0.102 |
| zoom | 0.132 | 0.101 |
| object motion | 0.132 | 0.094 |
| repetitive | 11.965 | 6.677 |
| flat patch | 0.949 | 0.223 |
| flat static | 0.002 | 0.000 |
| large shift | 0.112 | 0.081 |
| static noise | 0.048 | 0.048 |
| oriented | 28.022 | 17.571 |
| fine texture | 0.439 | 0.276 |
| dim low contrast | 4.256 | 0.938 |
| large object motion | 6.805 | 3.218 |
| dim oriented | 5.583 | 5.093 |
| dim repetitive | 7.899 | 5.856 |
| dim flat static | 0.107 | 0.020 |
| dim object motion | 6.923 | 4.270 |
| near black | 4.691 | 4.617 |
| dim rotation | 0.674 | 0.584 |

These averages do not mean every tile or pair improves. The largest individual
regression is +1.491 px on dim directional seed 3107; some repetitive and near-black
pairs also regress. Strong periodic/aperture ambiguities remain. The full CSV and
individual regressions are retained in `outputs/precision-pyramid/heldout.csv`
and `accuracy-summary.json`.

A separate 176-pair check uses half/double noise variance (seeds 4101–4104).
Most improvements remain, but underestimated noise worsens dark-flat mean drift
from 0.129 to 0.422 px and dim repetitive error from 3.151 to 3.408 px. With double
noise, dark-flat drift improves from 0.114 to 0.013 px, while near-black error
slightly worsens from 5.222 to 5.249 px. A reasonably calibrated model is still
important; this is not a universal solution for unobservable motion.

On the phone, known-motion JNI tests at 1024×768 and 1000×756 passed with the same
grid and finite outputs: **0.15487 → 0.11337 raw-pixel mean error**. Invalid-model
fallback, legacy dense refinement, fractional-vector CFA merge and existing
subpixel checks also passed. The first JNI fixture consisted mainly of periodic
sinusoids and failed an absolute 0.5 px requirement for both algorithms
(30.56/22.00 px). It was replaced with identifiable multiscale continuous texture
for the ABI/known-motion test; periodic stress cases remain in the held-out set.
Both test logs are retained, including the failed first fixture.

A direct comparison of the compiled ARM result against the selected host recipe
on dark frame 4 gives mean difference **0.000003 raw pixels**, maximum 0.000196,
after the same median. This verifies that the phone is executing the selected
recipe, rather than merely reproducing it with a host alignment override.

## Full merge comparisons

All three bursts completed using native phone alignment and the production Photon
merge: dark 22 frames, bright tester 25 frames, outdoor 9 frames. Fixed matching
noise profiles and merge options were preserved: residual fusion 0.5, joint green,
conservative temporal hot-pixel repair, cubic CFA sampling, no gyro/dense/global
refinement. This change does not enable the separate merge options by default.
The dark diagnostic preview used host fields before temporal hot-pixel repair;
the final native replay aligns the repaired frames, so tiny output differences
are expected. The preferred texture recovery remains in the native result.

Final comparisons include the full CPU-compatible Jamy-L alignment **and merge**,
using the previously validated pinned reference and matching noise profile.
Photon outputs use production AMaZE with the same WB/display transform, no added
sharpening/denoising. Jamy-L supplies its own reconstructed camera RGB. These are
visual real-burst comparisons without clean ground truth, not proof of general
superiority over Jamy-L.

- [Dark texture at 1140,3505](outputs/precision-pyramid/final-merge-1140-3505.png)
- [Dark texture at 1482,3734](outputs/precision-pyramid/final-merge-1482-3734.png)
- [Previous maze location](outputs/precision-pyramid/final-merge-1307-1692.png)
- [Bright detail](outputs/precision-pyramid/bright-detail900.png) and [flat area](outputs/precision-pyramid/bright-flat1446.png)
- [Outdoor roof](outputs/precision-pyramid/precise-control-roof.png), [branches](outputs/precision-pyramid/precise-control-branches.png), [sky](outputs/precision-pyramid/precise-control-sky.png)
- 1× CFA DNGs: [dark](outputs/dark-130552/precise-pyramid.dng), [bright](outputs/tester-095726/precise-pyramid.dng), [outdoor](outputs/precise-pyramid.dng)

The bright and outdoor controls have similar visible detail and no obvious new
large artifacts in the inspected crops; their pixels are no longer identical to
the old algorithm. DNGs preserve camera calibration and CFA geometry. The dark
DNG passes ExifTool validation and exactly matches the merged CFA through LibRaw
and TIFF decoding.

## Device cost

Xiaomi 13 Ultra, eight Halide workers. Forty interleaved warm calls using the
same 4096×3072 dark pair, with reference preparation outside the timed region:

| Alignment per alternative frame | Median | P10–P90 |
| --- | ---: | ---: |
| Previous default | 19.56 ms | 18.72–21.35 ms |
| Precise pyramid | 38.43 ms | 37.15–40.33 ms |

The alignment kernel is about 18.87 ms slower per frame. It is not cost-neutral.
Full 22-frame ESD4D timing, three measured runs per version in A-B-B-A-A-B order,
with warm-ups excluded after installation and no diagnostic readbacks:

| Entire burst | Median | Observed range |
| --- | ---: | ---: |
| Previous default | 6.177 s | 6.015–6.355 s |
| Precise pyramid | 6.638 s | 6.573–7.827 s |

Median overhead is **0.461 s / 7.47%**. The slower final candidate run is included,
not discarded. Three runs do not establish a precise latency bound. Timings
include the existing GPU readback and exclude input DNG decoding/output encoding.
All measured outputs are byte-identical to their corresponding quality replay.
The final installed APK is the precise build; replay restores preferences.

## Build, reproduce and revert

Halide recipe: `coupled_q3_five_cs2_carry_cr3_inherit_cgauss64_model_texturegate`.
From `/mnt/B/AndroidStudioProjects/halide-align`:

```sh
cmake --build build --target align_accuracy alignburst_generator
build/align_accuracy coupled_cgauss64_model_texturegate,coupled_q3_five_cs2_carry_cr3_inherit_cgauss64_model_texturegate 1536 1024 3101 12 3 22
build/alignburst_generator -g alignburst_base_precise_f16 -f alignburst_base_precise_f16 -o build/android -e static_library,c_header target=arm-64-android
build/alignburst_generator -g alignburst_f16_precise -f alignburst_f16_precise -o build/android -e static_library,c_header target=arm-64-android coarse_prior=256
```

The Android CMake recipe also generates both libraries. Copy their `.a/.h` files
to Photon's `app/src/main/cpp/halide/arm64-v8a/`; existing legacy libraries need not
be replaced. Build Photon with `:app:packageDebug :app:packageDebugAndroidTest`.
`tests/precise_bench.cpp` records the interleaved ARM timing. All trial source,
inputs, flow fields, per-run output hashes and APKs are retained under
`outputs/precision-pyramid/`. Replays select the new default automatically;
`--alignment-noise-scale 0` invokes the pre-noise-aware fallback, **not** the
immediately preceding Gaussian default. Use `baseline.apk` for that exact A/B.

The instrumentation startup crash encountered during testing was separate from
alignment: test libraries leaked into the main APK and mismatched the runner.
They now stay in androidTest, with runner 1.7.0 matching the test dependency set.
That build fix is isolated in `../../instrumentation-dependencies.patch`.

The alignment change is isolated in `../../halide-precise-pyramid.patch` and
`/mnt/B/AndroidStudioProjects/halide-align/precise-pyramid.patch`. Reverse the
precise patches before older alignment patches. From the respective project:

```sh
git apply --reverse --check halide-precise-pyramid.patch
git apply --reverse halide-precise-pyramid.patch
# In halide-align (which need not be a Git repository):
git apply --reverse --check precise-pyramid.patch
git apply --reverse precise-pyramid.patch
```

The patches preserve unrelated working-tree changes. Build/reinstall after
reverting; retained APKs and evidence are not removed by the patches.
