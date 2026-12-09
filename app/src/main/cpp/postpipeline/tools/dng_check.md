# Camera-independent DNG loader regression

This CPU-only check uses the real TinyDNG decoder and `android/DngInput.cpp`, without Android, Vulkan, or a Gradle build. It verifies both TIFF endiannesses, all eight orientation mappings, fractional black levels, odd crop CFA phase, white balance, neutral color transformation and invalid-file rejection. Optional DNG arguments also exercise real compressed/stripped/tiled/SubIFD inputs.

From the repository root, set `ANDROID_BUILD` to an already configured Android CMake ABI directory (only its generated settings header is used). For example:

```sh
ANDROID_BUILD=app/.cxx/Debug/6733u4vq/arm64-v8a
TINYDNG="$ANDROID_BUILD/_deps/tinydng_v3-src"
NATIVE=app/src/main/cpp
cmake -S "$TINYDNG" -B /tmp/photon-dng-host -DCMAKE_BUILD_TYPE=Release
cmake --build /tmp/photon-dng-host --target tinydng -j4
python "$NATIVE/postpipeline/tools/dng_fixtures.py" /tmp/photon-dng-fixtures
g++ -std=c++17 -Wall -Wextra -I"$NATIVE" -I"$NATIVE/esd4d" \
  -I"$NATIVE/postpipeline" -I"$ANDROID_BUILD/esd4d/postpipeline/generated" \
  -I"$TINYDNG" "$NATIVE/android/DngInput.cpp" \
  "$NATIVE/postpipeline/tools/dng_check.cpp" /tmp/photon-dng-host/libtinydng.a \
  -pthread -o /tmp/photon-dng-check
/tmp/photon-dng-check /tmp/photon-dng-fixtures "$TINYDNG/pixel3.dng" "$TINYDNG/colorchart.dng"
```

Android JNI/render/encoding validation is separately covered by `DngReprocessorDeviceTest`; CPU checks do not claim to validate GPU output. DNG support intentionally rejects linear RGB, floating-point, non-Bayer CFA, fractional default crops and unsupported mandatory opcodes with an actionable error.
