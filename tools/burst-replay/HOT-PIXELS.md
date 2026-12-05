# Burst hot-pixel correction

This records the initial implementation. The current detector includes the
[November 15 temporal verification follow-up](HOT-PIXELS-TEMPORAL.md), which
replaces the single-frame texture test and strict all-frames strong threshold.
Reverse its patch before reversing the original patch documented below.

Implemented and measured November 14–15, 2026. The existing **ESD4D / Merge /
Enable hotPixel correction** toggle still defaults off. Correction runs on each
frame's normalized CFA buffer **before Halide alignment, gyro prewarp and merge
resampling**. It produces 1× CFA and leaves the saved input DNGs untouched.

## Why replace the old correction?

The old unaligned-average detector used a low median-deviation threshold and
could mark healthy texture. It also corrected a GPU image while reading its
neighbors from that same image, making nearby repairs dependent on invocation
ordering. It repaired uploaded merge textures, leaving Halide's CPU input
buffers uncorrected.

RawTherapee 5.13's
[Bayer hot/dead-pixel detector](https://github.com/RawTherapee/RawTherapee/blob/1924179107995b01b73cdc7f4fe91e44fc8227a7/rtengine/badpixels.cc#L477)
has no explicit saturation test. It compares the center's same-CFA median
residual with surrounding high-frequency residual activity. Its default
threshold corresponds to 21 times the neighboring mean magnitude. Its repair
uses directional same-color pairs and excludes known bad neighbors. This
implementation borrows those safeguards and adds burst persistence checks.

## Detection and repair

1. A GPU pass proposes isolated bright reference pixels above all eight
   same-parity neighbors. Required excess is
   `max(0.02, sigma * sqrt(S * maxNeighbor + O))`, with
   `sigma = max(6, 4 * detectThr)`. Noise is in the single-frame sensor domain,
   before merge-strength scaling. Dispatch, CFA padding and borders are bounded.
2. Only these sparse candidates are read on the CPU. Each must pass the same
   isolation test in up to ten evenly spaced frames, including first and last.
   Its amplitude range must fit the conservative noise threshold. The reference
   must also pass the RT-style local texture test, using a cached 9×9 raw patch.
3. Confirmed sites are repaired separately in every frame, in sensor coordinates.
   Isolation is checked again so an unsampled real highlight over that site is
   not replaced. Directional same-color interpolation uses inverse gradient
   weights with a noise floor; green sites can use closer diagonal greens.
   Marked defects are excluded from interpolation. All replacements for a frame
   are gathered before writing any of them, avoiding order-dependent repairs.
4. The already-uploaded reference is refreshed. Halide and subsequent GPU
   uploads consume the repaired normalized buffers.

At least three frames and consistent crop/binning mapping are required.
Overfull proposal or confirmed-site lists skip correction, instead of selecting
an arbitrary subset. The four-pixel outer raw border is skipped. There is no
full-image CPU filtering and no persistent sensor defect map.

## Phone comparisons

All comparisons use the existing accurate Halide grid, gyro/refinement off,
residual fusion 0.5, corrected robustness and the opt-in joint-green sampler.
Both sides of each comparison use the same fixed noise profile. Dark and tester
use the first embedded profile, avoiding their previously documented duplicate
noise tags; outdoor uses the existing measured calibration. Merge strength is
-0.5. Photon previews use the app's AMaZE shaders with the same display transform
and +1 display EV, without added sharpening or spatial denoising. Exported DNGs
are linear CFA without the display exposure baked in.

| Burst | Frames | Proposed raw sites | Confirmed sites | Control/result |
| --- | ---: | ---: | ---: | --- |
| Dark 130552, ISO 1118 | 22 | 605 | 218 | Marked bright defect and color halo removed |
| Tester 095726, ISO 232 | 25 | 1981 | 58 | Same fixed sensor defect removed; inspected texture retained |
| Outdoor 734 | 9 | 1330 | 0 | Enabled and disabled merged CFA are byte-identical |

The visible dark defect is raw **(942,293)**, upright **(2778,942)**. Its normalized
merged value drops from 0.989746 to 0.015839; its same-phase local median is
0.015801 after correction. The corresponding brighter tester value drops from
0.825681 to 0.275151, near its local median 0.274662.

Only five of the 218 selected dark reference sites were saturated; none of the
58 selected brighter reference sites were saturated. A saturation-only detector
would miss many selected warm defects. These real bursts have no clean ground
truth: selection counts alone do not establish that every selected site is bad.

Before/after, existing joint-green merge on the left and correction on the right:

![Dark defect, AMaZE, 3× nearest](outputs/dark-130552/hot-correction-hot2778-3x.png)

![Brighter tester detail near upright (900,2868)](outputs/tester-095726/hot-correction-detail900-3x.png)

Local outputs:

- [Corrected dark DNG](outputs/dark-130552/hot-corrected.dng)
- [Corrected brighter tester DNG](outputs/tester-095726/hot-corrected.dng)
- [Dark maze-area comparison](outputs/dark-130552/hot-correction-maze1307-3x.png)
- [Machine-readable measurements and coordinates](results-hot-pixels.json)

## Processing cost

Xiaomi 13 Ultra, 4096×3072, 22 frames; full ESD4D processing, excluding DNG input
decoding and output export. Six runs ordered off/on/on/off/off/on:

| Mode | Processing times (ms) | Median (ms) |
| --- | --- | ---: |
| Off | 6889.80, 6059.52, 6068.34 | 6068.34 |
| On | 6248.35, 6255.38, 6291.76 | 6255.38 |

Observed median change is **+187 ms / +3.1%**. The first off run is slower, so
this small sample is not a universal cost estimate. The new stage itself took
207, 213 and 222 ms: GPU proposal/readback 22–30 ms, sparse CPU verification and
repair 168–190 ms, plus reference refresh. All timing outputs match the
corresponding quality runs byte-for-byte. The sparse CPU work is measurable;
this is not an all-GPU implementation.

## Validation and replay

Seven JVM tests passed, covering all four Bayer layouts, adjacent defects,
candidate-order independence, moving points, changing amplitudes, clipped edges,
optical highlights, texture/noise, unsampled highlights, borders, short bursts,
invalid noise and overfull lists. Twenty-four GPU proposal checks passed against
an independent raw-coordinate oracle, covering every CFA origin, exposure scale,
overflow, poisoned padding and non-workgroup-aligned dimensions.

Eleven full phone replays passed. The disabled dark output exactly matches the
prior joint-green result. Both exported DNGs pass ExifTool validation and exact
TIFF/LibRaw pixel roundtrips. Application and instrumentation APKs built and were
installed. Before/after preference name/type/value dictionaries match exactly;
the user's original disabled hot-pixel setting was restored.

Run from the repository root:

```sh
./gradlew :app:testDebugUnitTest \
  --tests com.particlesdevs.photoncamera.util.BurstHotPixelFilterTest \
  :app:packageDebug :app:packageDebugAndroidTest
tools/burst-replay/.venv/bin/python app/src/test/python/hot_pixel_proposal_test.py \
  --report tools/burst-replay/outputs/hotpixels/gpu-proposal-tests.json
```

Add `--hot-pixels` to an existing `replay.py` command to enable this correction;
omit it for the disabled control. The instrumentation argument is
`-e hotPixels true`. Replay saves and restores the preference on normal
completion/failure. As with earlier replay experiments, an external force stop
can interrupt restoration.

## Limits and rollback

Weak, intermittent, dark or clustered defects may remain. A stationary isolated
scene point can be indistinguishable from a sensor defect without calibration;
the outdoor zero-change result and synthetic controls are not a guarantee for
all healthy photographs. The toggle remains off by default. Noise-profile
accuracy still matters, and this change does not repair conflicting DNG tags.

[`../../hot-pixel-correction.patch`](../../hot-pixel-correction.patch) isolates
this change against the pre-hot-pixel working files, preserving earlier imaging
work. To revert it from the repository root:

```sh
git apply --check -R hot-pixel-correction.patch
git apply -R hot-pixel-correction.patch
```

If reverting the earlier experiments too, reverse this patch first, then
`cfa-joint-green.patch`, then their earlier prerequisite patches. Subsequent
edits to the same files may require manual resolution. Large burst inputs,
reference sources and rendered outputs remain local and ignored.
