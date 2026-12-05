# Default noise-aware alignment

Accurate Halide alignment now automatically uses the bounded Gaussian shift-score
adjustment when the downsampled shot/read noise model supports it **and** the tile
contains structure above the expected noise. There is no separate experiment
switch. `Halide accurate subpixel` remains enabled by default and still permits
comparison with the older legacy matcher.

The Gaussian and wider-search tunables were removed. The wider-search ARM
archive and its production build recipe were removed too. Search radii, output
grid, final subpixel fit and CFA merge are unchanged by this follow-up. The older
global-coarse option remains off; dense flow refinement retains its existing
path. Previously saved values for the removed preferences have no effect.

## Why an additional guard was necessary

The first expanded validation exposed a failure in the earlier default-off
Gaussian: on very dark, uniform surfaces it relaxed the hard seed gate and let
noise move tiles. In the first four development seeds, mean drift was 0.117 raw
pixels with the original matcher and 0.709 with the unguarded Gaussian. Enabling
that version by default would have been premature.

The new guard uses the same 16 reference-pyramid samples already used for tile
brightness. Their first and second moments estimate spatial variance in the
encoded domain. If `V` is that measured variance and `N` the propagated paired
noise variance, the existing bounded Gaussian strength is multiplied by:

`texture_weight = clamp(V / max(N, 1) - 1, 0, 1)`

For equally exposed frames, `N` is roughly twice the reference noise variance.
This retains the original seed gate when spatial variation is noise-sized. It
does not filter the raw image or change the interpolation kernel. The existing
variance propagation through CFA averaging, sqrt encoding, and repeated
downsampling is described in [the earlier report](NOISE-SCORE-SEARCH.md).

The adjustment stays bounded by 64 SAD units and fades out for strong matches.
Missing, zero, negative, nonfinite or overflowing noise coefficients fall back
to the original accurate kernel. No per-candidate exponential is evaluated.
This is a conservative statistical guard, not a proof that every low-texture
tile has zero observable motion.

## Independent accuracy validation

Final held-out set: **264 analytic CFA pairs**, 22 scenes, seeds 2701–2712,
1536×1024. Images are independently sampled and noised from continuous scenes;
the truth does not use the aligner's interpolation. Both fields use the same
grid and existing 3×3 median. Results are mean Euclidean error in raw pixels.

| Scene | Previous accurate | Default noise-aware |
| --- | ---: | ---: |
| High noise | 0.34978 | 0.34221 |
| Dim low-contrast texture | 4.25088 | 4.14177 |
| Dim rotation | 0.76231 | 0.67581 |
| Dim local-object motion | 6.54596 | 6.35535 |
| Dim directional texture | 5.60993 | 5.54632 |
| Dim repetitive texture | 6.52933 | 6.55107 |
| Very dark uniform/static | 0.10846 | 0.10857 |
| Clean fractional motion | 0.15973 | 0.15973 |
| Clean directional texture | 35.51840 | 35.51840 |

All 12 low-contrast, dim-rotation and dim-object pairs improved in mean error.
The repetitive dark scene has a small regression: **+0.02174 px** on average,
with fraction over 2 px increasing from 58.20% to 58.35%. Individual noisy pairs
can worsen; this change is not uniformly better on every tile or scene.
The dark-flat drift increase is 0.00010 px on average, versus roughly 0.6 px in
the unguarded development case. Clean/daylight, ordinary night noise, rotation,
zoom, large shift, and the original directional test have identical metrics.

Another **176 pairs** test a noise model scaled to half or twice the generating
variance (seeds 2801–2804, same 22 scenes). Dim rotation and object motion improve
at both scales. With underestimated noise, dark-flat drift rises from 0.10152 to
0.11396 px; with doubled noise it is unchanged. These checks establish tolerance
to a moderate model error, not arbitrary calibration errors.

Detailed per-pair CSVs, rejected trials and summaries are in
`outputs/default-alignment/`; [results-default-alignment.json](results-default-alignment.json)
records the final measurements.

## Directional textures and Jamy-L

The user's observation is supported on the identical clean directional pairs:
over seeds 2701–2703, Photon averages **36.72 px**, while the pinned CPU-compatible
Jamy-L path averages **17.29 px**. This default adjustment does not fix that gap.
Both algorithms are evaluated at the same interior raw coordinates against
known translation; this comparison is not a visual sharpness score.

One-change ablations on those exact inputs:

| Jamy-L alignment | Mean error, raw pixels |
| --- | ---: |
| Full reference configuration | 17.29 |
| No per-level iterative refinement | 25.26 |
| Nearest motion propagation | 20.05 |
| Narrow intermediate search | 0.26 |

Full Jamy-L is better than Photon here, but is not infallible on these deliberately
ambiguous patterns. Its wider intermediate search can choose the wrong period;
its refinement and bilinear propagation recover part of the error. Stage
diagnostics, including borders, show mean error growing at raw/8 and then
falling at the finer levels. The real tester burst has different tradeoffs:
the earlier [real-burst ablations](NOISE-SCORE-SEARCH.md) found wider search
helpful there. Neither observation justifies blindly widening Photon's default.

Direct Photon trials of coarse squared error and bilinear propagation were also
rejected for this default: they improved some scenes but worsened directional
cases. For example, coarse squared error changed clean-directional error from
36.72 to 42.26 px on the three development seeds. Bilinear propagation's separate
12-seed validation includes a directional pair worsening by over 13 px. The
squared-error trial was removed from the source; existing research-only
propagation modes remain outside the production recipe.

The reference is Jamy-L commit `27c4655ae4752898e0ae6e9737697c4d89c95226`, using
the previously validated CPU port, not a claim of CUDA bitwise equivalence.
The fixed reference configuration matches the dark-burst comparison: FFT grey,
pyramid factors `[1,2,4,4]`, tile sizes `[32,32,32,16]`, search `[1,4,4,4]`, and
three ICA iterations per level. The Gaussian-pyramid/filtering difference has
not been isolated by these ablations.

## Phone output and runtime

The current debug app and instrumentation APK are installed on the Xiaomi 13
Ultra. Three device tests pass: invalid/missing/overflowing noise fallback,
same-grid subpixel accuracy, and fractional-vector CFA merging. Direct ARM
kernel checks also verify exact zero-noise identity with global seeding off/on.

The full bright 25-frame and outdoor 9-frame control outputs are byte-identical
to the earlier accurate outputs when replayed with the same noise profiles and
merge settings. The initial outdoor run accidentally used the embedded profile
instead of the comparison's calibrated profile; it is retained separately as
`outdoor-embedded-profile` and excluded from the matched control.

The 22-frame dark replay uses the original first-frame noise profile, residual
fusion 0.5, joint green and temporal hot-pixel correction. These merge settings
are held constant; this change does not enable those separate merge options by
default. AMaZE crops use identical processing and +1 EV display gain:

- [1140,3505](outputs/default-alignment/comparison-1140-3505.png)
- [1482,3734](outputs/default-alignment/comparison-1482-3734.png)
- [Previous maze location](outputs/default-alignment/comparison-1307-1692.png)
- [New 1× CFA DNG](outputs/dark-130552/default-noise-aware.dng)

The columns are old accurate, earlier unguarded Gaussian, current default, and
Jamy-L motion through the same Photon merge. Improvements are modest; the broad
coarse alignment errors at the reported texture points remain. The DNG matches
the output pixels exactly through LibRaw and passes ExifTool validation.

Balanced full-burst timing, one warm-up excluded, A-B-B-A-A-B:

| 22-frame processing | Median | Range, three runs |
| --- | ---: | ---: |
| Previous accurate | 6.384 s | 6.147–6.445 s |
| Default noise-aware | 6.337 s | 6.228–6.421 s |

The overlapping ranges support similar total cost, not a speedup claim. With
eight workers, 40 interleaved calls of the actual ARM kernels measured 22.00 ms
before and 21.65 ms after, also with overlapping timing distributions. Timed
replays have no diagnostic readbacks. Every baseline/default timing output is
byte-identical to its corresponding untimed output. Phone preferences are
restored after replay.

## Reproduction and rollback

In `/mnt/B/AndroidStudioProjects/halide-align`:

```sh
cmake --build build --target align_accuracy alignburst_generator
build/align_accuracy coupled,coupled_cgauss64_model_texturegate 1536 1024 2701 12 3 22
```

Append `0.5` or `2` to scale only the alignment noise model. For exact reference
inputs, set `ALIGN_ACCURACY_DUMP` to a directory and
`ALIGN_ACCURACY_DUMP_SCENES=oriented,dim_oriented,dim_repetitive`. Then use
`compare_directional_alignment.py --pairs DIR --output FILE.json` from the
burst-replay virtual environment. Android generation uses the existing
`alignburst_f16_gaussian` recipe with its new structure guard enabled internally.

Replay now uses the default automatically. `--alignment-noise-scale 0` is a
test-only baseline comparison and leaves merge noise unchanged. Removed
`--gaussian-score` / `--wide-search` flags fail explicitly instead of silently
selecting a different mode.

This follow-up is isolated in `../../halide-default-alignment.patch` and
`/mnt/B/AndroidStudioProjects/halide-align/default-alignment.patch`. Reverse
these before the older noise-search patches. Both patches include generated
artifact changes; unrelated work in the two directories is preserved.
