# Integer precise alignment (Android ARM64)

The ESD4D burst matcher uses this path for noise-aware accurate subpixel alignment without RefineNet or the global seed. Normalized half samples and multiplier/noise bit patterns enter an integer Q3 pyramid, Q12 fit, median filter and packed-field encoder. The original precise matcher can consume the same padded Q3 reference for unsupported alternates. Motion prewarping, RAW normalization, noise estimation, merge, legacy JNI and desktop alignment are separate.

After the 3×3 median, guarded motion rescue evaluates eight neighbors at tile radii 1, 4, 16 and 1, using a separate output buffer per round. A competing vector must disagree by at least two RAW pixels on an axis. The central 8×8 L1 patch must be visible for both vectors, and bilinear SAD at 1/16 texel precision must beat the incumbent by 12.5% plus 64 Q3 counts. Only the score is quantized: the chosen Q12 vector is packed once, after all rounds. This is mergeLab mode 22, not an extra subpixel fit. The post-pass is C++ and needs no AOT regeneration.

The application consumes the prebuilt no-runtime kernel and the existing Halide runtime. The pyramid schedules 16-row jobs through `forRawChunks`, sharing the Halide pool with RAW decoding and matching. Do not add a separate OpenMP team here: its idle workers can spin while Halide is matching. When changing the generator or pyramid padding, rebuild the ARM64 archive and header with Halide 21 on the host. Example from the repository root (Linux with libHalide_GenGen.a in /usr/lib):

```bash
set -eu
cpp="$PWD/app/src/main/cpp"
tmp=$(mktemp -d)
c++ -std=c++17 -O1 -I"$cpp/halide/include" "$cpp/esd4d/halide/integer/generator.cpp" \
  -o "$tmp/gen" -Wl,--whole-archive /usr/lib/libHalide_GenGen.a -Wl,--no-whole-archive -lHalide -ldl
(
  cd "$tmp"
  ./gen -g integer_align -e c_header,object -o . target=arm-64-android-no_runtime
  llvm-ar rcs integer_align.a integer_align.o
  cp integer_align.a integer_align.h "$cpp/halide/arm64-v8a/"
)
```

For validation, use the `BurstOptions` overload of `PreciseAlignment` and compare packed fields on a real burst. The lower-level width/height overload intentionally retains the original matcher. Include tests for the global seed, fractional exposures, out-of-range samples, and dimensions not divisible by four.
