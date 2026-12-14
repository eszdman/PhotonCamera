# Android CRAW merge exchange — v1 proposal

**Status:** Draft for discussion between PhotonCamera and RawLens. Neither app is assumed to implement this contract yet.

PhotonCamera captures a burst, RawLens merges it using its own selected settings, and PhotonCamera develops the merged RAW. The same contract works in reverse. Each app keeps its algorithms and presets private. The only required output is a usable merged RAW in **plane 0**.

## Discover algorithms, then merge

```text
Caller                                      Merge app
  ── LIST_CRAW_MERGE_ALGORITHMS_V1 ───────► List selectable algorithms (no photos)
  ◄── RESULT_OK + algorithm catalog ─────── Return IDs, labels and default
Choose algorithm or provider default
Capture or open a CRAW burst
  ── MERGE_CRAW_V1 + URI + optional ID ───► Validate choice, snapshot local settings
                                            Align and merge on device
                                            Finalize a new CRAW file
  ◄── RESULT_OK + read-only result URI ──── Return merged RAW and optional maps
Import plane 0, then develop locally
```

Use Android's Activity Result API for a user-initiated merge. The merge app can show progress and cancellation. It returns with `setResult()` and `finish()`, not a second launch of the caller. Either app can implement either role. A merge handler must process locally rather than forward the request back to its caller.

**Pass file references, not pixels.** A single 12 MP frame unpacked to 16 bits is about 24 MB, far beyond Android's Binder transaction budget. One seekable `content://` URI per direction keeps the burst together and lets the receiver read the CRAW index without loading the entire file into memory.

## Android contract

The following identifiers are proposed, not registered Android standards. The action versions the exchange independently of the CRAW container version.

### 1. Request the provider's algorithm catalog

After the user chooses a merge provider, launch the **same activity** for a result with the action `com.particlesdevs.photoncamera.action.LIST_CRAW_MERGE_ALGORITHMS_V1`. Send no URI, MIME type, frame metadata or permission grants. Each provider declares its own selectable algorithms at runtime. Discovery must not start a merge or change settings.

```kotlin
val query = Intent("com.particlesdevs.photoncamera.action.LIST_CRAW_MERGE_ALGORITHMS_V1").apply {
    component = selectedMergeActivity
}
catalogLauncher.launch(query)
```

Return `RESULT_OK` with a UTF-8 JSON string in `com.particlesdevs.photoncamera.extra.ALGORITHMS_JSON` (at most 32 KiB). Example only, not a claim about RawLens features:

```json
{
  "default_id": "balanced",
  "algorithms": [
    {"id": "balanced", "label": "Balanced", "description": "General-purpose burst merging"},
    {"id": "motion", "label": "Motion priority", "description": "Reduce ghosting around moving subjects"}
  ]
}
```

- `id` is a stable, case-sensitive identifier unique within the provider activity. Use 1–64 ASCII letters, digits, dots, underscores or hyphens. Never reuse a retired ID for a different algorithm.
- `label` is required, localized display text. `description` is optional. Show the provider name alongside its choices. Save the component and ID together, never a label or list position.
- `default_id` identifies the algorithm used if the caller omits the ID **at query time**. It must appear in `algorithms`. If none are available, return an empty array and `null` for `default_id`, and disable merging for that provider.
- Show **Provider default** separately from explicit choices. It follows future setting changes; choosing `balanced` explicitly pins that algorithm. Neither choice overrides the provider's tuning parameters or changes its saved preferences.
- Refresh when the user reopens the picker. On cancellation or malformed results (including duplicate IDs), keep the previous selection unchanged. An explicit Intent can reach an activity even without a matching filter, so handlers must reject unknown actions before opening any input.

### 2. Merge with the selected algorithm

| Field | Request | Success result |
| --- | --- | --- |
| Action | `com.particlesdevs.photoncamera.action.MERGE_CRAW_V1` | Not required |
| MIME type | `application/x-craw` | `application/x-craw` |
| `Intent.data` | One finalized CRAW still burst | One new finalized CRAW result |
| Flags | `FLAG_GRANT_READ_URI_PERMISSION` | `FLAG_GRANT_READ_URI_PERMISSION` |
| `com.particlesdevs.photoncamera.extra.ALGORITHM_ID` (String) | Optional algorithm ID; omit for provider default | Required ID actually used |

Validate the requested ID before processing. If it is unknown, removed or unavailable, return `ALGORITHM_UNAVAILABLE` and let the caller refresh the catalog. Never substitute the default for an explicit choice. If the selected algorithm cannot process this particular burst, return `UNSUPPORTED_FORMAT` instead.

Caller example (Kotlin, using a registered `StartActivityForResult` launcher):

```kotlin
val request = Intent("com.particlesdevs.photoncamera.action.MERGE_CRAW_V1").apply {
    component = selectedMergeActivity // ComponentName chosen by the user
    selectedAlgorithmId?.let { putExtra("com.particlesdevs.photoncamera.extra.ALGORITHM_ID", it) }
    setDataAndType(burstUri, "application/x-craw")
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
mergeLauncher.launch(request)
```

Merge app manifest:

```xml
<activity android:name=".MergeActivity" android:exported="true">
    <intent-filter>
        <action android:name="com.particlesdevs.photoncamera.action.LIST_CRAW_MERGE_ALGORITHMS_V1" />
        <category android:name="android.intent.category.DEFAULT" />
    </intent-filter>
    <intent-filter>
        <action android:name="com.particlesdevs.photoncamera.action.MERGE_CRAW_V1" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:scheme="content" android:mimeType="application/x-craw" />
    </intent-filter>
</activity>
```

If the caller lists handlers using `PackageManager`, declare the matching intent in `<queries>` for Android package visibility. Exclude the caller's own handler. If the selected activity is unavailable, offer local processing instead of sending the burst to another app automatically.

Merge app success example, after closing the output writer:

```kotlin
val result = Intent().apply {
    putExtra("com.particlesdevs.photoncamera.extra.ALGORITHM_ID", usedAlgorithmId)
    setDataAndType(mergedUri, "application/x-craw")
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
setResult(RESULT_OK, result)
finish()
```

## CRAW payload

Use the [PhotonCamera still-burst layout](craw.md), not a video recording: CRAW v2, codec 1, `META`, ordered `FRAM` chunks, `INDX` and trailer. A **plane** is a logical output, not an Android `Image.Plane`. Plane and `FRAM` indices both start at zero. RAW and each map occupy one frame each. The optional RGB plane groups three consecutive single-channel frames so it does not require a new CRAW codec.

**Input:** 2–128 captures from one sensor in capture order, with matching dimensions, crop and Bayer pattern. Include exposure time, ISO and timestamp per frame, plus black levels, white level and available camera calibration. Exposure may vary. The merge app chooses the reference frame and which captures to use. Do not submit a previous merge result as a burst.

**Output:** 1–128 frames total. **Merged RAW must be first. If the merge produces RGB, merged RGB must be second (plane 1). All maps and other parameter planes follow the image planes.** If RGB is absent, auxiliary planes start at plane 1 with no empty slot. Frame 0 must be independently usable. Preserve the reference frame's pixel grid, Bayer phase and orientation. Frame 0 contains linear mosaic samples, never RGB, a preview or a tone-mapped image. Describe the actual output black levels and white level, even if the merge rescales samples. Preserve applicable color calibration and reference exposure metadata. Do not apply white balance or lens shading twice; v1 returns samples before those corrections.

| Logical plane | Role | Interpretation |
| --- | --- | --- |
| 0 | `merged_raw` | Required merged Bayer image in frame 0. |
| 1 if present | `merged_rgb` | Linear camera RGB aligned to frame 0. Frames 1, 2 and 3 store R, G and B respectively. |
| After images | `weight` | Optional normalized contribution of one input frame. `source_frame` identifies its zero-based input index. Divide the unsigned sample by 65535 to obtain a weight in [0, 1]. |
| After images | `bracket` | Optional dominant exposure group per pixel. Each sample indexes `brackets`; 65535 means unknown. Each group lists zero-based input frame indices. |

RGB channels and maps use the same dimensions, coordinate system and codec/CFA header as frame 0, but carry unsigned 16-bit scalar data. The CFA header is for storage only. RGB channels are black-subtracted and normalized (0 = black, 65535 = white), before white balance, lens shading correction and tone mapping. Never demosaic RGB or maps. Never apply black subtraction or color correction to maps. Omit unavailable maps. A subset of weight maps need not sum to one. If the algorithm produces a different quantity, such as confidence, do not label it `weight`.

Add a `merge_exchange` object to the output container's existing `META` JSON. This is a proposed extension, not a built-in CRAW field. Example for a four-shot burst with two exposure groups:

```json
{
  "merge_exchange": {
    "version": 1,
    "reference_frame": 1,
    "brackets": [[0, 2], [1, 3]],
    "planes": [
      {"index": 0, "role": "merged_raw", "frames": [0]},
      {"index": 1, "role": "merged_rgb", "frames": [1, 2, 3]},
      {"index": 2, "role": "bracket", "frames": [4]},
      {"index": 3, "role": "weight", "frames": [5], "source_frame": 1}
    ]
  }
}
```

Here, bracket sample `0` means inputs 0 and 2 form the dominant group, not that input 0 alone won. Only the weight of input 1 is provided. For a merged-only result, keep just the first descriptor and omit `brackets`.

`index` identifies the logical plane; `frames` lists its physical output frame indices. Both sequences must be contiguous and ordered, with each output frame listed exactly once. Without RGB, the example's bracket and weight maps become planes 1 and 2 in frames 1 and 2. Reject duplicate, incomplete or misplaced RGB planes. Never infer map roles from position. Reject a missing or invalid primary plane, unsupported exchange version or broken container. Ignore unknown auxiliary roles and discard maps with invalid source references. **Do not feed the result into burst merging again.** PhotonCamera's [still reader](../app/src/main/cpp/android/StillReader.cpp) currently accepts a path and decodes every frame. A result importer should recognize this metadata before normal burst replay and skip unneeded map payloads after integrity checks.

## Ownership and failure handling

- Each sender owns its file. Share only that file through a grant-capable provider such as `FileProvider`. Never require shared filesystem paths, broad storage access or write access to the original.
- Keep the input available until the activity returns. The merge app must not delete its result on `finish()`. Keep it available for import; use delayed cache cleanup for abandoned results. The caller should copy the result promptly to private storage while the temporary grant is valid, before scheduling deferred work.
- Treat both URIs as untrusted. Check scheme, access, file size, index, checksums, dimensions and memory budget before processing. Bound copies and decode off the UI thread. Do not retain, upload or forward captures without user consent.
- Return `RESULT_CANCELED` for cancellation. For processing failures return `RESULT_FIRST_USER` with string extra `com.particlesdevs.photoncamera.extra.MERGE_ERROR` set to `INVALID_INPUT`, `ALGORITHM_UNAVAILABLE`, `UNSUPPORTED_FORMAT`, `NO_MEMORY`, `NO_SPACE` or `MERGE_FAILED`. Never return partial output.
- On cancellation, launch failure, missing URI or invalid output, preserve the original burst. Let the user retry or choose a local merge. Do not silently substitute a different algorithm.

## First interoperability test

Start with **one burst in, one merged frame out**. Exchange a known bracketed burst and a merged-only result. Compare decoded samples against the merge app's own pre-development output, then develop frame 0 in the caller and check exposure, black level, Bayer phase and color. Repeat with optional maps and confirm that ignoring them produces the same frame 0. Test cancellation and a truncated result without losing the source. Swap roles if both apps expose a handler.

Before freezing v1, agree on the action namespace, exchange sample files to verify calibration metadata, and confirm whether both apps can return uncorrected linear Bayer data. If either pipeline needs extra HDR headroom or already applies shading correction, specify that representation explicitly before shipping.
