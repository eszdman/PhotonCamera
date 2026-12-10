# PostPipeline texture benchmark

Build an optimized, debuggable **separate package** (does not replace the installed camera):

```sh
./gradlew -I tools/postpipeline-bench/init.gradle \
  :app:installPostTextureBench :app:installPostTextureBenchAndroidTest
```

Copy the chosen DNG into the benchmark application's private `files` directory using `adb shell run-as` and stdin, or provide an already-readable device path. Never benchmark by overwriting a gallery original.

```sh
python3 tools/postpipeline-bench/run.py \
  --input /data/user/0/com.particlesdevs.photoncamera.app.posttexturebench/files/input.dng \
  --output artifacts/post-texture-bench/run-1 --runs 5 --modes off pool on off
python3 tools/postpipeline-bench/compare.py \
  off=artifacts/post-texture-bench/run-1/00-off-logcat.txt \
  pool=artifacts/post-texture-bench/run-1/01-pool-logcat.txt \
  on=artifacts/post-texture-bench/run-1/02-on-logcat.txt \
  off-repeat=artifacts/post-texture-bench/run-1/03-off-logcat.txt
```

Modes use `debug.photon.texture_allocator`: `off` = original allocations, `pool` = reusable images with the original Vulkan allocation path, `on` = reusable images backed by the native Vulkan memory arena. No AHardwareBuffer/gralloc is involved. The allocator honors each image's memory-type compatibility, alignment, and dedicated-allocation requirements. The runner restores the previous properties, saves instrumentation output/logcat, checks success, and copies a JPEG preview. Pass `--trace` to inspect allocation metadata separately from quantitative timing runs.

The input may be DNG, CRAW, or ZIP. Archive inputs are merged through the normal burst path. Their input/merge time is reported separately from PostPipeline time; the regenerated kernel guide needed by standalone DNG reprocessing is not equivalent to the guide already supplied by burst merge.

Noise reduction is explicitly enabled (the XML camera default) because instrumentation bypasses the settings UI that initializes managed switches. Use `--denoise false` for the non-denoising graph; settings are logged and the previous noise-reduction preference is restored afterward. The separate package does not import settings from the installed camera.

Each invocation performs one excluded warm-up, then measured repetitions. JNI wall timing excludes hash/encoding/I/O performed by the test afterward. `wallMs` sums native PostPipeline stages, excluding RAW decode/assets and context creation, and includes renderer teardown. GPU time is the native timestamp sum; it is not the same as end-to-end wall latency. SHA-256 covers the unencoded SDR RGBA output. Compare hashes across all modes and inspect allocation statistics to verify actual native arena use and reuse counts, not merely a requested mode. Battery temperature is recorded after each block; repeat/interleave blocks to assess drift. No performance improvement is assumed in advance.
