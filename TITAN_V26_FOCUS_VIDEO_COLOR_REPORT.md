# Titan Optics v26 — Smart Focus, Color Pipeline and Video Source Upgrade

Date: 2026-12-18  
Base: `Titan-Optics-v25-source.zip`  
Package/application identity: preserved  
Version: 26.0

## Summary

This update adds an explicitly opt-in Smart Focus layer (`F`), keeps ordinary Camera2 autofocus independent when `F` is OFF, separates the GPU recording switch from the preview preference, changes creative color looks to post-ISP parameters, reduces RGB edge-color bleed in the spatial shader, and selects a higher supported video source size only when the camera reports an adequate frame-time budget.

## Changes made

### Smart Focus (`F`)

- Added `focus_mode_btn` in the camera top bar. `F` is OFF by default and is disabled while recording or in manual Pro focus.
- When F is OFF, Camera2 continuous picture/video AF and normal touch-to-focus remain in control. Face/object AI regions are not submitted as AF/AE regions in this mode.
- When F is ON, a separate YUV_420_888 analysis stream is attached if the camera supports a valid stream combination. It is capped at VGA-class analysis dimensions, uses `acquireLatestImage`, drops frames while inference is busy, and is rate-limited to around 4–5 inferences/second.
- ML Kit streaming object detection uses its default single-prominent-object mode. Detected tracking IDs and bounding-box continuity are used to reduce target switching. A tap has priority; its normalized target is followed while the detector maintains identity. Camera2 AF regions are updated only when a target change/movement threshold is crossed, and AF START is sent only for a new target.
- If the optional YUV stream cannot be configured, the camera session retries without it and keeps ordinary hardware AF/tap regions. F's semantic tracking is then unavailable rather than breaking the preview.
- Closing F detaches the Camera2 session before closing the optional ImageReader, closes the detector, clears its regions, and restarts the ordinary session.

### Color and pink/purple edge artifact mitigation

- Creative filter gains are no longer sent as `COLOR_CORRECTION_TRANSFORM`; sensor calibration/AWB remains with the camera ISP. Creative looks are applied after ISP output.
- Presets use separate saturation/warmth/teal-shadow/contrast/lift parameters rather than the former red/green/blue channel-gain model.
- Removed the fixed warm RGB addition in the video face-shadow effect. Face lift is now luminance-only.
- Video and still-photo spatial filters now denoise chroma while preserving centre-pixel luma; edge weights consider both luma and chroma similarity. Detail recovery is restricted to low-amplitude luminance residuals to reduce color fringing and ringing.
- Face masks reduce the intensity of creative warmth/teal/saturation changes to help protect skin tones.
- Highlight clipping uses a common RGB scale rather than clipping each channel independently.
- `SelectionTest` adds a uniqueness check for the grading parameter signatures. The UI thumbnail remains a lightweight ColorMatrix approximation and is not yet pixel-identical to the live shader.

### Portrait

- Added a Portrait toggle to the existing More modes list.
- Portrait processing is restricted to still photos and uses the available person/face/hair matte to softly reduce background detail.
- It is explicitly not claimed as metric-depth bokeh: no aligned DEPTH16 stream or Depth Anything model is integrated in this release. It is not applied to video.

### Video and zoom source

- `videoGpuEnabled` is independent from `gpuPreview`; the GL path can be created for GPU recording even when the user did not enable GPU preview, subject to GL availability.
- GPU video input selection prefers a camera-reported higher-resolution SurfaceTexture stream with matching aspect ratio and sufficient reported per-size frame-rate ceiling, capped at 2560 long side. Unknown or insufficient frame-time values are rejected rather than assumed adequate; the caller can use the ordinary encoder path.
- The selected MediaRecorder output resolution stays the selected real supported output unless the camera/encoder setup rejects it and the existing explicit fallback logic reports the actual fallback.
- Video sharpening is restrained to low luminance detail amplitude; no temporal denoising, frame blending, optical flow or interpolation is added.
- EIS remains requested only when Camera2 reports support. The code checks `CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE` after warm-up and warns if the HAL reports it inactive. OIS and EIS are not simultaneously forced.

## Important implementation limits

- ML Kit's built-in stream detector tracks the most prominent generic object by default. It is not an unrestricted detector for every class or every small object, and it does not produce a pixel-accurate instance mask. A tap still sends a Camera2 AF region for any visible target the lens can focus on, even if AI does not recognize it. Tracking an arbitrary tapped object continuously is limited to objects for which ML Kit provides a stable tracking result.
- No dedicated animal model, custom universal detector, Face Landmarker `.task`, Depth Anything model, or true RGB/DEPTH16 fusion is bundled in this archive.
- Portrait mode is person segmentation based and still-photo only; it is not full depth-aware optical simulation.
- Digital zoom still crops the camera field of view. A higher supported input stream may preserve more source samples before downscaling, but cannot restore sensor detail that was never captured. No artificial sharpening is used to pretend otherwise.
- EIS activation is hardware/stream-combination dependent. Camera2 documentation says not all sizes/FPS or surface combinations are stabilized; a MediaRecorder/MediaCodec output at <=1080p30 is the documented guaranteed combination when supported. The GPU path's camera input is a SurfaceTexture, so the new result check is essential and hardware validation is still required.
- The preview input size helper only filters advertised SurfaceTexture outputs and their reported frame-time ceiling; multi-stream throughput can still differ from the isolated advertised duration.
- Photo enhancement still creates a full final output Bitmap and a JPEG byte array after tile processing. It is not a fully streaming tile-to-encoder implementation.
- Filter thumbnails use a simplified Android ColorMatrix approximation; the actual shader is richer. Thumbnail and final output can therefore look different until the UI preview is rendered with the same grading shader.

## Files changed in v26

- `app/build.gradle.kts` — version 26.0 and ML Kit object-detection dependency.
- `app/src/main/res/layout/activity_main.xml` — top-bar F control.
- `app/src/main/java/com/titan/optics/Prefs.kt` — persisted Smart Focus and Portrait options (F default OFF).
- `app/src/main/java/com/titan/optics/MainActivity.kt` — F toggle lifecycle, Portrait toggle, GPU video path separation, high-resolution source selection, stabilization inactive warning.
- `app/src/main/java/com/titan/optics/CameraEngine.kt` — optional YUV stream, throttled object detection, tap/track target priority, AF hysteresis/rate limits, F-off restoration, EIS result diagnostics.
- `app/src/main/java/com/titan/optics/SmartFocusPolicy.kt` — generic target selection, tracking identity continuity, geometric fallback and box smoothing.
- `app/src/main/java/com/titan/optics/Selection.kt` — high-resolution video input chooser with strict per-size frame-time check.
- `app/src/main/java/com/titan/optics/Models.kt` — filter look parameters.
- `app/src/main/java/com/titan/optics/LocalTone.kt` — post-ISP grade parameter mapping.
- `app/src/main/java/com/titan/optics/GlRenderer.kt` — video chroma-only edge-aware denoise, luma-only detail, face-neutral lift, creative look uniforms.
- `app/src/main/java/com/titan/optics/GlPhotoProcessor.kt` — matching still-photo chroma/luma separation, creative look, and optional still Portrait mask effect.
- `app/src/test/java/com/titan/optics/SelectionTest.kt` — source FPS selection and filter signature tests.
- `app/src/test/java/com/titan/optics/SmartFocusPolicyTest.kt` — selection continuity, tap priority and distractor rejection.
- `verification/FocusPolicySmoke.kt`, `verification/SelectionSmoke.kt`, `verification/DimStub.kt` — local standalone JVM smoke harnesses.

## Validation performed in this environment

- SmartFocusPolicy standalone Kotlin smoke tests: 4 passed.
- Selection standalone Kotlin smoke tests: 3 passed.
- XML well-formedness: 17 resource/manifest XML files parsed successfully.
- Coarse source balance check: braces balanced for the principal modified Kotlin sources; GLSL raw-string delimiter counts balanced.
- Android Gradle build/JUnit suite/APK assembly: NOT RUN. No Gradle executable, Gradle wrapper, Android SDK, `android.jar`, or connected Android device is available here.
- OpenGL shader compilation on an actual GLES driver: NOT RUN. No `glslangValidator` is installed and the GLES implementation is driver-specific.
- Camera2 F mode, EIS, OIS, zoom detail, portrait quality, photo capture/crash, and video recording on Galaxy A06: NOT RUN.

## Build and hardware caveat

This is a source-level implementation and static/small-JVM validation, not a verified installation package. Do not describe it as a successful APK build or claim the Galaxy A06 camera behavior is proven until built and tested on that device.
