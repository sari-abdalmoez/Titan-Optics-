# Titan Optics v26.3.6 — HDR, Astro and Camera Recovery Repair Report

## Base and scope

- Base archive: `Titan-Optics-v26.3.5-iphone-inspired-ui.zip`
- Updated app version: `26.3.6` (`versionCode=35`)
- This is a modification of the supplied project, not a new application.
- The camera preview implementation and its layout were treated as protected code.

## Repairs applied

### HDR RAW burst

1. Changed the RAW burst from a group of nearly identical short exposures to a five-frame EV bracket (`-2, -1, 0, +1, +2`) around the current AE-metered exposure. Shutter time is changed first and ISO is adjusted only as needed to stay inside the camera's reported range.
2. Captured exposure and ISO are read back from each `TotalCaptureResult`; each RAW frame receives a radiance-normalization scale based on the measured `exposureTime × ISO`, rather than assuming the requested values were applied exactly.
3. The native Bayer-domain merger accepts the per-frame scales and uses them in alignment, noise weighting and fusion. Saturated samples in the reference frame can be filled by darker bracket frames.
4. Corrected the row/column indexing of the Camera2 forward colour matrix in `HdrRawFrameWriter`. The previous transposition could mix colour channels incorrectly during RAW rendering.
5. Kept the full-resolution RAW merge path subject to the existing memory guard; unsupported or unsafe devices still use the JPEG HDR fallback.
6. A second shutter press while HDR is capturing or processing now reports that HDR is busy instead of cancelling the active burst. The regular JPEG burst timeout was increased to 45 seconds so slower camera pipelines are not aborted prematurely.
7. Removed the generic AI photo-enhancement pass after JPEG HDR. HDR already performs its own merge and tone rendering; the extra NAFNet/segmentation pass could add significant latency and soften or flatten the merged result.
8. Added per-stage JPEG HDR timing logs under `TitanHdrPerf` (decode, alignment, merge, tone mapping, full-resolution save). This makes future device measurements identify the actual slow stage.
9. Raised the RAW HDR shadow-lift setting modestly while keeping sharpening restrained. JPEG quality remains 95; output byte size is scene-dependent and is not forced to a 6–10 MB target.
10. Added a synthetic multi-exposure RAW bracket test to the native HDR tests.

### Astro capture strategy

1. The Astro capture target is up to 15 RAW subframes, instead of the previous 12.
2. Each exposure is now planned dynamically, capped at 16 seconds and also limited by the sensor's reported exposure range, maximum frame duration, and a conservative 300-rule estimate based on the camera's 35 mm-equivalent focal length. Missing focal/sensor metadata uses a conservative fallback ceiling.
3. Astro ISO is derived from the current live AE metering product (`preview exposure × ISO`) divided by the chosen long subframe exposure. This replaces a fixed ISO 1200 and avoids applying the same arbitrary sensitivity to every scene/device.
4. Exposure and ISO are set manually for each subframe; frame duration is never shorter than the exposure plus a safety margin.
5. Manual infinity focus is used only if the camera advertises `AF_OFF`; a one-shot autofocus fallback is used where manual AF control is not advertised. This avoids sending an unsupported AF mode and reduces continuous focus hunting.
6. AWB is locked during the RAW sequence where the camera supports AWB lock, so subframes share a consistent colour basis.
7. Per-frame requested and actual exposure/ISO, lens focus distance and lens state are logged under `TitanAstro`. A deviation greater than 15% from the planned exposure is warned in logcat.
8. If fewer than three usable frames are captured, the unusable private capture folder is deleted instead of being left behind to consume storage.
9. The existing SARI-derived native star-registration and stacker remains in place; after successful stacking, only one final image is published. No attempt was made to replace its registration engine in this repair.

### Camera session recovery

1. Retained the existing serialized camera lifecycle recovery in the supplied v26.3.5 source: it waits for `CameraDevice.onClosed()`, queues the next open while a device is closing, prevents duplicate in-flight opens, and retries transient open failures with bounded backoff.
2. Retained the optional YUV focus-stream fallback and smaller camera-advertised JPEG stream fallback on rejected Photo sessions.
3. Added explicit retirement and clearing of a session when `setRepeatingRequest()` fails after `onConfigured()`. This avoids leaving a configured-but-unusable session reference that can block a later retry.
4. Added detailed error logs for unsupported repeating request keys/targets and the Camera2 error reason.
5. `onCameraReady()` remains tied to a successfully configured repeating preview request; the activity only marks itself ready if it is resumed and the preview surface still exists.

## Preview preservation proof

Compared the modified project to the uploaded v26.3.5 archive:

- `app/src/main/res/layout/activity_main.xml` is byte-for-byte identical (SHA-256: `26d6442054b11cd005c7ccdffcbb251ba10021beb31e1ebb329aef7c3df9cf61`).
- `MainActivity.startCamera()` is byte-for-byte identical.
- `MainActivity.applyPreviewLayout()` is byte-for-byte identical.
- `MainActivity.configureTransform()` is byte-for-byte identical.

No preview layout, TextureView, aspect-ratio transform, preview scaling, or preview rotation code was changed.

## Files changed

1. `app/build.gradle.kts`
2. `app/src/main/java/com/titan/optics/CameraEngine.kt`
3. `app/src/main/java/com/titan/optics/MainActivity.kt`
4. `app/src/main/java/com/titan/optics/hdr/HdrRawFrameWriter.kt`
5. `app/src/main/java/com/titan/optics/hdr/HdrPipeline.kt`
6. `app/src/main/java/com/titan/optics/hdr/HdrRawPipeline.kt`
7. `app/src/main/java/com/titan/optics/hdr/HdrRawNative.kt`
8. `app/src/main/cpp/titan_astro/tests/test_hdr.cpp`
9. `app/src/main/cpp/titan_astro/hdr/hdr_jni.cpp`
10. `app/src/main/cpp/titan_astro/hdr/hdr_merge.h`
11. `app/src/main/cpp/titan_astro/hdr/hdr_merge.cpp`

## Verification performed

- Full native CMake Release build: passed.
- Native CTest: 2/2 passed (`titan_astro_tests`, `titan_hdr_tests`).
- Native HDR tests include motion alignment, noise reduction, moving-object rejection, rendering, and multi-exposure RAW bracket fusion.
- Direct HDR native test: passed. Synthetic test reported noise MSE from `1.026e-03` to `2.227e-04` (6.63 dB improvement); moving-object rejection test passed; multi-exposure bracket test passed.
- XML parsing: all project XML resources parsed successfully.
- Kotlin parser check: no syntax/parser diagnostics were reported for the modified Kotlin files. The standalone check cannot type-check Android APIs because Android SDK classes are unavailable.
- JNI C++ bridge signature was reviewed against `HdrRawNative.nativeMerge`; Android NDK link was not performed.
- Preview-preservation comparisons listed above passed.

## Not verified / remaining limits

1. No Android APK build was possible in this environment: the supplied project has no Gradle wrapper, `gradle` is not installed, and no Android SDK/`android.jar` is available. Therefore no claim of a successful Android app compilation is made.
2. No physical Galaxy A06 was available. Camera2 session recovery, actual RAW support, manual exposure limits, autofocus fallback, GPU/CPU performance, and image quality must still be verified on that device.
3. The 16-second Astro value is a ceiling, not a guarantee. The actual frame exposure is limited by the camera metadata and the star-trailing estimate; the device's reported values are logged for validation.
4. This Astro repair changes capture strategy and focus/white-balance stability; it does not add physical dark/flat/bias calibration frames. The existing native stacker performs its current hot-pixel/noise rejection.
5. The final HDR JPEG may be smaller or larger than 6–10 MB depending on sensor resolution and scene detail. Quality is not altered solely to force a file size.
6. Actual end-to-end HDR duration and Astro output quality cannot be proven from host tests; they require captures and logs from the target phone.

## Device validation requested

On the target phone, capture one HDR scene with bright sky and a shadowed wall, one indoor face, and one Astro sky sequence. Then leave Titan, open the stock Camera app, return to Titan, and repeat. Collect logcat tags `TitanHdrPerf`, `TitanHdrRaw`, `TitanAstro`, `TitanCameraLifecycle`, and `TitanCameraSession` if any failure remains.
