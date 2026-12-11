# CPU histogram kernels

`photon_histogram.hpp` is the portable, synchronous data API: pass a host pointer, dimensions and byte pitch. No kernel owns the pixels or depends on Android, Vulkan, or any graphics API. Software bitmaps, mapped textures and staged texture copies all use this same reduction. Each pointer must stay valid for the duration of the call.

The Vulkan texture entry points (`rgbHistogram` and `gainmapHistogram`) are declared in `postpipeline/nodes/Histogram.hpp`. PostState supplies generic synchronized texture views; it does not choose the histogram algorithm. For a host-readable linear texture they synchronize the producer, honor the Vulkan subresource offset and row pitch, and use its mapped allocation directly. Otherwise they transfer to a host buffer before invoking the same data API. The two gain-map inputs can have different storage. No AHardwareBuffer is involved.

* RGBA8: sample `(0,0), (3,0), …` on every third row, ignoring alpha; 256-bin counts use the bytes directly. Other bin counts scale the UNORM samples. Return three concatenated histograms.
* RGBA16F: same lattice; each channel uses `truncate(clamp(value * (exposure[c] * (bins - 1)) + offset, 0, bins - 1))` in float32. Bins range from 16 to 16384 and row pitch is in bytes. NaN maps to zero.
* Gainmap: pool all three base bytes of **every** RGBA8 pixel into the first 256 counters. Count R16F scene luminance on the stride-three lattice, multiplied by 255, clamped and truncated, in the second 256. The caller keeps its existing median interpolation.

`generator.cpp` defines the shared sample/scatter reduction. Parallel schedules reduce private per-stripe bins before merging; large bin counts use fewer, wider stripes to bound scratch storage. The 256-bin byte path selects the serial kernel below four million pixels, including gallery previews. The standalone gallery timing harness can call its two schedules directly.

Android uses checked-in CPU-only Halide 21.0.0 AOT archives (`arm-64-android` / `arm-32-android`; kernels `no_runtime`, plus one matching runtime). Regenerate with `./generate.sh` on Linux with a C++17 compiler and Halide 21.0.0 including `libHalide_GenGen`. Set `HALIDE_ROOT` if the prefix is not `/usr`. Use `./generate.sh OUTPUT_DIR [arm64-v8a|armeabi-v7a]` for alternate output. Desktop builds generate native kernels at build time with CMake's Halide package. The shared library hides internal runtime symbols from the alignment library on Android/Linux.
