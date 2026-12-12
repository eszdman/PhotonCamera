# PhotonCamera CRAW integration

Android and host tests fetch [CinematicRAWStudio-Encoder](https://github.com/matthew777777/CinematicRAWStudio-Encoder)
at commit `07ed3df29e33f22979178986691540dc3cf1bbbc` and
[CinematicRAWStudio-Decoder](https://github.com/matthew777777/CinematicRAWStudio-Decoder)
at commit `a902ec922c1ab2f36195c80438d03611e9718569` through
[CMake FetchContent](../app/src/main/cpp/cmake/Craw.cmake). The first configure needs Git
and network access; subsequent configurations can reuse the fetched source in the build directory.
The upstream tools and tests are not built. The Apache-2.0 [license](../app/src/main/assets/licenses/craw/LICENSE),
[encoder notice](../app/src/main/assets/licenses/craw/NOTICE), and
[decoder notice](../app/src/main/assets/licenses/craw/NOTICE-decoder) are included as Android assets.

A small [build-time patch](../app/src/main/cpp/cmake/craw-writer-fd.patch) makes the writer
accept a POSIX file descriptor (duplicates it for SAF without reopening `/proc` or
truncating again) and closes the stream if header/META construction fails. The codec is unmodified.
The app labels codec 1 Fast and codec 3 Live (the pinned upstream calls codec 1 Balanced).
PhotonCamera's [still-burst adapter](../app/src/main/cpp/android/StillReader.cpp) streams bounded
chunks, checks that the archive matches the app's still-burst layout, and passes
compressed frame payloads to the official `CRAW::Decoder` library. Before decoding the
first frame, Gallery checks that the decoded burst and compressed chunk buffer fit in
Android's currently available RAM above its low-memory threshold. This is a load-time
estimate, not a reservation for the subsequent merge.

RAW video defaults to CRAW Fast. The old MediaCinemaRAW recording selection migrates
to CRAW Fast; existing recordings are not touched. CRAW Live, ZIP, and DNG folders
remain available.

RAW10 is unpacked without losing low bits. RAW16 keeps all 16 storage bits,
independent of potentially stale camera white-level calibration. Optional crop
and same-colour binning follow the app's RAW video settings. The container stores
actual output geometry, original sensor calibration, source crop and binning.
Audio is interleaved PCM16; gyro and accelerometer retain separate sample times.
Camera2 shading maps are deduplicated into LSHD chunks referenced by frames.
Device capture testing is needed to establish sustained frame rates.

Validation:

- `cmake -S app/src/test/cpp/craw -B /tmp/craw-tests -DCMAKE_BUILD_TYPE=Release`
- `cmake --build /tmp/craw-tests -j4`
- `ctest --test-dir /tmp/craw-tests --output-on-failure`
- `python3 app/src/test/cpp/craw/verify.py /path/to/CinematicRAWStudio-Spec/reference /tmp/craw-tests/cases`

The reference check requires NumPy. It decodes 32 cases independently and checks
chunk CRCs, shading, interleaved PCM, sensor timestamps, ordering and trailer.
`DeviceSmoke.java` also exercises the production JNI bridge under Android
`app_process`, without opening the camera/microphone or installing the app.
Compile it with CrawWriter, RawContainerWriter, CrawMetadata and a test-only
SimpleStorageHelper stub returning -1; dex it with the SDK, then run with the
built libcraw.so and matching libc++_shared.so on the device library path.

Camera2 values absent on a device are omitted. Gyro and accelerometer are the
IMU types supported by the upstream format. REALTIME cameras share the sensor
clock; UNKNOWN camera clocks use an explicitly marked first-frame estimate.
LSHD frame references point to maps remapped to the stored crop; source_lshd_ref
retains each original active-array map. Calibration and all available Camera2
characteristic/result keys are retained alongside the CRAW schema fields.

Still bursts include the nested [CRAW metadata](https://github.com/matthew777777/CinematicRAWStudio-Spec/blob/main/SPEC.md)
plus flat compatibility fields (`sensorArrangement`, legacy `sensorArrangment`,
levels, matrices and illuminants). `sensor.noise_profile` holds available Camera2
pairs; `sensor.photon_noise_profile` holds the fitted RGB model for replay.
Frames are chronological, with `photon_merge_index` restoring the merge order
and `photon_anchor` identifying the selected reference exposure. Older files
without these fields are already in merge order. Matching Camera2 results supply
per-frame calibration, OIS, rolling shutter and optional `LSHD` references.
When CRAW still capture is enabled, a rolling 16,384-sample buffer retains gyro
and accelerometer data including pre-shutter ZSL history. `IMU_` samples use
Android axes and the same nanosecond origin as frames. UNKNOWN clock offsets
are estimated from capture callbacks. Long bursts can lose the oldest samples.

Still-burst CRAW files keep camera, lens, capture date and frame exposure in
container/frame JSON rather than a JPEG EXIF segment. New still bursts include
`image_description` (multiline plain text) and `xmp` (UTF-8 XMP XML) in their
container metadata. ZIP bursts put the equivalent description and XMP in their
DNG members. These are unmerged inputs, so their XMP identifies the source and
frame count, not processing timings. Replaying an archive writes real merge
timings into the merged DNG and real merge/post timings into the rendered
JPEG or HEIC. CRAW replay XMP also separates frame reads, chunk checksums, and
pixel decode, with the average and slowest frame decode reported separately.
The `craw_still_bench` target prints those timings per frame for an existing
still archive. Pass `--hash` to compare decoded pixels; hashing is outside the
per-frame decode timer.
