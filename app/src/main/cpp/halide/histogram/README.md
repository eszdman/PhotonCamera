# CPU histogram kernels

`photon_histogram.hpp` provides a synchronous host API. The caller supplies pixels, dimensions, row pitch in bytes and output counters. Keep all buffers alive for the call. Pitches can include padding; half values and pitches must be two-byte aligned. No kernel depends on Android, Vulkan or a graphics context.

**All Halide kernels count every pixel in the supplied rectangle.** Sampling is a separate operation. Post-processing callers pass the dimensions and pitches of their gathered data, not the original texture. Never apply the sampling step again. The dense kernels ignore row padding and alpha.

* `rgba8` takes an original software RGBA8 bitmap. The CPU gathers samples at `(3*x, 3*y)` using the source byte pitch into a packed `ceil(width/3) × ceil(height/3)` temporary, then calls `rgba8Dense`. This preserves the gallery's original grid even for odd dimensions and padded rows.
* `rgba8Dense` and `rgba16f` return three concatenated RGB histograms with 16–16384 bins per channel. `rgba8Dense` uses bytes directly for 256 bins and otherwise scales UNORM values to `[0, bins - 1]` before truncating. `rgba16f` uses `truncate(clamp(value * (exposure[c] * (bins - 1)) + offset, 0, bins - 1))` in float32. NaN maps to zero.
* `gainmap` takes a full-resolution RGBA8 base and a separate R16F scene plane already gathered at stride 3. The first 256 counters pool the three base channels and sum to `3 * width * height`. The second 256 count scene luma multiplied by 255, clamped and truncated, and sum to `sceneWidth * sceneHeight`. The caller handles median interpolation.

`generator.cpp` defines the shared reduction. Parallel schedules merge private per-stripe histograms; large bin counts use fewer, wider stripes to bound scratch storage. The 256-bin `rgba8Dense` path selects `hist_serial` below four million dense pixels, otherwise `hist_parallel`. Gain-map base counts reuse `hist_parallel`. The standalone gallery timing harness can call both schedules directly.

## Build and test

Android uses checked-in CPU-only Halide 21.0.0 AOT archives (`arm-64-android` / `arm-32-android`; kernels `no_runtime`, plus one matching runtime). Regenerate both ABIs with `./generate.sh` in this directory on Linux with a C++17 compiler and Halide 21.0.0 including `libHalide_GenGen`. Set `HALIDE_ROOT` if the prefix is not `/usr`. Use `./generate.sh OUTPUT_DIR [arm64-v8a|armeabi-v7a]` for alternate output. The shared library hides internal runtime symbols from the alignment library on Android/Linux.

Desktop builds generate native kernels with CMake's Halide package. From the repository root:

```sh
cmake -S app/src/main/cpp/halide/histogram -B build/gather-data -DCMAKE_BUILD_TYPE=Release
cmake --build build/gather-data
ctest --test-dir build/gather-data --output-on-failure
```
