# Spatial estimator validation

Run from the repository root with Python 3, NumPy, and a JDK:

```sh
python3 tools/noise-blend-calibration/spatial_validation.py --verify-response \
  --json app/build/reports/spatial-estimator/report.json \
  --csv app/build/reports/spatial-estimator/report.csv
```

`--quick` uses one seed instead of three. `--responses-only` prints the exact
linear response coefficients without running the fitter. `--check` also returns
a failing exit code for every recovery/fallback miss; the current full benchmark
intentionally retains the 12 mixed-texture high-noise misses described below.
They are not hidden by changing the comparison threshold.

The Python simulator sends its histogram to `SpatialFitRunner.java`, which
compiles and calls the actual production `AdaptiveNoiseModel` without Android.
The runner also calls `NoiseHistogramCalibration` and verifies that the simulator
constructed the same histogram axis. Results are raw fits before low-ISO limits,
read-noise floors, and persistent storage. The prior chooses the residual axis;
the simulator never replaces a failed fit with the prior in its output.

The simulation includes the fixed full 3×3 Gaussian residual, progressive
Gaussian temporal weights, integer RAW and FP16 intermediate values, CFA packing,
native four-tap binning, and adaptive histogram sampling with the two-pixel border
excluded. It preserves `64*sqrt(3)` on the brightness axis. Synthetic cases add
isolated downward rows, sparse rows, and censored overflow. The physical scenes
cover smooth gradients, brightness-localized texture, texture at every brightness,
black clipping, frame counts 1/3/5/9, a quarter/four-times prior variance, small
inputs, and all four binned CFA layouts.

## Physical response

For independent, equally distributed Bayer noise and Gaussian kernel `G`, let
`H = delta - G` and normalized temporal weights be `w`. The signed spatial
residual has standard deviation relative to one input pixel:

```
c = 0.5 * sqrt(sum(H*H)) * sqrt(sum(w*w))
```

The absolute residual has median `0.6744897501960817*c*sigma`. The factor `0.5`
comes from averaging four independent Bayer channels. It must not be replaced
with the old end-to-end calibration of a tail-truncated least-squares fit.

Native binning overlaps taps. Composing its source-pixel coefficients with
packing and `H` gives these spatial responses relative to marginal binned-pixel
standard deviation, before the temporal factor:

| Input | Spatial response |
| --- | ---: |
| Full resolution | 0.4234514529592069 |
| Native binning, CFA 0/3 | 0.4114817648384735 |
| Native binning, CFA 1/2 | 0.3732768036438227 |

These expressions assume independent sensor pixels with equal channel variance.
The binning target is `S/4, O/4`. The harness does not claim to validate arbitrary
channel-dependent noise, optical color structure, or camera ground truth.

## Recorded result

The 2026-10-22 run used three deterministic seeds and 183 cases. At brightness
0.03, 0.1, and 0.2, fitted sigma divided by injected sigma was:

| Cases | Ratio range |
| --- | ---: |
| Low-ISO smooth/localized/clipped RAW 512 inputs and prior sensitivity | 0.981–1.085 |
| Low-ISO smooth/localized RAW 256 inputs | 0.987–1.112 |
| Low-ISO native binning, CFA 0/1/2/3 | 0.983–1.100 |
| Isolated downward histogram rows | 0.986–1.036 |
| High-noise, limited lower-RAW gradient coverage | 0.958–1.156 |

All 12 low-ISO cases textured across the whole brightness range returned an
uncertain fit. All six sparse-only/overflow-only cases also returned an uncertain
fit. Twenty independent white-noise response checks differed from the analytic
coefficient by −0.57% to +1.05%.

The benchmark contains **12 failed strict recovery comparisons** for high-noise
scenes whose smooth and textured spatial tiles mix inside every brightness row.
Their sigma ratio at brightness 0.03 was 1.83–2.63. Their estimated read-noise
intercept remained elevated. The neighboring-brightness method cannot expose a
texture-only brightness range in these scenes. The report also records 12
higher-noise scenes with texture over the entire image as an explicit
identifiability limitation: a residual histogram alone can mistake Gaussian-like
scene texture for a valid noise curve. Neither result is counted as successful
noise recovery. The low-ISO brightness-localized regression and the actual device
tests are separate evidence.

Generated evidence is in `app/build/reports/spatial-estimator/`. The actual GPU
device reports are in `app/build/reports/spatial-estimator-device/`.
