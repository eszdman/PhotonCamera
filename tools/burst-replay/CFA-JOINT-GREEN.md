# Maze at (1307,1692): joint-green experiment — 2026-11-14

The pattern in `residual-fixed-first` is reproducible at the user's upright
coordinate **(1307,1692)**, raw **(1692,1764)**. Joint green sampling modestly
improves this patch, but **does not eliminate the pattern**. Synthetic detail
results are mixed. The new `ESD4D / Merge / CFA joint green` switch therefore
defaults **off**. No overall win over Jamy-L is established.

## Diagnosis and controls

All dark comparisons use the same 22 inputs, reference, accurate Halide grid,
first embedded noise profile, corrected robustness and merge strength -0.5 as
[DARK-130552.md](DARK-130552.md). Gyro and dense refinement are off. Previews use
Photon's AMaZE shaders and the same WB/matrix/sRGB display transform, +1 EV,
without added sharpening or spatial denoising. DNGs retain linear 1x CFA.

* Reducing residual correction from 0.5 to 0.25 or almost zero (0.000001, to
  retain the residual sampling branch) leaves the pattern essentially unchanged.
  The almost-zero and 0.5 CFA patches have correlation 0.999997 and normalized
  RMSE 0.0000134. Lowering reconstruction strength is not a solution here.
* A reconstruction of the limiter from the final accumulator has median and
  p95 confidence zero in this patch. This is a final-state diagnostic, not a
  claim that every frame's confidence was zero.
* Running the desktop AMaZE chain with fp32 instead of fp16 scratch textures
  barely changes the patch (linear RGB RMSE 0.0000426). Scratch precision does
  not explain the principal pattern.
* A RawTherapee AMaZE rendering also shows structured residual noise, with a
  different appearance. Its color/display pipeline and four-pixel border crop
  differ; this qualitative check does not prove the two implementations equal.

These controls implicate the interaction between warped CFA noise and
demosaicing; they do not uniquely isolate one faulty shader. The earlier
high-pass noise measurements missed the objectionable structure and should not
be read as proof of artifact-free output.

## Implementation

Previously, the residual sampler interpolated four independent Bayer parity
planes. The optional path treats the two green positions as one rotated lattice:
`u=(rawX+rawY-1)/2`, `v=(rawX-rawY-1)/2` in packed-CFA coordinates. Displacement
transforms to `(dx+dy, dx-dy)`. It bilinearly samples that lattice and uses the
corresponding forward/adjoint normal operator for green reconstruction. Red and
blue keep the existing sampler. The robustness stage is unchanged.

The two green predictions share six source taps. The green normal stencil fits
inside the existing nine accumulator RGBA reads. Source reads increase from four
to ten; there is no additional dispatch, intermediate texture or RGB output.
The Halide grid and its alignment output are unchanged. The normal operator
remains a local-translation approximation, not a full spatially varying adjoint.

The switch requires active CFA residual fusion, Halide sampling other than
legacy, and no gyro warp. With the switch off, the 22-frame result is
**byte-identical to the earlier `residual-fixed-first` output**.

## Quality evidence and limits

In a Bayer-aligned 160x160 raw patch around the point, standard deviation of
`G1 - mean(four nearest diagonal G2 samples)` changes from **0.00171417** to
**0.00134845**, a **21.3% reduction**. AMaZE green high-pass sigma changes from
0.00121010 to 0.00116692, a 3.6% reduction. These are descriptive measurements
without clean truth, not percentages of maze removal or sharpness improvement.
The raw metric's box is snapped one row from the displayed crop to an even CFA
origin. The remaining pattern is visible in the comparison.

The brighter tester burst was also replayed. At the previously marked texture
(900,2868), lettering/detail looks very similar. At the bottom shelf near
(1446,4088), there is no clear visual win. Those crops include edges and are not
valid flat-noise measurements. Metrics are retained without interpreting larger
gradients as more detail.

Controlled synthetic tests use physical continuous scenes sampled at the actual
four CFA positions, 22 independent noisy frames, and known motion. Green RMSE:

| Frequency (cycles/raw pixel) | Motion error sigma (raw px) | Separate | Joint |
| --- | ---: | ---: | ---: |
| Flat | 0 | 0.002496 | 0.002541 |
| Flat | 0.3 | 0.002479 | 0.002573 |
| 0.04 | 0 | 0.002867 | 0.002809 |
| 0.04 | 0.3 | 0.003217 | 0.003162 |
| 0.11 | 0 | 0.003544 | 0.003154 |
| 0.11 | 0.3 | 0.004774 | 0.004292 |
| 0.21 | 0 | 0.011593 | 0.004155 |
| 0.21 | 0.3 | 0.013585 | 0.005834 |
| 0.32 | 0 | 0.008127 | 0.008685 |
| 0.32 | 0.3 | 0.009389 | 0.012612 |

The mid-frequency benefit is substantial in this synthetic family, but flat
noise is slightly worse and high-frequency results regress. This is exploratory
evidence for an opt-in experiment, not a universal interpolation improvement.
Existing hot-pixel halos, conflicting noise metadata and moving-subject behavior
are not solved or newly validated by this change.

## Timing and validation

Isolated `mergeAlign` pass on the Xiaomi 13 Ultra at 4096x3072, six cyclic rounds,
three dispatches per measurement, warmed programs and `glFinish`:

| Motion field | Separate-green residual | Joint-green residual | Added time/frame |
| --- | ---: | ---: | ---: |
| Constant | 9.52 ms | 10.93 ms | 1.41 ms (+14.8%) |
| Varying | 4.28 ms | 4.86 ms | 0.58 ms (+13.7%) |

These are phone GPU measurements, not PC timings. They isolate this shader;
they do not measure the entire merge or prove unchanged total processing time.
The full 22-frame A-B-B-A-A-B replay had substantial drift: separate ran
5682/7529/6916 ms; joint ran 5842/5980/6965 ms. The ranges overlap and the lower
joint median must not be interpreted as a speedup. All six CFA outputs exactly
match their respective quality runs.

Validation completed:

* Six independent forward/adjoint oracle cases, maximum fp16 absolute error
  0.00048822. The oracle performs two resampling operations on an independently
  stored rotated lattice, rather than copying the shader's stencil.
* 28 CFA-origin/boundary/poisoned-padding/DC/exposure/black checks passed.
* Ten synthetic burst cases measured, including the regressions above.
* Eleven full phone replays and the isolated GPU benchmark passed. App and test
  APKs built. An initial runner startup failed because the installed app and test
  APK did not match; no capture ran in that attempt. Matching debug APKs resolved it.
* Every original preference was restored exactly. The new switch remains off
  when unset; the tests restore any existing value as well.
* Both new CFA DNGs pass exact TIFF/LibRaw pixel roundtrips and ExifTool validation.

## Files and reproduction

Compact evidence: [results-cfa-joint-green.json](results-cfa-joint-green.json).
Local large artifacts:

* `outputs/dark-130552/maze-joint-green.dng`: experimental dark result.
* `outputs/dark-130552/maze/joint-point1307-3x.png`: separate / joint / Jamy-L.
* `outputs/dark-130552/maze/zero-025-05-3x.png`: correction-strength control.
* `outputs/dark-130552/maze/joint-text-3x.png` and `joint-fine-text-3x.png`.
* `outputs/tester-095726/maze-joint-green.dng`: brighter tester result.
* `outputs/tester-095726/joint-green-detail900-3x.png` and
  `joint-green-bottom1446-3x.png`: previous corrected result / joint-green.

```sh
tools/burst-replay/.venv/bin/python app/src/test/python/cfa_joint_green_test.py \
  --report tools/burst-replay/outputs/dark-130552/maze/joint-synthetic.json

tools/burst-replay/.venv/bin/python tools/burst-replay/replay.py maze-joint-green \
  --transport 74 \
  --device-input /storage/emulated/0/Android/data/com.particlesdevs.photoncamera/files/burst-replay/dark-130552 \
  --output tools/burst-replay/outputs/dark-130552 --residual-fusion 0.5 --joint-green \
  --noise tools/burst-replay/outputs/dark-130552/first-noise-profile.json
```

Use the current ADB transport. Omit `--joint-green` for the separate-green control.
The device test `CfaResidualFusionDeviceTest` is enabled with instrumentation
argument `cfaResidualBenchmark=true`; mode 2 is separate and mode 3 is joint.

`../../cfa-joint-green.patch` isolates this experiment relative to the workspace
at its start. To undo it, run `git apply -R cfa-joint-green.patch` from the repository
root. Reverse this patch before the earlier dark-burst/robustness/residual patches
if undoing several experiments.
