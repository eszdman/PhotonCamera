# Burst 734: alignment and merge replay

Current setting (2026-11-17): use **CFA residual fusion 0.0** and **CFA residual
robustness on** for burst comparisons. Robustness is independent of reconstruction
strength: it tracks accepted weights and measures frame-minus-base differences
even when reconstruction is disabled. The earlier reports below used different
experimental settings; their 0.5 reconstruction runs are historical comparisons.

Merge rejection uses CFA samples, green-phase-aware convolution, and one shared
minimum weight per quad. The brightness robustness experiment and its replay
option have been removed. KernelNet still receives its brightness input.

The dark burst `IMG_20261113_130552` has **two conflicting NoiseProfile tags**.
Its earlier cleaner comparisons used IFD0 occurrence **0** (S=0.00254347455,
O=0.0000468228973), saved in `outputs/dark-130552/first-noise-profile.json`.
The old manifest contains occurrence 1, with a much lower noise prediction.
Use the explicit first-profile override to reproduce those comparisons.
`prepare.py` now requires `--noise-profile-occurrence 0` or another explicit
occurrence for duplicate tags and records all profiles in the new manifest.

The nine-frame GRBG daylight burst from `burst (3).zip` is documented in
[TESTER-103930.md](TESTER-103930.md), with precise-pyramid/full-Jamy-L comparisons,
matched noise-profile controls, AMaZE crops and DNGs.

The subsequent 25-frame tester burst is documented in [TESTER-095726.md](TESTER-095726.md),
including its conflicting noise metadata and separate phone/Jamy-L comparisons.
The 22-frame ISO-1118 dark burst is covered in [DARK-130552.md](DARK-130552.md),
including corrected robustness, repeated phone timings and remaining hot-pixel halos.
The follow-up at upright (1307,1692) is in [CFA-JOINT-GREEN.md](CFA-JOINT-GREEN.md):
an opt-in green-lattice sampler partially reduces the maze pattern, with mixed
synthetic detail results. It remains off by default.
The conservative replacement for the existing hot-pixel toggle is documented in
[HOT-PIXELS.md](HOT-PIXELS.md): sensor-coordinate repair before alignment and
merging, dark/bright/outdoor controls, and measured processing cost. The toggle
still defaults off.
The [temporal follow-up](HOT-PIXELS-TEMPORAL.md) fixes the additional warm pixels
reported at (1508,3579), (2659,3717), (508,367) and (1112,509), including nearby
defects that the original conservative check missed.
The [low-frequency texture investigation](LOW-FREQUENCY-ALIGNMENT.md) isolates
coarse alignment errors with a motion-only swap. An experimental global coarse
seed recovers some texture on the existing grid, with mixed synthetic results;
the new switch remains off by default.

The [precise pyramid alignment](PRECISE-PYRAMID.md) is now the default accurate
path when a valid noise model is available. It retains fractional pyramid values
and coarse shifts on the existing grid, with measured device cost and comparisons
against the full Jamy-L merge. The prior
[default noise-aware alignment](DEFAULT-ALIGNMENT.md) and
[score/search investigation](NOISE-SCORE-SEARCH.md) are retained as historical data.

## Residual robustness correction, 2026-11-13

The tester's upright point **(1446,4088)** is near the bottom image boundary.
Phone texture readbacks showed spatially uneven acceptance in the surrounding
flat regions. The old `weight * acceptance` update reduced later frames' influence
according to the scheduled frame number, even when earlier frames were rejected.
That can retain noise from the initial frame. It also penalized residuals below
the predicted noise when all three detection statistics were negative, and did
not renormalize statistics at image/CFA-padding boundaries.

`ESD4D / Merge / CFA residual robustness` now tests three corrections:

* Track accepted weight per Bayer quad, starting at one reference frame, and
  blend with `acceptance / (previousAcceptedWeight + acceptance)`.
* Estimate the running base's noise using accepted weight rather than scheduled
  frame count; clamp negative excess-noise statistics to zero before rejection.
* Exclude invalid boundary/CFA-padding samples and renormalize window statistics.

This switch defaults on **only when CFA residual fusion is active**. Residual
fusion itself still defaults to zero. Turning robustness off restores the old
combine shader. Halide, its grid, and the residual resampler are unchanged by
this correction. There is one extra R32F texture per packed quad (12 MiB at
4096x3072), with no additional dispatch. Interior pixels skip boundary checks.
Accepted mass is a noise approximation, not exact covariance propagation for
the correlated, accumulator-dependent residual candidates.

At residual strength 0.5, using the same fixed first embedded noise profile and
the app's AMaZE demosaic:

| Linear camera-green measurement | Old robustness | Corrected | Change |
| --- | ---: | ---: | ---: |
| Flat panel high-pass sigma | 0.008116 | 0.002557 | -68.5% |
| Shelf near the marked point, high-pass sigma | 0.003327 | 0.001848 | -44.4% |
| Flat panel band-pass sigma, scales 2 to 8 px | 0.003001 | 0.002238 | -25.4% |
| Shelf band-pass sigma, scales 2 to 8 px | 0.002872 | 0.002825 | -1.6% |

These are descriptive scene measurements, not ground-truth noise or sharpness
scores. The shelf contains a gradient; its low-frequency variation changed much
less than the high-pass noise. Jamy-L is still slightly cleaner in these flat
patches. The corrected crop reduces blotches without changing the residual
sampler, but does not establish an overall win over Jamy-L.

Validation: ten synthetic burst cases (two seeds each for flat, initial blotch,
moving occluder, texture and misaligned texture) all reduced RMSE. The moving
occluder remained rejected; constant scenes received full support at boundaries,
including four poisoned CFA-padding configurations. There were 72 exact old-mode
GPU comparisons against the pre-change shader. Phone diagnostic reproduction
agreed within 0.0002442 (fp16); normal phone replays matched their diagnostic
outputs byte-for-byte. The debug application and instrumentation APKs built.

**Preliminary performance cost:** the completed warmed A-B-B runs measured
5919 ms old versus 6617/6665 ms corrected for this 25-frame burst, about **+12%**.
The planned balanced A-B-B-A-A-B sequence was interrupted by app replacement:
Android recorded FORCE STOP during the next old-mode run. Earlier paused runs
and warmups are excluded. This is not a completed balanced timing confirmation.
The subsequent 0.75, outdoor-734 and disabled full-pipeline replays were not run.
Replay restores preferences in `finally` on normal completion/failure; an external
force stop can bypass that restoration, leaving temporary replay settings.

Evidence: [results-cfa-robustness.json](results-cfa-robustness.json). Local outputs:
`outputs/tester-095726/photon-residual-05-robust.dng`,
`robustness-bottom1446-3x.png`, `robustness-detail900-3x.png`, and the before/fixed
texture readbacks. The corrected DNG passes ExifTool validation and exact
TIFF/LibRaw pixel roundtrips. Reproduce synthetic checks with:

```sh
tools/burst-replay/.venv/bin/python app/src/test/python/cfa_robustness_test.py \
  --report tools/burst-replay/outputs/residual-robustness/synthetic.json
```

`replay.py --residual-fusion 0.5` enables the correction;
`--no-residual-robustness` selects the old combine. `--dump-merge` records the
tester-specific ROI textures and invalidates timing. Inspect them with
`inspect_merge_robustness.py`, adding `--robust` for corrected-mode readbacks.
`../../cfa-residual-robustness.patch` isolates this correction. To undo both
experiments, reverse this patch before `cfa-residual-fusion.patch`.

## CFA residual fusion experiment, 2026-11-13

The results below describe the original residual experiment **with the old
robustness**, before the correction above.

**Keep this disabled by default.** The experimental `ESD4D / Merge / CFA residual
fusion` tunable tests a small adaptation of the forward/adjoint residual update
in [Lucas-Kanade Reloaded, Eq. 5](https://arxiv.org/html/2104.06191v2#S3.SS2).
It produces 1x CFA, retaining four separate Bayer parity planes. It does not
implement the paper's alternating motion optimization, RGB reconstruction,
super-resolution or learned prior.

`0` preserves the existing merge exactly; `0.5` and `0.75` are the experimental
settings evaluated here. Requires Halide, non-legacy sampling and no gyro warp.
The experiment interpolates the existing motion grid, bypasses pixel fallback,
and leaves `mergeCombineWeight1.glsl` and Halide alignment unchanged. No denser
grid, additional full-resolution texture, extra dispatch or sharpening pass is
introduced. Interior work is four source and nine accumulator RGBA taps, plus
four motion-atlas taps.

For a local translation, bilinear forward/adjoint resampling has a separable
three-tap normal operator. The candidate is
`A^T y + strength * confidence * (x - A^T A x)`, followed by the existing robust
running merge. Strength one with confidence one is a residual backprojection
update; damping and a shared noise-aware confidence limit its noise amplification.
This is only a local-translation approximation for spatially varying motion.
It does not fix erroneous Halide vectors, and the existing rejection statistics
are not recalibrated for the new residual's spatial noise correlation.

Results:

* GPU analytic checks: four independent forward/adjoint comparisons (maximum
  fp16 absolute difference 0.000489), 16 CFA/DC/exposure/black cases and eight
  poisoned-padding cases passed. Existing 448 sampler checks and 32 exact
  old/new cubic comparisons also passed with the experiment disabled.
* Exploratory synthetic bursts: strength 0.5 reduced mean case RMSE by 19.7%
  versus current cubic across 16 cases. However, single-warp cubic without
  pixel fallback performed almost identically on average. This is parameter
  exploration, not a held-out demonstration of a new best method. Full-strength
  backprojection amplified noise; the noise-aware limiter improved that tradeoff.
* Tester burst, same fixed first embedded noise profile: flat-panel green
  high-pass sigma rose from 0.0063444 to 0.0081158 at 0.5 (+27.9%) and 0.0079825
  at 0.75 (+25.8%). Some edges at upright (900,2868) look more distinct at 0.75,
  but no overall quality improvement is established; Jamy-L remains cleaner.
  All Photon previews use the app's AMaZE shaders and the same display transform.
* Outdoor burst 734, same measured noise profile in both new runs: little
  visible difference in lettering/roof crops; sky high-pass sigma +0.18%.
* Phone timing at 4096x3072: stable repeated isolated-pass medians were
  11.25 ms current cubic / 4.97 ms residual for a varying field, and
  14.43 / 9.22 ms for a constant field. These use warmed programs, cyclic order,
  six rounds and three dispatches per measurement with `glFinish`.
* Full 25-frame replay after warm-up, ordered A-B-B-A-A-B: current median
  5999.73 ms (5999.08–6128.75), residual median 5923.50 ms (5878.10–6085.52).
  Ranges overlap: effectively unchanged total processing time. Initial timing
  attempts had scheduling jitter and an ADB disconnect; they are retained but
  excluded from this confirmation. Each mode's three CFA outputs were identical,
  and disabled-mode output matched the pre-experiment output byte-for-byte.

Evidence: [results-cfa-residual-fusion.json](results-cfa-residual-fusion.json).
Large local outputs are in `outputs/tester-095726/`: `photon-residual-05.dng`,
`photon-residual-075.dng`, `residual-point900-3x.png` and `residual-strength-*.png`.
Both DNGs pass ExifTool validation and exact TIFF/LibRaw pixel roundtrip checks.
Raw synthetic and timing data are in `outputs/residual-fusion/`.
`../../cfa-residual-fusion.patch` isolates this experiment from preexisting work.

Reproduce the analytic checks with:

```sh
tools/burst-replay/.venv/bin/python app/src/test/python/cfa_residual_fusion_test.py \
  --report tools/burst-replay/outputs/residual-fusion/synthetic-adaptive.json
```

`replay.py --residual-fusion 0.5` enables the experiment for a saved burst and
restores the previous preference afterward. The opt-in Android GPU test is
`CfaResidualFusionDeviceTest`, argument `-e cfaResidualBenchmark true`.

This experiment replays all nine saved input DNGs through the actual Android
`ESD4D` pipeline, and compares the result with a CPU port of Jamy-L's complete
alignment, robustness, anisotropic merge and joint demosaic. It does not compare
alignment vectors alone. Input photographs, third-party checkout, environments
and large outputs are local and git-ignored.

## Findings, 2026-11-12

The current accurate Halide + cubic CFA merge preserves fine texture well on
this burst. Correcting the noise model reduces flat-area noise, with some loss
of texture contrast. Photon + AMaZE also shows fewer visible false-color fringes
in the inspected crops than the Jamy-L result. That is a visual observation
about the full pipelines, not a ground-truth alignment score or an overall win.

The saved per-frame NoiseProfile underestimates temporal variance in this
burst's sky by roughly 8×. The current adaptive estimator's low-ISO limit only
allows a 2× correction. A separate experimental fit uses flat sky blocks at raw
x=64..768; the evaluated sky is at raw x=900..1140, outside that fit region.
This is a burst-specific measurement, not a camera-wide calibration.

| Replay | Noise model | Merge strength | Sky green high-pass σ | Lettering gradient / current |
| --- | --- | ---: | ---: | ---: |
| `accurate` | Current adaptive model | -0.5 | 0.0021411 | 100.00% |
| `calibrated-m10` | Measured burst noise | -1.0 | 0.0017713 | 97.98% |
| `calibrated-m05` | Measured burst noise | -0.5 | 0.0015579 | 97.26% |
| `calibrated` | Measured burst noise | 0 | 0.0014444 | 96.67% |
| `jamy-calibrated` | Same measured burst noise | Upstream defaults | 0.0005954 | 89.18% |

Photon's measured-noise replay at the original strength reduces sky σ by 27.2%.
The gentler -1.0 setting reduces it by 17.3%. Jamy-L is smoother still, with
lower texture contrast. High-pass σ is a flat-region noise descriptor; gradient
can include noise and aliasing and must not be interpreted as recovered detail.
The noise correlation differs between the two reconstruction methods.

No noise calibration or merge-strength default was changed. The earlier
`motion-direct-calibrated` example also used experimental motion interpolation,
disabled pixel fallback, and strength 0; it should not be used to attribute all
differences to the noise profile. The subsequent strength sweep above keeps the
current alignment, CFA sampler and pixel fallback fixed.

## AMaZE correction

The initial preview used Menon demosaicing and produced misleading color
artifacts. Those previews and initial reader outputs are archived under
`outputs/discarded-*` and are excluded from the final comparison.

`amaze_preview.py` uses the host Vulkan `post_replay` executable. Build the
`post_replay` CMake target from `app/src/main/cpp/esd4d` and put it on
`PATH`, or point `PHOTON_POST_REPLAY` at the binary. It uses the native
AMaZE checkpoint with white balance
before demosaic. The final camera-matrix/sRGB display transform is identical
for all variants; no sharpening, spatial denoising or lens shading is added to
the comparison render. Jamy-L already outputs RGB through its joint merge and
demosaic, so it is not demosaiced again. This is a controlled rendering of the
merged data, not a replay of every step of the app's JPEG postprocessing.

## Experimental motion interpolation

The current motion-interpolation tunable in ESD4D:

* **Halide interpolate motion**: off by default. Interpolates vectors at the
  actual Halide patch centers and samples the CFA once, instead of blending
  four differently warped samples. Uses the existing grid, with no extra
  alignment refinement or resolution increase.
Pixel fallback and its tunable were removed after the Lanczos-2 dark-burst
comparison showed cleaner results without the shifted/unshifted pixel choice.
All mergeAlign modes now use the estimated warp; the following merge robustness
filter still runs. Residual reconstruction is unchanged. The archived on/off
DNGs are in `outputs/lanczos-pixel-fallback/`; `lanczos_pixel_fallback.py` only
re-renders those saved outputs. The replay CLI no longer accepts
`--no-pixel-fallback`. Earlier measurements below describe the historical code.

The motion interpolation passes 24 continuous analytic affine-scene cases
(three spatial frequencies, four shears, two grids), plus 40 CFA, boundary and
black-pixel checks. It reduces reconstruction error for the tested varying
motion fields and preserves constant-shift behavior. The benefit on this
low-motion real burst is small, so it remains off.

On the connected Xiaomi 13 Ultra, six interleaved runs (A,B,B,A,A,B) of the full
4096×3072 nine-frame ESD4D merge gave:

| Mode | Median | Range | Runs |
| --- | ---: | ---: | ---: |
| Current accurate | 2507 ms | 2488–2572 ms | 3 |
| Motion interpolation | 2465 ms | 2361–2650 ms | 3 |

These timings include ESD4D's GPU readback, but exclude DNG decoding and output
encoding. The ranges overlap: no measurable slowdown here, and insufficient
evidence for a speedup claim. Jamy-L took 16.6–17.0 s on the desktop CPU,
including JIT; that is not a comparable hardware speed benchmark.

## Artifacts

* `outputs/compare-{lettering,roof,branches,sky,windows}.png`: current accurate,
  calibrated at strength -0.5, Jamy-L with the measured noise profile.
* `outputs/originally-discussed-*.png`: the three AMaZE variants discussed in
  the chat (`accurate`, `motion-direct-calibrated`, `jamy-calibrated`).
* `outputs/strength-sweep-*.png`: current, calibrated -1.0, calibrated -0.5,
  calibrated 0, Jamy-L measured noise.
* `outputs/photon-accurate.dng`, `outputs/photon-calibrated-m05.dng`,
  `outputs/photon-calibrated-m10.dng`: normalized 16-bit Bayer DNGs.
* `outputs/jamy-calibrated.dng`, `outputs/jamy-native.dng`: 16-bit **LinearRaw
  RGB** DNGs, preserving the reference's joint demosaic result.
* `outputs/comparison-metrics.json`, `outputs/noise-calibration.json`,
  `outputs/timing-summary.json`, `outputs/cpu-validation.json`,
  `outputs/provenance.json`: quantitative evidence and source hashes.
* `outputs/alignments/`: corrected-input accurate and legacy Halide flow dumps;
  two planar float32 fields, 127×95, raw/2-pixel displacement units. These are
  diagnostics, not ground truth.

DNG export preserves the source camera matrices, neutral point, orientation,
crop and gain-map calibration, writes fresh TIFF layout, and relocates EXIF
tags to the correct directory. For LinearRaw, Bayer gain maps become RGB plane
maps (the two green maps are averaged). The merged noise profile is omitted
because the single-frame linear model no longer describes the nonlinear merge.
ExifTool validates the outputs; TIFF pixel roundtrip and independent LibRaw
decoding agree, including RGB sample ordering and full image geometry.

## Reproduce

Prerequisites: Android SDK/adb, the project's Android build environment,
ExifTool, Python 3.12, and OpenGL 4.3/EGL for rendering and shader tests. Work
from `tools/burst-replay` unless another directory is stated.

```sh
uv venv --python 3.12 .venv
uv pip install --python .venv/bin/python --extra-index-url https://download.pytorch.org/whl/cpu -r requirements.txt
git clone https://github.com/Jamy-L/Handheld-Multi-Frame-Super-Resolution reference/jamy-l
git -C reference/jamy-l checkout 27c4655ae4752898e0ae6e9737697c4d89c95226
```

The nine inputs are `IMG_20261112_112734_f00.dng` through `_f08.dng` from
`/storage/emulated/0/DCIM/PhotonCamera/Raw`. Copy them into
`data/IMG_20261112_112734/`. The already-merged DNG must not be an input.
Saved order is retained, with f00 as the common reference; timestamps are not
monotonic in that order. All frames have the same exposure and layer multiplier.

```sh
.venv/bin/python prepare.py data/IMG_20261112_112734
adb -t 1 shell mkdir -p /storage/emulated/0/Android/data/com.particlesdevs.photoncamera/files/burst-replay/input
adb -t 1 push data/IMG_20261112_112734/. /storage/emulated/0/Android/data/com.particlesdevs.photoncamera/files/burst-replay/input/
```

Build from the repository root; package tasks avoid incrementing version.properties:

```sh
./gradlew :app:packageDebug :app:packageDebugAndroidTest
adb -t 1 install -r app/build/outputs/apk/debug/PhotonCamera-0.9727328-debug.apk
adb -t 1 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Use `adb devices -l` and replace transport 1 if necessary. The app's versioned
APK filename is recorded in `app/build/outputs/apk/debug/output-metadata.json`;
use the new filename if the project version has changed. The instrumentation
test uses tinydng, checks decoded pixel SHA-256 and all four black levels against
the desktop manifest, and runs the capture pipeline through C++ ESD4D and Vulkan. Saved preferences are
restored in `finally`; adaptive profile storage is disabled during replay.
Results go into app-specific external storage, avoiding scoped-storage failure
when reading a non-media JSON file in DCIM.

`legacy` selects the original Halide matcher with the same cubic CFA sampler;
`accurate` selects the precise pyramid and coupled subpixel fit when the noise
model is valid, otherwise the original coupled fit. Both use the same grid with
dense refinement and gyro disabled. Other ESD4D preferences are recorded in each JSON
report, so the replay retains the phone's current merge configuration.

```sh
.venv/bin/python replay.py accurate
.venv/bin/python replay.py legacy --variant legacy
.venv/bin/python replay.py motion --variant motion
.venv/bin/python calibrate_noise.py
.venv/bin/python replay.py calibrated-m05 --noise outputs/noise-calibration.json --strength=-0.5
.venv/bin/python replay.py calibrated-m10 --noise outputs/noise-calibration.json --strength=-1
.venv/bin/python replay.py calibrated --noise outputs/noise-calibration.json --strength=0
.venv/bin/python replay.py motion-calibrated --variant motion --noise outputs/noise-calibration.json --strength=0
.venv/bin/python replay.py motion-direct-calibrated --variant motion --noise outputs/noise-calibration.json --strength=0
.venv/bin/python run_reference.py
.venv/bin/python run_reference.py --noise-profile outputs/noise-calibration.json --name jamy-calibrated
.venv/bin/python render_comparison.py accurate calibrated-m05 jamy-calibrated
.venv/bin/python analyze_results.py
.venv/bin/python export_dng.py outputs/accurate.u16 data/IMG_20261112_112734/IMG_20261112_112734_f00.dng outputs/photon-accurate.dng
.venv/bin/python export_dng.py outputs/jamy-calibrated/linear-camera-rgb.npy data/IMG_20261112_112734/IMG_20261112_112734_f00.dng outputs/jamy-calibrated.dng
```

`run_reference.py` checks the pinned revision. `cpu_backend.py` mechanically
adapts CUDA thread bodies into Numba CPU loops and switches Torch to CPU. Block
collectives have explicit reductions in `cpu_alignment.py`; unsupported tile
sizes fail rather than silently substituting another alignment algorithm.
Upstream SNR-dependent configuration, Monte Carlo noise LUT, robustness and
anisotropic merge remain enabled. Scale is 1 for the comparison.

```sh
NUMBA_ENABLE_CUDASIM=1 NUMBA_NUM_THREADS=4 OMP_NUM_THREADS=4 .venv/bin/python validate_cpu.py
.venv/bin/python amaze_preview.py
# From the repository root:
tools/alignment-bench/.venv/bin/python app/src/test/python/halide_subpixel_test.py
tools/alignment-bench/.venv/bin/python app/src/test/python/halide_motion_field_test.py
tools/alignment-bench/.venv/bin/python app/src/test/python/gyro_warp_test.py
```

Validation passed: 14 CPU/CUDA-simulator or independent alignment checks,
448 CFA precision/gate shader executions, 32 exact optimized-cubic comparisons,
the 64 new motion checks, gyro regressions and the phone replay tests.
The CPU port is not certified bitwise-equivalent to a physical NVIDIA GPU.
The saved-noise reference encountered four nonfinite pixels, recorded in its
validity mask and replaced using upstream's non-debug zero fallback; the
measured-noise run had none.

The separate Halide synthetic accuracy evidence from the preceding task is in
`../alignment-bench/halide-alignment-accuracy-results.json` and
`/mnt/B/AndroidStudioProjects/halide-align/tests/README.md`. This real static
burst has no clean target and cannot establish subpixel endpoint accuracy,
moving-subject ghosting performance, or superiority across scenes.

## Revert and provenance

`../../burst-merge-experiment.patch` contains only this experiment's ESD4D
tunables and mergeAlign changes relative to the pre-experiment workspace,
preserving the earlier gyro/subpixel work and other dirty changes. From the
repository root, check before reverting:

```sh
git apply --reverse --check burst-merge-experiment.patch
git apply --reverse burst-merge-experiment.patch
```

The replay test then needs the experiment reapplied to exercise those tunables.
The benchmark files and debug-only tinydng helper are separate from that patch.
Tinydng/STB sources and license were copied from the local PhotonCameraNew
dependency checkout. The loader has one local patch: BlackLevel reads the tag
count (four Bayer phases), not SamplesPerPixel (one). No release decoder changes
were made. Jamy-L's MIT license is retained in adapted source output.
