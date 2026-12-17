# Titan Optics v13 – AI-aware imaging and spatial-only video

## Delivered in this source package

### Offline scene understanding for still photos
The Android app bundles these ML Kit components in `app/build.gradle.kts`:
- Face Detection (`com.google.mlkit:face-detection:16.1.7`) in accurate mode.
- Default Image Labeling (`com.google.mlkit:image-labeling:17.0.9`) for global scene/object labels.
- Selfie Segmentation (`com.google.mlkit:segmentation-selfie:16.0.0-beta6`) in `SINGLE_IMAGE_MODE`, enabled only on devices passing a conservative memory/CPU gate.

No `INTERNET` permission is declared in the manifest. The bundled ML Kit models are packaged with the app and do not need a runtime model download. The analyzer works on a downscaled still-photo proxy, has a bounded wait, permits only one in-flight analysis, and returns neutral masks if a model fails or times out. It does not identify people, store biometrics, or process video frames.

### Scene-aware photo processing
`GlPhotoProcessor` combines:
- bounded parallel histogram analysis (up to four CPU workers, reserving at least one logical core where possible);
- GPU edge-aware spatial bilateral filtering;
- conservative detail recovery gated by local gradients and luminance;
- AI face masks to reduce smoothing and give restrained face shadow lift;
- person foreground confidence masks on eligible devices;
- global scene labels to select conservative tuning for portraits, architecture, vegetation and landscapes;
- Smart Lighting and the existing colour-grade pipeline.

The processing path is optional and protected: if the image exceeds the processing/heap budget, EGL/GPU setup fails, ML analysis fails, or an out-of-memory condition occurs, the original JPEG is retained as the fallback. JPEG quality is set to 95 for successful processed output.

### Face-aware camera metering
When the Camera2 HAL reports face-detection support, the camera requests the supported face-detection mode and uses the largest face rectangle for AF/AE metering. User tap-to-focus has priority. Regions are only sent where the camera reports support. Devices without HAL face statistics continue using ordinary autofocus/auto-exposure.

### Video: strictly single-frame / spatial only
The GL video renderer has no previous-frame texture, previous-frame FBO, temporal blending shader inputs, optical-flow path, or frame-interpolation path. Each frame is processed independently with spatial edge-aware filtering, local tone and restrained detail. The thermal/frame-time budget only scales those spatial operations. Selfie segmentation and other ML Kit frame analysis are not called by the video pipeline.

## Important limitations (do not interpret this build as Pixel/iPhone parity)
- Face detection produces face bounding boxes, not precise skin/eye semantic segmentation.
- The default image labeler returns image-level labels. It does not create per-pixel building/vehicle/sky masks.
- Selfie segmentation provides a foreground/person confidence mask, not general semantic segmentation for all object classes.
- The denoising, detail and tone-recovery passes are classical spatial/GPU algorithms guided by ML scene hints. There is no bundled neural image-denoising, neural super-resolution, deblurring, or neural low-light-restoration weight file in this package.
- No temporal denoising or motion-compensated image fusion is present in the video path by design.
- No image algorithm can reconstruct guaranteed true detail that the sensor never captured. Neural enhancement may hallucinate texture; this package intentionally does not claim otherwise.
- The existing HDR multi-exposure still-photo path is preserved. Moving subjects can still be challenging for multi-frame HDR; use a single exposure for fast movement.
- Very large images above the configured processing edge / memory budget may be saved untouched rather than risk crashing or losing a capture.

## Validation status
Static source checks were performed on this package:
- no `INTERNET` permission in the app manifest;
- all three bundled ML Kit dependencies are declared;
- no previous-frame/temporal/motion-compensation sampling state remains in the GL video renderer;
- no `temporalStrength`, previous-frame texture or previous-frame uniform remains in Kotlin/GLSL video code;
- the AI analyzer is called from the still-photo post-processing path, not the video render loop;
- processing errors and memory pressure fall back to the original JPEG.

An Android Gradle build, unit tests, emulator run and physical-device camera/thermal tests were **not** performed in this environment because the source archive has no Gradle wrapper and the environment has no Gradle installation or configured Android SDK. Do not describe this package as build-verified or device-validated until CI or Android Studio runs those checks.
