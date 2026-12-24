# Titan Optics v26.3.14 — photo colour/HDR and video-orientation repair

## Scope
- Still-photo processing and JPEG HDR colour/highlight/shadow handling.
- Video orientation metadata only. No video performance, encoder, preview, TextureView, preview sizing, preview rotation, or OpenGL preview path changes.

## Changes
1. `Selection.videoOrientationFromEvent()` applies the Camera2 `OrientationEventListener` convention for video metadata (rear: sensor + event angle; front: sensor - event angle). It is used only by MediaRecorder/GPU encoder setup. Still-photo EXIF/Camera2 orientation and preview transforms remain unchanged.
2. NAFNet-SIDD output is used as a luminance-restoration signal while source chroma is preserved. This prevents independent RGB model output from imposing a magenta/green cast on phone JPEGs. Face/hair protection remains in place.
3. HDR all-invalid pixels now retain chroma from the least clipped / least crushed bracket sample instead of becoming neutral grey.
4. HDR deep-shadow gain is shared across RGB channels to avoid magnifying tiny per-channel values into purple/green colour shifts.
5. The architecture mask fallback now uses ML Kit image labels as a soft prior rather than requiring a confident whole-image label before detecting masonry.
6. Version bumped to 26.3.14 / versionCode 43.

## Known limitations
- The ZIP does not contain `scene_segmentation_ade20k.tflite`; therefore true ADE20K per-pixel sky/vegetation/architecture inference remains unavailable. The current sky/vegetation/architecture masks are heuristic fallback masks informed by ML Kit labels and selfie/person segmentation; they are not a semantic segmentation model.
- JPEG HDR cannot recover detail absent from every bracket frame. The exposure planner/capture pipeline must provide a genuinely underexposed frame for clipped highlights.
- Build and device image quality require Android SDK/NDK + device validation. This environment does not include a Gradle wrapper or a working Gradle executable, so no APK build is claimed.
