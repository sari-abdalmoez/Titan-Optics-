# Titan Optics v26.1 — Camera audit and source repairs

Date: 2026-12-18
Base: supplied Titan Optics v26 source + previously integrated Titan-owned Astro native engine.

## Executive summary

The supplied screenshots and source review indicate several separate problems. Some can be improved in source; others depend on camera hardware or require a real sample recording/device test. This package contains source-level repairs, not a verified APK or a claim that the phone has passed runtime testing.

## Screenshot findings

1. **Camera screen:** the preview looks extremely dark and the screen composition leaves a large dark/black region. The screenshot alone cannot distinguish a genuinely dark camera feed from an incorrectly transformed/positioned preview surface. The preview rotation calculation was incorrect for the Android Camera2 front/back convention; it has been corrected. The TextureView sampling transform now uses the view-to-buffer inverse mapping already covered by pure JVM transform tests. This still needs a live-device check for crop, sensor orientation and low-light exposure.
2. **Saved video in Gallery:** the Gallery shows a missing/blank poster while still offering a Play action. That can be a thumbnail/frame-decode failure and does not, by itself, prove the MP4 bitstream is corrupt. The actual MP4 must be inspected for video/audio tracks, duration, rotation metadata and decodable key frames before changing the encoder path.

## Source-level repairs in this package

### Preview and responsiveness

- Corrected preview-relative rotation to `sensorOrientation - displayRotation * sign`, where `sign` is `+1` for front and `-1` for rear camera.
- Retained the view-to-buffer inverse transform for TextureView sampling and added diagnostic logging at transform setup.
- Added a one-time v26.1 preferences migration that disables optional GPU preview/video processing for existing installs. GPU video processing is now OFF by default, so the standard Camera2 + MediaRecorder path is used unless the user explicitly enables the heavier path.

### Focus feedback

- Touch focus still uses Camera2 AF/AE metering regions; the tap is not just a visual overlay.
- Added explicit HAL feedback: green means Camera2 reported a focused state, red means an unfocused state, yellow means no definitive result was reported before timeout.
- A tap on a camera with no autofocus region/AF support is reported as unavailable rather than being presented as a successful lock.

### HDR

- HDR can only run where the active camera exposes a usable exposure-compensation bracket. Enabling HDR on an unsupported camera now gives a clear explanation; capture falls back to a normal JPEG instead of silently pretending a bracketed HDR was made.
- HDR JPEGs are paired with their `CaptureResult` using matching sensor timestamps, and merged in original burst-request order. This avoids associating a JPEG with exposure metadata from a different frame when callbacks arrive in different orders.
- HDR remains computational exposure-bracketing, not a promise to reproduce the proprietary HDR processing of a vendor camera app.

### Astro and RAW

- The Astro entry remains tappable even when unsupported so the user receives the actual reason (missing native stacker, rear camera required, no RAW_SENSOR stream, or no manual ISO/shutter support).
- RAW originals are written as DNG; linear F32 data is prepared for the native stacker.
- DNG orientation now uses EXIF orientation enum values. The Android API expects those enum values, not degree values such as 90/180/270.
- A partial capture may still be stacked when at least three valid RAW frames were captured; failures are not hidden.
- If the camera does not expose RAW_SENSOR, Astro must not fabricate a RAW stack from JPEG. It reports unavailable instead.

### Settings

- HDR now appears in the photo-capture settings section with a support explanation.
- GPU video processing now appears with video-quality settings and a warning that it is optional/heavier.

## Device/hardware constraints and features not yet implemented

- The device identifier reported by the Android session is **SM-A065F**, corresponding to Samsung Galaxy A06. Samsung lists rear main AF as supported, front 8 MP AF as not supported, rear OIS as not supported, and 4 GB RAM on the listed configuration. Thus front-camera touch autofocus cannot be made real by software; use the rear main camera for hardware AF. The lack of OIS also limits handheld low-light video stability.
- The 2 MP secondary rear camera is not proof that a Camera2 depth stream is available. The Titan source inspects whether DEPTH16 is advertised but does not create a DEPTH16 reader or fuse depth values into focus. No metric distance/depth autofocus has been implemented in this repair.
- The current F/Smart Focus path uses ML Kit stream-mode object tracking for a prominent object's bounding box. It is not a general object-name classifier and does not identify every object category. Hardware AF remains the actual lens-focus actuator.
- RAW_SENSOR support and manual sensor controls are not established by Samsung's public camera-resolution specifications. Astro must be tested against runtime Camera2 characteristics on this exact device. If it reports no RAW_SENSOR, real Astro capture cannot work on that camera through this app's current Camera2 route.
- The Astro stack is run by an in-process executor. Destroying the activity/process can cancel an in-progress stack; this package does not yet convert it to a durable WorkManager/foreground job.
- The Gallery poster issue remains unconfirmed without the affected MP4. Existing recorder output is MP4 with H.264 by default and published through MediaStore after stop/close. Its metadata probe checks dimensions but not whether a video frame can actually be decoded. No speculative container/codec change was made without a sample clip.

## Validation performed

- Native CMake/Ninja build: completed with no rebuild errors.
- Native CTest: 1/1 test passed.
- XML parse: all 18 XML files parsed successfully.
- A full Android/Kotlin compile was **not** performed: this environment has no Gradle executable, no Gradle wrapper JAR, and no Android SDK/platform `android.jar`/NDK. A valid APK therefore was not produced.
- No runtime camera test on an SM-A065F was possible in this environment. Preview rotation, AF lock behavior, RAW_SENSOR availability, HDR burst behavior, MP4 decode/poster extraction and thermal performance remain device-validation items.

## Files principally changed

- `app/src/main/java/com/titan/optics/MainActivity.kt`
- `app/src/main/java/com/titan/optics/CameraEngine.kt`
- `app/src/main/java/com/titan/optics/Prefs.kt`
- `app/src/main/java/com/titan/optics/Overlays.kt`
- `app/src/main/java/com/titan/optics/astro/AstroRawFrameWriter.kt`
- `app/src/main/res/layout/activity_settings.xml`
- `app/build.gradle.kts` (version 26.1 / versionCode 27)

## Recommended next device test

Install a debug build in a configured Android toolchain and test, in order: (1) rear camera landscape/portrait preview and tap AF on near/far objects, (2) front fixed-focus behavior, (3) standard 1080p30 MP4 record/play/gallery poster, (4) HDR support and merged output, (5) Astro entry availability and a 3+ RAW capture/stack test. Save the exact failing MP4 and logcat output if the Gallery poster or encoder issue recurs.
