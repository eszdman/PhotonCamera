# Remaining tester hot pixels — 2026-11-17

All six newly reported spots in the previous `tester-corrected` DNG are removed
in the revised phone output. This is a follow-up to `HOT-PIXELS-LOCAL-EXCESS.md`.
The correction toggle remains off by default.

## Diagnosed misses

| Reported display coordinate | Raw defect coordinate | Previous rejection |
| --- | --- | --- |
| 788, 2930 | 2934, 2279 | One passing edge makes a neighbor brighter |
| 390, 2702 | 2706, 2677 | Temporal-image texture ratio 17.57, below 21 |
| 366, 524 | 528, 2701 | Temporal-image texture ratio 20.48, below 21 |
| Near 2266, 954 | 957, 809 | One dim sample and one passing edge |
| 2972, 1452 | 1456, 95 | One sample falls below the absolute 0.02 floor |
| 518, 3466 | 3470, 2549 | Two passing edges and an extreme excess sample |

Five locations follow the previously established four-pixel display crop. The
fourth was matched to the visible nearby peak at full upright (2262,957), rather
than assuming the approximate reported coordinate was the exact sensor site.
All six already passed the GPU proposal; no shader/proposal change was needed.

## Change

- Require weak isolated evidence in at least 80% of up to ten sampled frames,
  rather than all of them. Strong evidence still requires a strict majority.
  Three-frame and four-frame bursts retain the all-samples requirement.
- For five or more samples, trim one extreme from each end of the local-excess
  range used to reject changing impulses. Keep the noise-model-based allowance.
- Keep the original temporal-image texture check. If it rejects a candidate,
  also subtract the same-CFA background separately in each frame, then take
  the temporal median of those residuals. Background subtraction and temporal
  aggregation do not commute under moving scene content. The second estimate
  uses the same factor-21 spatial-support check and single-neighbor trim; it
  does not relax the texture threshold. Keeping both estimates preserves the
  earlier check's read-noise suppression on stationary content.
- Once a site has passed burst verification, apply the noise threshold without
  the proposal's absolute 0.02 floor during repair. Its dimmer frames can then
  be corrected too. The per-frame strict-maximum guard remains: a supported
  scene highlight can still prevent repair in that frame.

These changes apply to sparse sensor-site detection and repair before alignment
and merging. No listed coordinate is hardcoded. The existing interpolation,
candidate limits, borders, CFA mapping and alignment/merge settings are retained.

## Phone verification

Three full Xiaomi 13 Ultra replays used the same measured noise inputs as the
previous run, precise Halide, Lanczos-2, reconstruction strength 0.0, residual
robustness on, brightness robustness off and gyro off.

| Burst | Previous selected sites | Revised | Correction stage, whole burst |
| --- | ---: | ---: | ---: |
| Tester, 25 frames | 231 | 282 | 307 ms |
| Dark, 22 frames | 844 | 946 | 533 ms |
| Redmi daylight, 30 frames | 0 | 0 | 170 ms |

All previous sites are retained. Phone selections exactly match the offline
prototype. Of 51 additional tester sites, 48 recur independently at identical
sensor coordinates in the unrelated dark burst. The daylight output remains
byte-identical to correction disabled. These single-run stage timings are not
a repeated benchmark; the extra verification increases CPU work.

All six spots are absent in the inspected production AMaZE previews. Their
absolute post-merge same-parity median excess is below 0.001 (before: 0.0165 to
0.0811). This is a descriptive local check without a clean reference, not a
claim that every remaining defect in every image is found. Previous eleven
reported sites remain selected. Weak/intermittent sites, borders and clusters
remain possible limitations.

Fifteen JVM tests pass, including the six raw 9x9 patch sequences, excessive
outlier rejection, dim-frame repair, and preservation of supported highlights.
Existing optical-spot, noise, texture and exact non-target-pixel tests pass.
Both app/test builds pass; both DNGs validate with ExifTool and exact LibRaw
pixel roundtrips. Each replay restores preference overrides; installed app/test
APKs were backed up and restored with SHA-256 verification after the batch.

## Artifacts

- [Revised tester DNG](outputs/hotpixels-tester-second-followup/tester/hotpixels-corrected.dng)
- [Revised dark DNG](outputs/hotpixels-tester-second-followup/dark/hotpixels-corrected.dng)
- [All six regions, previous/revised, AMaZE at 3x nearest](outputs/hotpixels-tester-second-followup/reported-before-after.png)
- [Source diagnostics](outputs/hotpixels-tester-second-followup/source-inspection.json)
- [Phone results and measurements](outputs/hotpixels-tester-second-followup/results.json)

`hot-pixel-temporal-outliers.patch` at the repository root isolates this follow-up
against the preceding local-excess implementation. Check with
`git apply --check -R hot-pixel-temporal-outliers.patch` before reversing it with
`git apply -R hot-pixel-temporal-outliers.patch`. Earlier changes and the original
DNGs are preserved. Later overlapping edits may require manual resolution.
