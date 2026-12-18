# Titan Optics v25 — Stability, Preview and AI Mask Repair

Date: 2026-12-18
Base: `Titan-Optics-v24-source.zip`

## Scope

This update keeps the existing Camera2 + OpenGL + ML Kit architecture. It focuses on reliable still capture, correcting the TextureView sampling transform, reducing repeated GL setup, making low-light face analysis more robust, and discovering (not assuming) Camera2 depth-stream support.

## Root causes addressed

1. **PHOTO shutter remained locked through enhancement.** `photoCaptureInProgress` was previously held until the asynchronous denoise/AI/save pipeline completed. A slow optional model therefore made subsequent shutter presses appear frozen. The gate is now released as soon as the JPEG has been copied from `ImageReader`; a separate bounded job counter limits in-flight processing.
2. **Capture failures could be silent.** The still-capture timeout now reports a visible error, and Camera2 capture failure/sequence-abort callbacks release the capture gate. A late JPEG after a timed-out request is discarded rather than assigned to the next capture. Every still request is tagged with a monotonically increasing token; its JPEG is paired to `CaptureResult.SENSOR_TIMESTAMP` before acceptance. If `ImageReader` and capture-result callbacks arrive in either order, at most two early JPEG buffers are held temporarily. This prevents a late frame from a prior request being misattributed to a newer shutter press.
3. **An original image was not guaranteed before enhancement.** The camera JPEG is now saved to MediaStore first. Enhancement is a replace-after-success step; if it fails or memory is exhausted, the original remains available.
4. **Image processing could build an unbounded backlog.** Photo work now uses a dedicated single-worker executor with a one-item queue and an explicit maximum of two in-flight photo jobs. HDR is refused while a regular photo pipeline is active because the burst buffers several full-resolution JPEG frames. Video finalization remains on its separate executor.
5. **Preview matrix direction was inconsistent with TextureView sampling.** The earlier `buffer -> view` map was passed directly to `TextureView.setTransform`. A pure inverse `view -> buffer` map is now supplied, and tap-to-focus uses the same inverse map. The matrix helper is tested over all quarter-turn rotations and front/rear mirroring combinations.
6. **Repeated EGL/GL setup per tile.** A still-photo pass now creates one offscreen EGL context, shader program, textures and framebuffer and reuses them across all image tiles. Partial EGL initialization cleanup is guarded.
7. **Dim faces were harder to detect.** The still-image analyzer now requests ML Kit face contours for a tighter face mask (falling back to the previous soft oval if contours are missing). Its temporary inference-only brightness proxy considers a lower luminance percentile so a dark subject is not hidden by a brighter background. Original pixels are unchanged by this detection proxy.
8. **Depth-camera availability was assumed rather than inspected.** Camera discovery now records each Camera2 ID's `DEPTH_OUTPUT`/`DEPTH16` sizes and physical-camera IDs to logcat. The feature is a capability probe only; it does not yet attach a DEPTH16 stream or fuse depth with RGB.

## Files changed

- `app/build.gradle.kts` — versionCode/versionName advanced to 25 / 25.0.
- `app/src/main/java/com/titan/optics/CameraEngine.kt` — bounded photo worker, original-first saving, capture timeout/error handling, shutter-gate lifecycle, stale-frame rejection, and camera disconnect cleanup.
- `app/src/main/java/com/titan/optics/MediaStoreSaver.kt` — delete a superseded Titan-owned original only after a processed JPEG has been saved successfully; filenames now include milliseconds to avoid same-second collisions during rapid captures.
- `app/src/main/java/com/titan/optics/GlPhotoProcessor.kt` — reuse offscreen GL resources across tiles and safer EGL initialization/cleanup; keeps JPEG output and falls back to the original on processing failure.
- `app/src/main/java/com/titan/optics/MainActivity.kt` — use the inverse TextureView sampling matrix for preview and tap focus, report shutter-not-ready instead of silently ignoring it, and log Camera2 depth capabilities.
- `app/src/main/java/com/titan/optics/Selection.kt` — pure inverse preview-transform helper.
- `app/src/main/java/com/titan/optics/CameraCapabilities.kt` — inspect DEPTH_OUTPUT/DEPTH16 stream sizes and physical camera IDs.
- `app/src/main/java/com/titan/optics/Models.kt` — store depth stream capability metadata.
- `app/src/main/java/com/titan/optics/ai/TitanAiSceneAnalyzer.kt` — contour-based face masks with fallback and lower-tail inference-only low-light lift.
- `app/src/main/java/com/titan/optics/GlRenderer.kt` — existing face-region spatial shadow treatment retained in the video shader.
- `app/src/main/java/com/titan/optics/SmartLightingAnalyzer.kt` — bounded shadow-lift target retained for still and preview tone analysis.
- `app/src/test/java/com/titan/optics/SelectionTest.kt` — inverse preview transform tests for 8 rotation/mirror combinations.
- `app/src/test/java/com/titan/optics/SmartLightingAnalyzerTest.kt` — bounded shadow-lift expectation.

## Validation performed

- Pure Kotlin geometry harness: 40 points round-tripped through the preview transform and inverse across 4 rotations × 2 mirror states — PASS.
- Pure Kotlin orientation checks for rear/front media rotation — PASS.
- Pure Kotlin lighting harness: bright-scene lift remains zero; dark-scene lift is bounded at 0.18; EV100 moves in the expected direction with ISO — PASS.
- Source archive integrity (`unzip -t`) — PASS.
- Android Gradle build, instrumentation tests, camera preview, still capture, video recording and Galaxy A06 hardware validation — NOT RUN. This environment has no Android SDK, Gradle installation, or Gradle wrapper in the repository.

## Remaining limitations (not claimed as complete)

- The JPEG is saved immediately, but the optional enhancement still builds a full-resolution output Bitmap and returns a JPEG byte array. It is not yet a fully streaming/tile-to-encoder pipeline; very large images may safely skip enhancement under the heap budget.
- `DEPTH16` is only discovered and logged. A depth stream is not added to the active session because supported output combinations and RGB/depth registration must be tested per device; an unsupported extra stream could break the main preview/capture session.
- The Galaxy A06's secondary 2 MP rear camera is not proof that Camera2 exposes a `DEPTH16` stream or a calibrated depth output. Check logcat tag `TitanDepthProbe` on the target phone.
- Still-photo face analysis uses ML Kit detection/contours, not a full 478-landmark Face Landmarker model. The video path still relies on Camera2 HAL face rectangles for its local face effect; no per-frame ML segmentation was added.
- Preview matrix math has pure JVM coverage but still requires physical-device verification because OEM SurfaceTexture transforms and actual sensor/display combinations cannot be emulated by this harness.
- Temporal video denoising, RAW/DNG capture, stereo depth fusion, and advanced multi-frame night fusion remain unimplemented pending supported hardware and performance testing.

## Build limitation

No successful APK is provided. `ANDROID_HOME` is unset, `gradle`/`sdkmanager` are unavailable, and this source archive does not contain `gradlew`. Claiming an APK build or device test would be inaccurate.
