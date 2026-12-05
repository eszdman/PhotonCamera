# Noise-dependent Gaussian scores and wider coarse search

**Historical experiment, superseded by [DEFAULT-ALIGNMENT.md](DEFAULT-ALIGNMENT.md).**
The two switches described below have been removed. Accurate alignment now uses
the Gaussian automatically with an additional texture-versus-noise guard; the
wider-search kernel is no longer shipped in the app. These results describe the
earlier implementation, not the current default.

This experiment keeps Photon’s existing output grid, CFA resampler, residual
fusion, robustness and AMaZE preview. Gyro and optional flow refinement are off.
The default accurate aligner is unchanged when the new switches are off.

In **ESD4D → Alignment**, both new switches default **off**:

- **Halide Gaussian score prior**: weak Gaussian preference around the inherited
  shift, applied to candidate-shift scores where the noise model makes the score
  ambiguous. Requires accurate subpixel and flow refinement off.
- **Halide wider coarse search**: ±4 instead of ±1 at level 3 (raw/16). Level 4
  already searches ±4; levels 2 and 1 still search ±1. The finest grid stays
  32 raw pixels. Requires accurate subpixel and flow refinement off.

The existing **Halide global coarse seed** remains a separate switch. All main
comparisons below leave it off. Neither new switch changes the merge shader.

## Noise model and downsampling

ESD4D supplies its aggregate calibrated `S,O` from `rawNoiseS/rawNoiseO`, before
merge-strength inflation: input variance is `S*signal + O`. Capture binning,
when used, is already reflected in `NoiseModeler`; `createF16` normalizes without
resizing. Halide consumes that full input raw buffer and creates its own pyramid.

For a source exposure normalization `e = 1/white`, JNI supplies the combined
reference/source coefficients `S_pair = S*(1+e)` and `O_pair = O*(1+e²)`.
This assumes a common burst noise model; it does not newly model per-frame ISO.

Halide propagates variance through the 2×2 CFA average and sqrt encoding. At
normalized local signal `v`, the first-order encoded pair variance is
`255²/16 * (S_pair + O_pair/v)`. A noise-dependent floor on `v` avoids the sqrt
singularity near black. Tile brightness uses 16 samples from the existing
reference pyramid, not a new filtered image.

For pyramid level `l`, let `n = 2^l`. The effective repeated `[1,2,1]/4` kernel is
triangular. Its **2D variance gain** is `((2*n²+1)/(3*n³))²`. This accounts for
correlations introduced by previous levels; multiplying the single-step gain
at every level would underestimate the remaining noise.

| Level | Gain relative to encoded level 0 |
| --- | ---: |
| 0 | 1 |
| 1 | 0.140625 |
| 2 | 0.0295410 |
| 3 | 0.00705338 |
| 4 | 0.00174290 |

`validate_alignment_noise.py` independently simulates the filtering; all five
measured gains were within 2% of the formulas. Its separate quantized/raw test
also records deviations due to clipping, sqrt nonlinearity and integer rounding.
This is a physical-noise approximation, not an exact covariance model for every
scene or a calibrated probability of a match being wrong.

The Gaussian weight is zero below one encoded variance unit, a conservative
pyramid-quantization floor. It also fades away when a candidate clearly beats
the predicted shift. Its maximum score penalty is 64 SAD units, with sigma one
candidate displacement. Gaussian values are compile-time constants; there is no
per-candidate exponential. The score statistics share one parallel row job per
level to reduce scheduling overhead.

The original hard seed gate already biases the matcher toward its prediction.
Stacking another penalty on it made noisy fractional motion worse. The final
version smoothly replaces that gate only in noisy, ambiguous tiles:

`adjusted_cost(d) = SAD(d) + 64*w*(1-exp(-distance_to_seed²/2))`

A candidate must beat the seed after the remaining original gate `M*(1-w)`.
`w=0` gives exactly the existing integer decision and tie behavior. The final
coupled subpixel fit still uses the original image costs.

## Controlled accuracy tests

Final held-out set: 96 independently sampled/noised analytic CFA pairs,
1536×1024, seeds 2501–2506 across 16 scenes. Five timed repeats per case; same
median-filtered field and grid. Error below is in raw pixels against the known
motion, not against Jamy-L.

| Scene | Existing | Gaussian | Wider | Both |
| --- | ---: | ---: | ---: | ---: |
| High noise, mean error | 0.361 | 0.347 | 0.361 | 0.347 |
| Dim low contrast, mean error | 4.125 | 3.840 | 4.131 | 3.843 |
| Dim low contrast, fraction >2px | 41.72% | 38.90% | 41.79% | 38.98% |
| Large local-object motion, mean error | 6.992 | 6.992 | 4.138 | 4.138 |
| Large local-object motion, fraction >2px | 18.34% | 18.34% | 8.41% | 8.41% |
| Clean fractional shift, mean error | 0.159 | 0.159 | 0.159 | 0.159 |
| Directional pattern, mean error | 44.29 | 44.29 | 72.50 | 72.50 |

The directional case is a significant limitation: both versions choose an
incorrect periodic/aperture match, and the wider search can move farther along
it. This is why wider search is not enabled by default. Gaussian alone gives a
small improvement, not a solution for bad coarse hypotheses.

Development also tried ±2 at raw/16 and wider search at raw/8. Raw/16 ±4
recovered much more of the tester’s second region than ±2. Expanding raw/8
brought no further benefit at the two reported dark-burst points, so the shipped
switch uses only the cheaper raw/16 expansion. A stronger global-guided Gaussian
was evaluated but is not the implemented centered prior.

## Real burst and merge comparison

Dark tester burst: `IMG_20261113_130552`, 22 frames, original first embedded noise
profile, residual fusion 0.5, corrected robustness, joint green and temporal
hot-pixel correction enabled. Input to the actual phone matcher includes hot-
pixel repair. Each variant uses the same merge and produces **1× CFA** output.

On the actual phone atlas, over all 21 source frames and a 5×5 tile neighborhood:

| Upright point | Existing | Gaussian | Wider | Both |
| --- | ---: | ---: | ---: | ---: |
| (1140,3505), median difference from Jamy-L | 43.46px | 43.72px | 7.93px | 7.53px |
| (1482,3734), median difference from Jamy-L | 47.76px | 46.18px | 1.54px | 1.25px |

These are **agreement measurements**, not ground-truth accuracy. At the first
point, 36% of sampled vectors still differ by over 16 raw pixels with both
switches on. The improvement is incomplete.

AMaZE comparisons use identical WB, color matrix and +1EV display gain, without
added sharpening or denoising. Each contact sheet includes Photon with Jamy-L’s
motion field and Photon’s unchanged merge, separating motion from RGB
reconstruction:

- [Point 1140,3505](outputs/gaussian-score/final-1140-3505.png)
- [Point 1482,3734](outputs/gaussian-score/final-1482-3734.png)
- [Previous maze-artifact location](outputs/gaussian-score/final-1307-1692.png)
- [Both switches, CFA DNG](outputs/dark-130552/ns-combined.dng)
- [Gaussian only, CFA DNG](outputs/dark-130552/ns-gaussian.dng)
- [Wider search only, CFA DNG](outputs/dark-130552/ns-wide.dng)

The default-off dark replay is byte-identical to the previous `hot-temporal`
output. Gaussian with noise-model scale zero is byte-identical to the baseline,
both with global coarse seeding off and on. Gaussian alone also left the entire
bright 25-frame and outdoor 9-frame control outputs byte-identical. Both switches
left the outdoor output identical; wider search changed 6.1% of bright pixels
(mean absolute change 1.44/65535, p99 40/65535). The inspected bright texture and
flat-panel crops showed no obvious regression; this does not prove all healthy
images are unaffected by wider search.

## Why Jamy-L differs

Inspected pinned source: `27c4655ae4752898e0ae6e9737697c4d89c95226`, using the
previously validated CPU-compatible reference path. The full alignment-only
rerun reproduces all 21 saved reference fields exactly.

For this burst Jamy-L uses floating-point FFT-filtered grayscale; pyramid
factors `[1,2,4,4]`; 32/32/32/16 tiles, fine-to-coarse; L1 at the finest level and
L2 at the others; ±1/±4/±4/±4 search radii; bilinear propagation; and three
inverse-compositional subpixel iterations **at every level**. Photon uses a
sqrt-encoded u8 pyramid, integer propagation and a final coupled subpixel fit.
Both output comparable 32-raw-pixel grids here, but their sampling footprints,
filtering, metric and refinement differ.

One-change-at-a-time ablations, whole burst, median displacement from full
Jamy-L at the two regions:

| Removed/changed stage | (1140,3505) | (1482,3734) |
| --- | ---: | ---: |
| No iterative refinement | 4.15px | 0.89px |
| Nearest instead of bilinear propagation | 3.16px | 0.80px |
| Intermediate search narrowed to ±1 | 5.07px | 2.79px |

All four motion fields were also replayed through **the same Photon merge**.
Thus intermediate recovery search, propagation and multi-level refinement all
contribute to the difference; it is not solely a final subpixel-fitting issue.
These ablations show sensitivity, not a proof that full Jamy-L is correct at
every point. The narrower search was the strongest of these ablations in the
reported regions. Its grayscale/filtering contribution was not isolated here.

Source: `reference/jamy-l/handheld_super_resolution/alignment.py`, `ICA.py`,
`utils_image.py`, and the saved `jamy-first-profile/run.json`. Reproduce with
`diagnose_jamy_alignment.py`; encode fields with `jamy_flow_to_atlas.py` and pass
`replay.py --alignment-override` to compare CFA merging.

## Validation, performance and artifacts

Final debug app and test APKs build and are installed on the connected Xiaomi
13 Ultra. Zero-noise native checks pass with the global seed both off and on.
The scheduling optimization preserved the complete dark and bright CFA outputs.
All replayed preferences were restored exactly. The exported DNGs round-trip
through LibRaw without pixel changes; ExifTool validation passes.

Final balanced full-burst timing, warm-up excluded, A-B-B-A-A-B:

| 22-frame processing | Median | Range (3 runs) |
| --- | ---: | ---: |
| Existing | 7.589s | 7.228–7.666s |
| Both switches | 7.647s | 7.196–7.661s |

Median difference is 57.7 ms (0.76%). The ranges overlap substantially;
these runs support similar total processing time, not an exact cost estimate.
Diagnostic atlas readbacks were disabled for timing. At eight workers, 40
interleaved calls of the actual AOT kernels on the same dark raw pair measured
24.76 ms existing, 25.50 ms Gaussian, 27.81 ms wider, 27.68 ms both. These kernel
timings exclude JNI, packing, GPU work and merge. Four-worker results are also
recorded; heterogeneous CPU clocks make cross-session absolute timings variable.

The earlier unfused implementation measured about +6% full-burst time in its
own balanced run. Scheduling was fused to reduce tiny parallel jobs, but the
change in baseline timings between sessions prevents attributing the entire
measured difference to that optimization.

A zero-noise equivalence check exposed an older `alignburst_f16_global.a` that
did not match a fresh build of its existing source/recipe. It was regenerated;
the new Gaussian path at zero noise now matches that source and the rebuilt
coarse kernel bit-for-bit. This affects the old opt-in global coarse mode as
well. The default accurate kernel was not replaced by this task.

A separate `alignburst_f16_gaussian` ABI adds paired noise coefficients and a
coarse-seed flag. `alignburst_f16_wide` uses the same ABI and enables the larger
raw/16 search. Existing accurate/legacy/refinement entry points are preserved.
The wider mode supplies zero noise to this kernel when Gaussian is disabled.

Build with `cmake --build build --target align_accuracy alignburst_generator`
in halide-align. Its Android CMake target emits the new AOT artifacts with the
same generator parameters used here. The phone harness is
`halide-align/tests/noise_search_bench.cpp`, linked against the app’s vendored
AOT archives. It checks zero-noise identity before timing. The final synthetic
command was:

```sh
build/align_accuracy coupled,coupled_cgauss64_model,coupled_wide4,coupled_wide4_cgauss64_model \
  1536 1024 2501 6 5 16
```

Replay adds independent `--gaussian-score` and `--wide-search` flags.
`--alignment-noise-scale 0` checks that a zero alignment-noise model disables the
Gaussian without changing the merge’s noise model. `--dump-atlas` is diagnostic
and invalidates processing-time comparisons.

[results-noise-score-search.json](results-noise-score-search.json) summarizes the
runs. Detailed CSVs/atlases/logs live under `outputs/gaussian-score` and the burst
output directories. The patches isolate this task, including the rebuilt global
artifact, from the already modified workspaces:

- Photon: `../../halide-noise-search.patch`
- Halide: `/mnt/B/AndroidStudioProjects/halide-align/noise-search.patch`

Reverse this task’s patches before reversing the earlier coarse-seed patch.
