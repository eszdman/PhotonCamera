# Low-frequency texture: alignment diagnosis, November 15, 2026

The missing texture near upright **(1140,3505)** and **(1482,3734)** in dark burst
130552 is mainly an alignment problem. Coarse Halide matches sometimes settle
on shifts around ±64 raw pixels in these weak regions. The merge still accepts
many of those frames because their low-contrast residuals fall within its noise
tolerance. This averages unrelated texture into a smoother result.

An experimental coarse seed partially corrects this without increasing the
grid resolution. It is installed but **off by default**: remaining errors and a
synthetic directional-texture regression prevent recommending it universally.

## Isolating the cause

The phone replay records the actual motion atlas after the existing temporal
hot-pixel repair. Its disabled output exactly matches `hot-temporal.u16`, so
the diagnostic hook did not change the result. The texture loss is also visible
in versions preceding that repair.

In a controlled replay, only the motion atlas was replaced by Jamy-L's motion,
resampled onto the same Photon grid. Photon performed its normal CFA sampling,
residual fusion and robust merge. Faint texture returned, establishing a strong
alignment contribution without changing the merger. This is a hybrid diagnostic,
not Jamy-L's full pipeline or proof that every Jamy-L vector is correct.

For example, frame f04's median local shift near the first point was approximately
(0,-63.98) raw pixels in Photon and (17.47,-3.22) in Jamy-L. Near the second it
was (0.32,-61.09) versus (17,-1.49). These are coarse mismatches, not just inaccurate
fractional interpolation. The current median field filter cannot correct a
coherent region of wrong vectors.

The merge's median acceptance remains 0.637 and 0.730 in frames whose local
median shift differs from Jamy-L by more than 16 raw pixels. A GPU reproduction
of the combine shader agreed with phone texture readbacks within 0.00006104.
Simply tightening rejection would risk retaining noisy reference patches; this
experiment instead changes the source of the bad shifts.

Motion-only comparisons, left to right: original Photon, Photon using Jamy-L
motion, full CPU-compatible Jamy-L reference:

![Motion-only test at 1140,3505](outputs/dark-130552/lf-motion-point1140-2x.png)
![Motion-only test at 1482,3734](outputs/dark-130552/lf-motion-point1482-2x.png)

Jamy-L's BGGR input was flipped on both axes in the existing reference run.
Its saved flow is transformed back as `-flow[::-1, ::-1]`. Jamy cell centers are
15.5 + 32t raw pixels; Halide centers are 31.5 + 32t. Bilinear sampling at t+0.5
maps the reference field onto Halide's atlas. The atlas stores raw/2 motion as
normalized integer parts plus fractional parts. Uploaded and original fields
are retained with metadata under `outputs/dark-130552/lf-*-alignment/`.

## Experimental change

Enable **ESD4D / Alignment / Halide global coarse seed** to test it. It requires
accurate subpixel alignment and flow refinement off. Gyro remains off in these
comparisons. The setting key is `pref_tunable_esd4d_halidecoarseglobal`, default 0.

At the coarsest pyramid level only:

1. Sum the existing candidate costs over valid tiles using 64-bit accumulators.
2. Select a global shift only when it beats the zero seed by the existing
   64-unit significance margin per tile. A flat/noisy whole image keeps zero.
3. Prefer this shift for each tile. A local candidate can override it when its
   cost is more than 256 encoded SAD units better.

Finer levels retain the existing matcher, 64-unit gate, coupled subpixel fit and
median filter. The 32-raw-pixel grid and candidate raster are unchanged. There
are no additional matching samples, dense refinement, merge shader changes or
RGB reconstruction. The new AOT kernel is separate; disabled mode selects the
existing accurate kernel. The legacy and optional flow-refinement paths remain
unchanged.

The 256 margin was selected using four frames from this dark burst; this burst
is therefore development evidence. It is an encoded cost threshold, not a
calibrated probability of correct alignment. A single global shift can be wrong
for moving objects, parallax, rotation or directional/repetitive texture.

## Image results

Left to right: previous Photon, experimental coarse seed, full Jamy-L reference.
Photon previews use the production AMaZE shaders. Both methods use the same
display white balance, color transform and +1 EV, without added sharpening or
denoising. The reference is the existing CPU-compatible Jamy-L run at commit
`27c4655ae4752898e0ae6e9737697c4d89c95226`, using the same first embedded noise
profile; it was not rerun or retuned here.

![Coarse seed at 1140,3505](outputs/dark-130552/lf-coarse-point1140-2x.png)
![Coarse seed at 1482,3734](outputs/dark-130552/lf-coarse-point1482-2x.png)

Across 21 frames and a 5×5-tile neighborhood around each point:

| Upright point | Median motion difference from Jamy-L, before → after | Fraction differing by >16 raw px, before → after |
| --- | ---: | ---: |
| 1140,3505 | 43.46 → 7.80 raw px | 81.5% → 28.8% |
| 1482,3734 | 47.76 → 2.08 raw px | 66.7% → 15.8% |

These measure agreement with a comparator, **not ground-truth accuracy**.
Improvement is more apparent at the second point; significant errors remain at
the first. In an 80×80 patch around each point, camera-green correlation with
Jamy-L in the Gaussian 8–24 px band rose from 0.973 to 0.992 and 0.966 to 0.992.
That is descriptive evidence, not proof of recovered true detail or an overall
win over Jamy-L.

Controls: the brighter tester's detail900 and flat1446 crops are numerically
unchanged. Its full CFA changes in 14.75% of pixels, with RMS difference 23.21
in the 16-bit output range; the largest-change 64px block was also inspected
at upright (2783,3104). Outdoor 734's entire CFA is byte-identical. Dark bin
high-pass standard deviation rises about 4.1%, while the inspected book patch
is effectively unchanged. These limited controls do not establish absence of
regressions elsewhere.

- [Dark experimental linear 1× CFA DNG](outputs/dark-130552/lf-coarse.dng)
- [Brighter experimental linear 1× CFA DNG](outputs/tester-095726/lf-coarse.dng)
- [Brighter largest-change crop](outputs/tester-095726/lf-bright-change-largest-change.png)
- [Measurements and validation](results-low-frequency-alignment.json)

Both DNGs pass ExifTool validation and exact LibRaw pixel roundtrips. AMaZE and
display exposure are not baked into the CFA files.

## Accuracy tests and timing

Host synthetic tests compare the original coupled matcher against the new seed
on the same grid, including flat/static noise, translations, rotation, zoom,
object motion, weak texture and repetitive/directional patterns:

- Development: 28 scene/seed pairs, four variants; accuracy metrics identical.
- Held-out: 56 pairs; 13 scene types unchanged. On the directional case, mean
  error fell 47.62 → 42.67 raw px, but the fraction above 2px worsened
  **0.9214 → 1.0**. Both methods fail this case.
- Extended: 64 pairs. Large-object-motion mean error fell 6.543 → 6.225 px and
  bad>2px fraction 0.1654 → 0.1585. Dim low-contrast mean error slightly worsened
  3.9842 → 3.9893 px, with unchanged bad>2px fraction. Other types unchanged.

The new mode is therefore a partial real-burst correction with mixed synthetic
results, not a demonstrated general accuracy improvement.

On the Xiaomi 13 Ultra, six synthetic frame pairs at 4096×2304 were timed in
21 alternating rounds, four workers. The median paired cost increase was
**0.179 ms / 1.04%** for alternate-pyramid construction plus matching. Individual
pair deltas range from -0.218 to +0.457 ms; JNI, the base pyramid and merge are
excluded. Both generated kernels used the same coupled subpixel mode.

Full 22-frame ESD4D replay at 4096×3072, ordered off/on/on/off/off/on:

| Mode | Times (ms) | Median (ms) |
| --- | --- | ---: |
| Off | 6310.63, 5977.29, 7218.99 | 6310.63 |
| On | 6339.87, 6172.64, 6275.24 | 6275.24 |

Total time is **unchanged within variation**, not a measured speedup. These runs
exclude diagnostic readbacks, DNG decoding and output export. All six outputs
exactly match their corresponding quality output. Eleven phone replays passed
in total; the complete preference name/type/value dictionaries were restored.
The application and instrumentation APKs build and are installed, version 27340.

## Reproduction and rollback

From PhotonCamera, with the burst already staged on the phone (replace the ADB
transport ID when reconnecting):

```sh
./gradlew :app:packageDebug :app:packageDebugAndroidTest
tools/burst-replay/.venv/bin/python tools/burst-replay/replay.py lf-repeat \
  --transport 74 \
  --device-input /storage/emulated/0/Android/data/com.particlesdevs.photoncamera/files/burst-replay/dark-130552 \
  --output tools/burst-replay/outputs/dark-130552 \
  --noise tools/burst-replay/outputs/dark-130552/first-noise-profile.json \
  --residual-fusion 0.5 --joint-green --hot-pixels --coarse-global
```

Omit `--coarse-global` for the original matcher. `--dump-atlas` records the actual
post-repair atlas. `--alignment-override FILE` uploads a same-sized FP32 RGBA
atlas for the motion-only ablation. `--dump-merge --dump-regions JSON` accepts
packed-raw `[x,y,width,height]` boxes. Diagnostics invalidate processing timings.

From `/mnt/B/AndroidStudioProjects/halide-align`:

```sh
cmake --build build --target align_accuracy alignburst_generator -j4
./build/align_accuracy coupled,coupled_global256 1536 1024 1401 4 7
./build/align_accuracy coupled,coupled_global256 1536 1024 1501 4 5 16
```

`coarse_prior=0` remains the generator default. CMake's Android AOT target now
also generates `alignburst_f16_global` with `coarse_prior=256`, `subpixel_mode=3`.
Raw measurements, atlas mappings, GPU diagnostics and timing CSVs remain local
under `outputs/low-frequency/`; full per-scene summaries are in the result JSON.

The [Photon patch](../../halide-coarse-seed.patch) isolates this task against its
starting state, including the optional diagnostics and new AOT binary. Check
with `git apply --check -R halide-coarse-seed.patch`, then reverse with
`git apply -R halide-coarse-seed.patch` from PhotonCamera. Reverse it before
earlier overlapping hot-pixel/alignment patches. The matching source patch is
`/mnt/B/AndroidStudioProjects/halide-align/coarse-global-seed.patch`; run the same
check/reverse commands there. Patch reversibility was verified in temporary
copies; later overlapping edits may require manual resolution. Large images,
bursts and diagnostic outputs are not included in either patch.
