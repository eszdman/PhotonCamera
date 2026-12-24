<!--
Created by eszdman on 19.11.2026.
-->

# Native ESD4D

`processBurst` in `Burst.hpp` takes sensor metadata and a sequence of Bayer frames.
It returns the merged, sensor-sized normalized FP16 Bayer plane, the KernelNet
parameter map and its dimensions, the applied and measured noise models, and any
confirmed hot-pixel sites. Pass the frame vector with `std::move` to transfer
ownership and release each alternate frame after upload.

`processBurst` in `ESD4D.cpp` registers and runs the
once-per-burst stages with the same `KomputePipeline` used by C++ PostPipeline.
It selects noise estimation and hot-pixel repair from the capture settings.
Alignment starts before KernelNet so the matcher can work while the reference
kernel map is generated.

`MergeFrames::run` in `nodes/MergeFrames.cpp` generates the kernel map once
from the reference guide and calibrated noise. It seeds the accumulator with
the packed reference, takes each alternate and its motion
field from the matcher and packs its Bayer samples. In the loop the warp reads
the packed source, previous accumulator and motion field, then writes the aligned
quads. The combine reads those quads, the previous accumulator, support weights
and kernel map, then writes the next accumulator. The queue submits both operations
together. After the final alternate the node reads back a normalized Bayer plane.

Shader variants, parameters and bindings live with the loop in
`nodes/MergeFrames.cpp`. Packed-frame replay uses the same programs and can skip
warp for aligned inputs. CFA coverage uses an identity warp for those inputs to
generate per-site weights.

Once burst calibration finishes, the merge feeds Vulkan through two reusable
upload slots. The CPU can pack the next Bayer frame while the GPU warps and
combines the previous one. Reusing a slot waits for its fence, and requesting
the final Bayer plane drains the queue. CPU-written staging buffers transfer
packed pixels to Vulkan images; they are not bound as storage buffers in either
merge pass. Warp and combine exchange the aligned image directly without a
buffer round trip. The legacy `mappedBayerInput` setting is still accepted for
saved settings and replay compatibility, but it no longer changes the upload path.

PostPipeline and ESD4D share the typed shader API. `setVar` supplies a reflected
shader parameter. `setVars(params)` copies the full generated `Shader::Parameters`
block. `bindInputs(...).writeTo(...)` records the operation in
the caller's Kompute sequence. The merge calls `evalAsync()` once per frame,
after recording warp and combine. Each dispatch records its own push constants.
Each slot owns its cached descriptors until its sequence completes.

The pipeline normalizes RAW counts using per-site black levels and builds the reference
square-root quad luma once. The image-only noise network samples four sparse grids
from its valid columns and returns RAW shot noise, read noise and confidence.
The app loads `assets/models/noise_estimator_image.ncnn.param` and its companion
`.ncnn.bin` once through ncnn. The files contain the FP32 prediction and confidence
heads, feature normalization and black-frame fallback. Standalone replay embeds
the same two assets.
The capture resolves the pair against noise memory before KernelNet consumes the
same guide and its noise sigma. Optional hot-pixel repair uses the resolved
coefficients and refreshes the packed Bayer reference for merging. It matches each
alternate to the reference, warps the CFA samples and accumulates on Vulkan.
Warp and Rapid share motion evaluation in `include/motion.glsl`.
Warp, Combine, Rapid and Phased guard use `texelFetch` for
read-only inputs; interpolation is still explicit. Outputs and read/write support
planes remain storage images. Rapid computes one RGBA16F comparison proxy per
quad instead of recomputing workgroup halos. Phased reuses that plane for warp
after the stencil reads finish. The frame must fit a 2D image. Each pass uses at
most four storage images. Combine uses four combined samplers and four storage
images; Rapid merge uses six combined samplers and three storage images.

The profiled Radeon RX 9070 XT uses 64 × 1 for robust combine and the Lanczos2
warp with per-tile motion and zero residual fusion. The same passes use 8 × 8
on Android, on unmatched devices and for dispatches exceeding the device's
row-count limit. KernelNet runs through ncnn independently of this selection.

## Desktop

Install Python 3, Clang for tunable discovery, CMake, a C++17 compiler, the Vulkan SDK/loader and a compute-capable
driver. Put the host tools `glslc`, `spirv-opt`, `spirv-val`, and `spirv-dis` on PATH. Install the Halide
21 development package for the shared PostPipeline histogram kernels and the default precise matcher.
CMake builds the included generators and caches their native kernels. Disabling the local Halide
alignment option still allows supplied motion or identity alignment, but does not disable histogram generation.

From the app directory run

```sh
cmake -S src/main/cpp/esd4d -B build/esd4d-pc -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/esd4d-pc
ctest --test-dir build/esd4d-pc --output-on-failure
build/esd4d-pc/esd4d_burst burst.txt merged.f16
```

Vulkan sources live under `../shaders/`: `esd4d/` for merge, `post/` for
post-processing and `flownet/` for ncnn. In Android Studio, sync Gradle and
open the `cpp/shaders` node directly under `app` in the Android view. This
custom source root points to the same files CMake builds, not an asset copy.
The GLES merge fixtures are generated for tests only.
The first configure downloads the pinned Kompute and CMakeRC sources. Each GLSL
entry and its transitive includes have build-time dependencies. CMake compiles
ESD4D and post variants to Vulkan 1.1 SPIR-V, validates and embeds them with CMakeRC.
Editing a common include rebuilds its consumers. Shader compilation and model
files for KernelNet are independent of the process working directory.

Enable post-processing SPIR-V optimization with `-DPHOTON_OPTIMIZE_POST_SPIRV=ON`
in CMake or `-PphotonOptimizePostSpirv=true` in Gradle. This opt-in build
uses `spirv-opt` to remove dead branches, functions,
and redundant local loads and stores. It preserves descriptor bindings and checks
the host ABI against the optimized module. The general `-O` sequence changed
FP16 results in the AMaZE Nyquist refinement and the ESD3D2 steered filter and
guided upsampler on Adreno 740. The desktop tone pass also showed drift on RADV.

To check a compiler change, configure `build/esd4d-pc` with optimization enabled
and `build/post-reference` with the same toolchain and optimization disabled.
Build `post_replay` in both directories and
run both executables on the same GPU with the same merged Bayer input, for example

```sh
for build in build/post-reference build/esd4d-pc; do
    "$build/postpipeline/post_replay" sdr 4096 3072 1024 merged.f16 "$build/sdr.rgba8"
    "$build/postpipeline/post_replay" gainmap 4096 3072 1024 merged.f16 "$build/gain.rgba8"
done
cmp build/post-reference/sdr.rgba8 build/esd4d-pc/sdr.rgba8
cmp build/post-reference/gain.rgba8 build/esd4d-pc/gain.rgba8
```

Post-processing writes FP16 samples only to RGBA16F storage images. Scalar
planes pack four horizontal pixels per texel; two-channel gradients pack two.
Clamp or apply the border policy in logical pixel coordinates before selecting
a lane. Writers own a complete texel and zero unused lanes at the right edge.
R16F is sampled-only for the exposure curve. Neither merge nor post requires
Vulkan's shaderStorageImageExtendedFormats feature.

LocalLaplacian2 uploads its remap table once per render as a 512 × 24 R32F
texture. The packed remap and both reconstruction passes use a hardware texture
gather and apply the original bilinear weights. Kernel denoise uses hardware
R32F filtering when supported and interpolates four gathered taps otherwise.

A replay manifest starts with width, height, CFA (RGGB=0, GRBG=1, GBRG=2,
BGGR=3), white level, four black levels in sensor raster order, shot and read
variance coefficients, and matcher. Each subsequent line specifies a plane
file, sample format, exposure layer multiplier, and ISO. The first frame is the
reference. Frame paths are relative to the manifest and may be quoted.

```text
4096 3072 3 1023 64 64 64 64 0.00001936 0.000000049 halide
reference.u16 u16 1 1118
alternate.u16 u16 1 1118
short.u16 u16 2 1118
```

Use `u16` for little-endian 16-bit sensor counts or `f16` for normalized
binary16. For Android packed RAW planes, remove row padding and use the
matching manifest format:

| Format | Pixels per group | Upper bytes | Remaining low bits |
| --- | ---: | ---: | --- |
| `mipi10` | 4 | 4 | 2 per pixel in 1 byte |
| `mipi12` | 2 | 2 | 4 per pixel in 1 byte |
| `mipi14` | 4 | 4 | 6 per pixel in 3 little-endian bytes |

Each group starts with the upper eight bits of each pixel in order. The
low bits follow, with the first pixel in the least significant bits. For a
short final group of N samples the buffer API uses N upper bytes followed by
`ceil(N * (depth - 8) / 8)` low bytes. `unpackSensorBits` uses contiguous
LSB-first samples at other depths. Legacy `raw10` manifests are converted
from LSB-first on load. Camera capture automatically repacks `RAW_SENSOR`
into Android RAW10 or RAW12 when eligible, not RAW14.

With Halide streaming, `NormalizeFrames` includes the reference decode. The
worker timings are totals for alternates: `prepareRawPlane` covers buffer
initialization and ownership changes, `decodeRaw` fuses unpacking and FP16
normalization, and `repairRaw` covers final hot-pixel correction. Sum these
three to compare against the old `decodeRaw`. `decodeBufferWait` is time
waiting for the merge to return a plane, not CPU decode work. Worker timings
overlap the merge and should not be added to wall time.

### Indexed CRAW gallery replay

The gallery uses `crawstill::IndexedReader` with a path or duplicated seekable
file descriptor. Pipes and partial assets are staged first. The opening scan
validates the index, reads metadata and probes the codec headers without
reading compressed Bayer payloads. `BurstFrame::sourceIndex` stays in file
order even when calibration or the HDR schedule selects a later reference.
Only requested frames are fully checksummed and decoded. A failed decode or
cancelled replay aborts publication. Unmatched video frames are not decoded.

Set `BurstOptions::loader` only with metadata-only frames. Its lifetime must
cover `processBurst`; no loader call overlaps another. The default in-memory
API remains available. The loader produces source samples in the descriptor's
format. The pipeline normalizes them in place. Temporal detection reads up to
15 sample frames per batch and saves sparse neighborhoods. Eligible early
alternates are retained for merge. File replay never updates defect history.

The app uses up to three in-flight alternate planes for packed RAW and CRAW,
including with alignment off. The ring reserves descriptors up front but grows
pixel storage on demand. Once the pyramid is built, the first decode can reuse
the reference. After CPU packing any returned plane can serve the next decode,
regardless of ring position. One drained plane supplies final output storage.
The separate Vulkan upload slots still wait for their own fences. External
motion providers retain the reference. The file directory and per-frame metadata
still scale with count; the 64 MiB directory ceiling, available memory and
device limits still apply.

CRAW prefetch is off: the alignment worker loads each frame before matching it.
`CrawInputWallMs` includes the scan and cumulative read, checksum and decoder
times. Streaming work overlaps merge; compare total wall times, not the sum of
these counters. The `CrawReplay` log reports actual decodes and detector cache hits.

The **Extended precision** merge setting (`extendedPrecision`, default off)
retains FP32 estimates between merges, including both Phased estimates, while
keeping packed RAW and final output FP16. Budget about 4 extra bytes per raw
pixel (8 for Phased).

### Standalone output

The replay output is a headerless binary16 plane.
Use `--fixed-noise` to replay the supplied noise coefficients directly and
`--merge-strength stops` to reproduce the camera setting.
Use `refineNet` to refine the Halide field on the raw/2 guide, `halide` for the coarse field, or `off` to disable local matching. The replay tool also accepts the older names `lk` for dense refinement and `pyramid` for Halide.
The API also accepts per-frame gyro/OIS homographies in
column-major raw-pixel coordinates and a caller-supplied motion provider.
Camera metadata conversion and persistent noise storage belong to the caller.
Supply a stored calibration and commit callback through `BurstOptions::calibration`.

Enable the optional FlowNet provider with `-DESD4D_FLOWNET=ON`. Desktop builds
use an installed ncnn package (`ncnn_DIR` can point to its CMake config).
Select it in the manifest with `flownet "model.param" "model.bin"` in place of
`halide`, or set `BurstOptions::motion` using `makeFlowNetMotion`. This provider
runs the existing ncnn graph and custom layers on CPU. Kompute performs the
guided flow upsampling, warp and merge.

## ESD4D tunables

Declare annotated fields in the source that owns the operation. `ESD4D.cpp`
owns aligner and gyro selection, `nodes/Alignment.cpp` owns the Halide matcher
controls, and `nodes/MergeFrames.cpp` owns warp sampling and residual fusion.
CMake collects node declarations for both native compilation and settings discovery.
Add a new settings struct as a base of `Esd4dTunables` in `Tunables.hpp`.
Base order determines the packed field order.
Each new field in that struct is automatically included in the preferences
and the packed snapshot. A checkbox takes the field's native type and default.

```cpp
TUNABLE_OPTION("Merge", "CFA residual robustness", "")
bool cfaResidualRobustness = true;
```

Read settings from the burst snapshot, for example `options.tunables.cfaResidualRobustness`.
Numeric sliders use `TUNABLE(category, title, description, min, max, step)`. Pass `""` for an empty description.
For a menu use an enum class. An enumerator may carry a `TUNABLE_LABEL` for display.
The existing field and enumerator names identify saved preferences.

Clang discovers annotated fields of the `TUNABLE_GROUP` and evaluates their
C++ default initializers. CMake emits the native member visitor and a matching
metadata array. On Android, `TunableSettingsAdapter` reads that array once via JNI.
The settings screen, backup and restore, and the ESD4D packet writer all use those
field descriptors. Stored keys use `pref_tunable_<group>_<field>` in lowercase.
The first slot of the merge packet carries the native schema identifier.

The JNI entry point refreshes the live object with `photon::tuning::inject(opt.tunables, values)`,
where `values` is the packed Java snapshot. Desktop callers can use
`photon::tuning::inject(opt.tunables, stream)` for named overrides. Only annotated
fields are updated, and an invalid update leaves the object intact. During a
burst, processing classes read `options.tunables` directly.

A settings class may also live entirely in a `.cpp`. Pass that source as the
group input to the bindings generator, and include the generated bindings at
global scope after the class definition. Guard the bindings include and the
code using it with `#ifndef PHOTON_DISCOVER_TUNABLES` so discovery works on a
clean build. Private fields can grant access with `friend struct
photon::tuning::Schema<MyClass>;`. The group must support constant default
construction so Clang can evaluate its initial values. A processor that needs
runtime constructor arguments can hold the settings group as a member.
See `../framework/tuning/tests/Settings.cpp` for a compiled example.

Desktop replay accepts the same field names and string choices, one per line.
For example, a file named `settings.txt` can contain

```properties
cfaResidualRobustness=false
halideMergeSampling=cubic
noiseMpy=1.25
```

Run `esd4d_burst burst.txt merged.f16 --tunables settings.txt`. Omitted fields
keep the manifest settings and schema defaults. `--fixed-noise` takes precedence
over the file.
The memory write threshold is 0.80. Lower scores may reuse a stored estimate.
For black frames without stored calibration, the sensor model supplies the
capture estimate, with the trained constant fallback available for missing shot noise.

## Device pipeline cache

Both ESD4D merge and native PostPipeline ship their shader variants as validated
SPIR-V. The build resolves GLSL defines. At runtime Vulkan creates
compute pipelines for the local driver. A disk cache lets the driver reuse
previous work across processes. The driver decides how much work a cache hit saves.

On PC, warm up and replay with the same writable cache directory:

```sh
build/esd4d-pc/esd4d_burst --prepare-pipelines .cache/esd4d
build/esd4d-pc/esd4d_burst burst.txt merged.f16 --pipeline-cache .cache/esd4d
build/esd4d-pc/postpipeline/post_replay sdr 4096 3072 1024 merged.f16 out.rgba8 --pipeline-cache .cache/esd4d
```

C++ callers use `photon::preparePipelines(directory)` at startup and pass the same directory
in `BurstOptions::pipelineCacheDirectory` or to the `photon::gpu::ComputeContext` used by
`renderPostPipeline`. Warm-up compares each embedded module's
binary and pipeline layout, creates missing or changed pipelines without a dispatch,
and atomically saves the Vulkan cache. An unchanged launch skips pipeline creation
during warm-up. A driver, GPU or ABI change selects a fresh cache. An unreadable or
corrupt snapshot is rebuilt. A burst can also run with an empty cache directory.

Startup prepares every device-supported variant from both shader catalogs. Tunables
such as the ESD3D2 version select an already prepared shader. Numeric settings
such as moire strength update dispatch parameters. Both reuse the startup cache.

## Android

The Android app builds the native backend by default and warms its pipelines on a
background executor. HdrxProcessor transfers the selected burst frames through JNI.
PostPipeline receives the merged normalized FP16 Bayer plane and RGBA16F KernelNet
map. Single-frame and merged captures both render through Vulkan post.
Android always merges multi-frame HDRX captures with C++ ESD4D. Halide uses the AOT
matcher where available, FlowNet uses ncnn with the bundled model, and gyro-only
and alignment-off use the Vulkan merge directly. Android DNG replay and merge benchmarks use the same JNI capture path.
Debug replay can export the motion fields and packed Bayer regions before and after each Vulkan combine.

Unlimited RAW streams camera RAW10, RAW12, RAW14 or RAW_SENSOR planes into a C++ per-pixel average.
It uses the logical image dimensions and row stride, and normalizes the completed
stack to 16-bit Bayer for DNG saving or Vulkan post-processing.

The Android app links the `photon_esd4d` static target for post-processing.
You can also cross-compile the standalone runner and checks with the NDK. For example

```sh
cmake -S src/main/cpp/esd4d -B build/esd4d-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release
cmake --build build/esd4d-arm64
```

Arm64 uses the app's packaged Halide AOT kernels. Other Android ABIs use supplied motion or identity alignment. Both platforms expose the same C++ burst entry point.

## Aligned-frame replay

`RobustMerge::addAligned` and `esd4d_replay` accept already warped frames for
stage-by-stage comparisons. Reference, aligned inputs and output use RGBA
binary16 quads with dimensions `(rawHalfWidth + shiftX) × (rawHalfHeight +
shiftY)`. The KernelNet map stores sigma X, sigma Y, correlation, and one.
Each combine dispatch pushes one `MergeParameters` block containing geometry,
noise, exposure, frame index and scheduled weight.

```sh
build/esd4d-pc/esd4d_replay 2000 1500 0 0 1000 750 reference.f16 kernels.f16 merged.f16 \
  aligned1.f16 0.001 0.00001 1.0 aligned2.f16 0.001 0.00001 0.5
```
