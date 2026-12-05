# Tester hot-pixel follow-up — 2026-11-17

The file `outputs/noise-model-recheck/tester/fixed-on.dng` was generated with
hot-pixel correction **disabled**. Its `on` designation referred to residual
robustness. Its raw pixels exactly match `phone/tester-fitted-on.u16` from that
comparison. Enabling the previous detector removed nine of the eleven reported
spots; the other two exposed actual detector misses.

All eleven are corrected in the new **phone** replay, with production Photon
AMaZE used for the previews. The implementation remains a GPU candidate pass
followed by sparse CPU temporal verification and repair, before alignment and
merging. Python was used to inspect source patches and prototype the decision;
the delivered DNG pixels come from the Android pipeline.

## Cause and change

At reported display coordinates (968,2790), the defect failed the strong
first-frame proposal even though seven of ten sampled frames passed it. At
(1004,2932), the proposal passed, but only three samples met the old strong
center-minus-maximum-neighbor criterion. Changing scene content also violated
the absolute-center-amplitude stability check. Both sites retain a stable
positive excess relative to their local same-CFA median.

- Use the existing weak threshold for the GPU proposal: 3 sigma at the default
  setting, retaining the 0.02 normalized floor. Proposal alone never repairs.
- In verification, measure center excess above the median of the eight
  same-parity neighbors, excluding the center. Require weak evidence in every
  sampled frame and strong 6-sigma evidence in a strict majority, as before.
- Require the center to exceed **all** eight neighbors in every sampled frame.
- Check temporal stability of the **local excess**, instead of absolute center
  intensity. The noise allowance still includes the center's shot noise.
- Retain the temporal texture-ratio guard, candidate/site limits, border guards,
  and directional CFA interpolation. Use the same local-excess/strict-maximum
  guard before repairing each frame, including unsampled ones.

The correction toggle remains off by default. No alignment or merge change is
included in this follow-up.

## Validation

Same measured noise profiles as the prior noise-model comparison, adaptive fit
disabled to hold those inputs fixed, precise Halide, Lanczos-2, reconstruction
strength **0.0**, residual robustness on, brightness robustness off, gyro off.

| Burst | Previous detector | Revised detector | Whole-burst correction stage, previous / revised |
| --- | ---: | ---: | ---: |
| Tester, 25 frames | 127 | 231 | 214 / 232 ms |
| Dark, 22 frames | 506 | 844 | 273 / 437 ms |
| Redmi daylight, 30 frames | 0 | 0 | 103 / 106 ms |

All previous selected sites are retained. Phone selections exactly match the
independent Python prototype in all three bursts. The revised daylight CFA
output is byte-identical to correction disabled. These are individual quality
run timings, not a repeated performance benchmark; the dark burst does more
sparse verification and repair than before.

Of 104 newly selected tester sites, 99 are independently selected at identical
sensor coordinates in the unrelated dark scene. The remaining five were also
inspected in paired AMaZE crops. This is useful corroboration, not a clean
ground-truth measurement or proof that every selected site is defective.

The user's display crops remove four border pixels on each edge. Exact reported
sites therefore map to full upright `(x+4,y+4)` and raw `(y+4,3071-x-4)` for this
orientation-6, 4096×3072 input. All eleven exact sites are selected. After merge,
their maximum absolute excess over a 3×3 same-parity median is 0.00318; this is
a descriptive measurement, not reconstruction error against a clean reference.

- Twelve JVM tests pass, including both missed sites as FP16-normalized 9×9
  patches from all 25 frames. Every non-target pixel stays exactly unchanged.
  Existing noise, moving-highlight, optical-spot, texture, adjacency and invalid
  input tests pass, plus a new changing-background optical-spot/edge control.
- Forty-eight GPU proposal checks pass across CFA shifts, exposure scales,
  thresholds 3/6, buffer overflow and poisoned padding. A weak-only candidate
  exercises the newly used proposal threshold.
- Debug app and instrumentation builds pass. All six phone quality replays
  (three previous, three revised) complete. The installed app/test APKs were
  backed up before each batch and restored with SHA-256 verification; replay
  restores its preference overrides.
- Both new DNGs pass ExifTool validation and exact TIFF/LibRaw pixel checks.

## Outputs and rollback

- [Corrected tester DNG](outputs/hotpixels-tester-followup/tester-corrected/hotpixels-on.dng)
- [Corrected dark DNG](outputs/hotpixels-tester-followup/dark-corrected/hotpixels-on.dng)
- [All eleven reported regions, off/on, AMaZE at 3× nearest](outputs/hotpixels-tester-followup/reported-corrected.png)
- [Five additional inspected sites](outputs/hotpixels-tester-followup/additional-checked.png)
- [Measurements and verification](outputs/hotpixels-tester-followup/results.json)

`hot-pixel-local-excess.patch` at the repository root isolates the production
and test changes against the state immediately before this follow-up. Check
`git apply --check -R hot-pixel-local-excess.patch` before reversing it with
`git apply -R hot-pixel-local-excess.patch`. Earlier hot-pixel, alignment, merge
and noise-model changes are outside this patch. Recheck if later edits overlap.

Weak/intermittent defects, some clusters and the outer four-pixel border can
still be missed. Stationary isolated scene points remain ambiguous without
sensor calibration. The listed controls do not establish universal safety.
