# PhotonCamera CRAW integration

Android and host tests fetch [CinematicRAWStudio-Encoder](https://github.com/matthew777777/CinematicRAWStudio-Encoder)
at commit `cfed0e5b62f1ef88950ad8aa5de366503b25fbed` and
[CinematicRAWStudio-Decoder](https://github.com/matthew777777/CinematicRAWStudio-Decoder)
at commit `da9631c064b172ef1952e746fd721ed48ad3ebf8` through
[CMake FetchContent](../app/src/main/cpp/cmake/Craw.cmake). The first configure downloads
and checks the SHA-256 of each source archive. Both libraries build without patches.
The upstream tools and tests are not built. The Apache-2.0 [license](../app/src/main/assets/licenses/craw/LICENSE),
[encoder notice](../app/src/main/assets/licenses/craw/NOTICE), and
[decoder notice](../app/src/main/assets/licenses/craw/NOTICE-decoder) are included as Android assets.

The [Android output adapter](../app/src/main/cpp/android/CrawOutput.cpp) duplicates the
provider's writable descriptor and opens a buffered stream with `fdopen`. Reopening a
SAF document by path can fail even with a valid grant. Until upstream accepts streams,
`--wrap=fopen` supplies this stream only for the writer's synchronous open with the
adapter's private token. This link option is local to the CRAW JNI library and its host
integration test. The caller opens a fresh destination and retains its own descriptor.

Still bursts use lossless Live with up to eight tile workers per frame. The writer
reuses a single unpack plane. If every input was losslessly bit-packed, the widest
verified packing depth is used for all frames; any unpacked input keeps the whole
burst at 16 bits. Gallery replays both Live and older codec 1 stills.

Burst archives are written directly into `DCIM/PhotonCamera/Raw` and renamed from
`.pending` only after close. On primary Android storage the app remembers the last
eight burst name/extension combinations and adds `_1`, `_2`, etc. without listing
Raw. Android resolves older collisions at rename with ` (1)`, ` (2)`, etc. Local
files use exact existence checks; other SAF providers retain a defensive name query.
`BurstArchiveStore` logs creation, writing (including open and close) and publication
times. `ImageSaver` reports unpack and frame encode/write times
within the write stage; the latter includes the first frame's preview.

Still bursts and RAW videos embed one upright Dense `THMB` before the first `FRAM`.
The [preview renderer](../app/src/main/cpp/android/CrawPreview.hpp) samples up to four
Bayer cells per point on a 320 × 240 linear grid, after any video crop and binning.
Lens shading uses the still's calibrated gain map or the video frame's Camera2 map
remapped to the recording crop. Gains are interpolated in sensor coordinates for red,
both greens and blue before rotation. A missing, invalid or unity map leaves the grid
unchanged. This corrects only the thumbnail, never the archived RAW samples.
A separate [microPipeline](../app/src/main/cpp/microPipeline/README.md) instance meters
and develops that grid with the first frame's settings, including Classic LLF when
configured. It meters with the white balance gains but does not multiply them into an
already balanced still transform. Video uses the Camera2 matrix and gains when available.
The embedded preview never loads or applies a creative LUT or a viewfinder correction.
The thumbnail restores the frame aspect and rotation, with at most 320
pixels on the long edge. This is a single-frame preview, not a merged capture.
No preview processing runs on subsequent frames. Gallery caches the embedded image for
browsing, zoom and histograms. Missing or damaged previews don't prevent RAW replay.

PhotonCamera's [Gallery reader](../app/src/main/cpp/android/StillReader.cpp) streams bounded
chunks, checks the layout of still bursts and short PhotonCamera recordings, and passes
compressed frame payloads to the official `CRAW::Decoder` library. Before decoding the
first frame, Gallery checks that the decoded burst and compressed chunk buffer fit in
Android's currently available RAM above its low-memory threshold. This is a load-time
estimate, not a reservation for the subsequent merge. Both inputs are capped at
128 frames. Video replay skips frames without a matching Camera2 result and uses
the lowest ISO × exposure time as the reference for a single still, not a video export.

Gallery also recognizes `encoder: "RawLens-Burst"` with `extraData.recordingType: "BURST"`.
These files store calibration at the root of `META`, not under `sensor`. The
[RawLens reader](../app/src/main/java/com/particlesdevs/photoncamera/processing/postpipeline/RawLensBurst.java)
accepts both `sensorArrangement` and `sensorArrangment`, uses EXIF orientation,
and reads the selected frame's white balance, flat noise pairs and four shading
planes. Without PhotonCamera merge indices or layer multipliers, replay selects
the lowest matched ISO × `exposureTime` (nanoseconds) and normalizes the other
exposures against it. The file remains a still burst, with the same memory,
geometry and checksum checks. Gallery details read only the first frame's metadata.

Gallery reconstructs the still or video reference transform with the capture
pipeline's dual-illuminant interpolation using the archived sensor matrices and
white balance. A valid `sensor_to_intermediate` / `intermediate_to_srgb` pair in
an older file retains priority, including custom transforms. New files omit the
pair. Current device color overrides are not applied to archived sensor metadata.

[Adaptive noise (§2.1)](https://github.com/matthew777777/CinematicRAWStudio-Spec/blob/HEAD/SPEC.md#21-noise-model)
uses `META.sensor.noise_model` when the physical sensor and original RAW dimensions
have a learned profile. The `iso_table` stores the live estimate at each distinct
retained ISO, with normalized `gain` (S) and `read_var` (O) shared by all cells.
Each profile retains up to 64 distinct ISO/exposure pairs at confidence ≥0.8.
On overflow, the oldest measurement in the fullest one-stop range is evicted
(oldest first on ties). Ranges start at the sensor's minimum ISO and only affect
retention. Lookup uses the seven nearest measurements within ±0.75 stop, newest
first on ties, scaling S by the ISO ratio and O by its square before taking
separate log medians. If none qualify, only the nearest within one stop is used;
otherwise the live store returns no estimate. This does not infer gain switches.
On a lookup miss (including empty history), live capture uses the image estimator
even if the guide has too little brightness variation for confidence scoring.
Such unscored predictions apply only to that shot and never enter the noise map.

Still bursts snapshot their capture-time binning profile before merge. Video uses
the unbinned profile and divides both coefficients by four when averaging four
same-phase samples. Readers evaluate the table at each frame's ISO. Without a
matching profile the table is omitted; Camera2 noise profiles remain available.

With adaptive noise enabled, Gallery uses the embedded table at the merge
reference ISO (linear interpolation, clamped endpoints). It never consults or
updates the replay device's noise map. If the table is missing or invalid,
Gallery uses the image estimator. When no grid spans enough brightness levels,
it still uses the network prediction from nonempty grids for this render only,
without assigning a confidence score. An empty guide falls back to the recorded
Photon RGB or Camera2 profile, then the model default. Camera2 pairs are scaled
for software binning; embedded tables and flat RGB profiles are already in
stored-frame units.

[Hot-pixel lists (§2.2)](https://github.com/matthew777777/CinematicRAWStudio-Spec/blob/9f2a5d0a9c9ab9e07f1a953975d71e6107ab3500/SPEC.md#22-hot-pixels)
are sorted `[x,y]` coordinates in the stored Bayer plane. Still capture snapshots
the matching profile **before** merge: trusted sites applicable at the shortest
shutter go in `META.sensor.hot_pixels`; longer exposures can add `FRAM.hot_pixels`.
Video projects unbinned sites through the recording crop and same-phase binning
and writes per-frame lists because future exposures are unknown. Matched Camera2
maps are included when their pixel grid can be mapped unambiguously. RAW samples
are unchanged. With hot-pixel correction enabled, Gallery repairs the union for
each frame on its decoded copy using same-phase neighbors before alignment.
It neither loads a local defect profile nor trains hot-pixel or noise profiles.

RAW video defaults to lossless CRAW Live (3) for recording speed. CRAW Dense (5)
is also lossless and trades more CPU time for smaller files. The retired Fast
(Balanced, 1) and MediaCinemaRAW selections migrate to Live. Existing Live, ZIP
and DNG folder choices are preserved. Gallery still reads legacy codec 1 recordings.

RAW10 is unpacked without losing low bits. RAW16 keeps all 16 storage bits,
independent of potentially stale camera white-level calibration. Optional crop
and same-colour binning follow the app's RAW video settings. The container stores
actual output geometry, original sensor calibration, source crop and binning.
Audio is interleaved PCM16; gyro and accelerometer retain separate sample times.
Camera2 shading maps are deduplicated into LSHD chunks referenced by frames.
Device capture testing is needed to establish sustained frame rates.

Validation (host thumbnail tests require Halide 21 and CMake 3.22+):

- `cmake -S app/src/test/cpp/craw -B /tmp/craw-tests -DCMAKE_BUILD_TYPE=Release`
- `cmake --build /tmp/craw-tests -j4`
- `ctest --test-dir /tmp/craw-tests --output-on-failure`
- `python3 app/src/test/cpp/craw/verify.py /path/to/CinematicRAWStudio-Spec/reference /tmp/craw-tests/cases`

The reference check requires NumPy. It decodes 48 cases independently and checks
chunk CRCs, shading, interleaved PCM, sensor timestamps, ordering and trailer.
`DeviceSmoke.java` also exercises the production JNI bridge under Android
`app_process`, without opening the camera/microphone or installing the app.
Compile it against the app's debug classes and dex it with the SDK. Include the
debug APK on the class path and the matching libcraw.so, libphoton_histogram.so
and libc++_shared.so on the device library path.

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
