# Warm-pixel follow-up, November 15, 2026

The visible defects around all four reported upright points — **(1508,3579),
(2659,3717), (508,367), (1112,509)** — are removed in the updated phone replay.
The existing hot-pixel toggle remains **off by default**. Repair still happens
in each frame's sensor coordinates, before alignment, GPU warp and merging.

## Why the previous detector missed them

The source frames show persistent bright sensor sites. Single-frame noise made
the reference texture ratio too low: the affected sites had ratios around
10–19, below the required 21. Some frames also fell below the strong 6-sigma
isolation threshold even though the same site was consistently bright across
the burst. Two neighboring defects inflated each other's surrounding residuals.

These were false negatives of the conservative detector, not defects introduced
by the merge. The original GPU proposal already included them; its threshold
and shader did not need changing.

## Change

- Keep the strong reference proposal, the stable-amplitude check, mapping and
  border guards, and candidate limits.
- Require isolation at 3 sigma in every sampled frame and at 6 sigma in a strict
  majority, rather than requiring 6 sigma in every frame. These values follow
  the existing detection tunable; the 0.02 normalized excess floor remains.
- Evaluate local texture on a temporal median of the candidate's 9×9 sensor
  neighborhood, using the same up-to-ten sampled frames. This suppresses random
  noise in the decision without filtering the output image.
- Discard only the largest of 24 surrounding residual magnitudes before taking
  their mean, so one neighboring defect cannot veto another. Keep the same
  factor of 21. This is an extension to the original RT-inspired check, not a
  claim that RawTherapee uses this temporal or trimmed variant.
- After a site is confirmed, use the 3-sigma per-frame guard before directional
  same-color repair. An overlaid scene highlight can still prevent replacement.
  Repairs remain gathered before writes and exclude known defective neighbors.

The extra computation is sparse CPU verification. It does not change Halide,
its grid, the merge shader or the CFA sampling method. Original input DNGs and
previous output DNGs are preserved.

## Phone evidence

Same settings as the original comparison: accurate Halide, residual fusion 0.5,
corrected robustness, joint-green enabled, gyro/refinement off, merge strength
-0.5. Both compared modes use identical noise profiles: first embedded profile
for dark/tester, measured calibration for outdoor 734. All previews use Photon
AMaZE and a common display transform, without added sharpening or denoising.

| Burst | Previous selected sites | Revised selected sites | Result |
| --- | ---: | ---: | --- |
| Dark 130552, 22 frames | 218 | 445 | All 218 retained; six inspected missed sites now selected |
| Tester 095726, 25 frames | 58 | 131 | All 58 retained; inspected fine detail preserved |
| Outdoor 734, 9 frames | 0 | 0 | Merged CFA remains byte-identical to disabled correction |

Each pair below is previous/revised; coordinates label the user's reported
regions. The six exact raw sites are recorded separately in the result JSON,
including the pair near the first region.

![Reported warm pixels, previous/revised, AMaZE 3× nearest](outputs/hotpixels-followup/reported-before-after.png)

At the six inspected sites, merged CFA excess over the neighboring same-parity
median was 0.070–0.160 before. After correction, absolute excess is at most
0.00377. This is a descriptive local measurement, not a clean-reference error.
The surrounding scene and CFA color responses differ between sites.

Downloads and controls:

- [Updated dark CFA DNG](outputs/dark-130552/hot-temporal-corrected.dng)
- [Updated brighter tester CFA DNG](outputs/tester-095726/hot-temporal-corrected.dng)
- [Tester detail comparison](outputs/tester-095726/hot-temporal-detail900.png)
- [Dark maze-area comparison](outputs/dark-130552/hot-temporal-maze1307.png)
- [Measurements, timings and test results](results-hot-pixels-temporal.json)

The DNGs are linear 1× CFA; display exposure and AMaZE are not baked in. Both
pass ExifTool validation and exact TIFF/LibRaw pixel roundtrips.

## Processing time

The full 22-frame ESD4D replay was repeated off/on/on/off/off/on on the connected
Xiaomi 13 Ultra at 4096×3072, excluding input DNG decoding and output export.

| Mode | Times (ms) | Median (ms) |
| --- | --- | ---: |
| Off | 5672.52, 5957.75, 6183.58 | 5957.75 |
| Revised correction | 6309.58, 6079.72, 6160.22 | 6160.22 |

The observed median difference is **+202 ms / +3.4%**. Ranges overlap and there
is drift across the sequence, so this is not a precise or universal overhead
estimate. The correction stage itself took **296, 309 and 311 ms**, compared
with 207–222 ms in the previous implementation's earlier run. The quality run
took 317 ms for this stage; the brighter tester took 233 ms and outdoor took
63 ms. The sparse temporal check therefore adds roughly 0.1 s to the previous
stage cost for this dark burst. No CPU/GPU optimization claim is made.

All six timing outputs exactly match their respective quality outputs; disabled
correction still matches the earlier disabled dark output byte-for-byte.

## Validation

Ten JVM tests pass. New coverage includes six small 9×9 raw patch fixtures from
ten sampled source frames at the missed sites, checking that only the proposed
site is changed; 24 optical spot configurations spanning all Bayer layouts,
subpixel phases, widths and channel responses; and a no-majority noise case.
Existing moving-point, texture/noise, highlight, adjacent-defect/order,
border/invalid-input and exact healthy-pixel checks still pass.

The source fixture is `app/src/test/resources/burst-hot-pixels.txt`, containing
10-bit samples with black 64 and white 1023. It contains no full photographs.
The unchanged proposal shader retains the previous 24 GPU oracle checks.
Build and scoped test command:

```sh
./gradlew :app:testDebugUnitTest \
  --tests com.particlesdevs.photoncamera.util.BurstHotPixelFilterTest \
  :app:packageDebug :app:packageDebugAndroidTest
```

The debug application and test APKs were installed on the connected Xiaomi
13 Ultra. Nine full phone replays passed (three quality and six timing). The
before/after preference name/type/value dictionaries match exactly. Replay
still uses `--hot-pixels`; no new tunable is needed.

## Limits and rollback

Only the reported regions and listed controls were inspected. Real bursts have
no clean ground truth; selecting 445 sites does not prove that every site is
defective. Weak/intermittent defects, larger clusters and the outer four-pixel
border can remain. A stationary isolated scene point remains ambiguous without
sensor calibration. That is why the toggle stays off by default.

[`../../hot-pixel-temporal.patch`](../../hot-pixel-temporal.patch) isolates this
follow-up against the previous hot-pixel implementation. From the repository
root, use `git apply --check -R hot-pixel-temporal.patch` before reversing it
with `git apply -R hot-pixel-temporal.patch`. Reverse this follow-up first if
also reverting `hot-pixel-correction.patch`. Later overlapping edits may need
manual resolution. Large outputs and diagnostic prototypes remain local.
