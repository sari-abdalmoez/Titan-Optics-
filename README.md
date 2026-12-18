# Titan Optics v26 source

Android Camera2 application source with optional local ML Kit/LiteRT and OpenGL processing.

## Open and build

1. Extract the ZIP.
2. Open the extracted folder in Android Studio.
3. Install a compatible Gradle distribution and the Android SDK/platform/build tools required by `app/build.gradle.kts`.
4. Sync the project, build the `app` debug variant, and test on the target device.

This source package does not contain a Gradle wrapper. This handoff was validated with standalone JVM smoke checks and XML parsing only; it was not built into an APK in the current environment.

## Features and limits

- Camera2 preview, JPEG capture, MediaStore saving and optional still-photo GPU/AI processing.
- Optional top-bar **F Smart Focus**. F defaults OFF; OFF leaves ordinary Camera2 continuous AF and normal tap-to-focus in control. F ON adds a throttled, optional YUV object-tracking analysis stream and target-priority AF regions.
- ML Kit stream object tracking follows the single most prominent generic object by default. It is not a universal detector/segmenter for every object category; touch-to-focus still provides a hardware AF region even if AI cannot label/track the object.
- Still-photo Portrait uses available person/face/hair masks for mild separation. It is not metric-depth bokeh, does not affect video, and needs visual validation.
- Creative filters are applied after camera ISP output using post-ISP grading parameters. This build mitigates chroma edge bleed and pink/warm face tint; it does not contain proprietary Apple/Sony/Google LUTs or algorithms.
- Video GPU input resolution is selected only from camera-reported SurfaceTexture sizes with a sufficient per-size frame-time ceiling. Digital zoom still crops the sensor image and cannot recreate unrecorded detail.
- Camera2 EIS/OIS are requested only when reported by the device; the actual EIS result is checked during recording. The active stabilization result can vary by resolution, FPS and target-surface path.
- Video processing is spatial-only per frame. No temporal denoising, frame blending, optical flow or interpolation is included.

## Bundled models

- `nafnet_sidd_width32_fp16.tflite`: optional still-photo denoising model; not super-resolution, depth estimation, or video enhancement.
- `hair_segmenter.tflite`: hair region matte model.
- Person segmentation and face/object detection use ML Kit APIs.

No Face Landmarker task bundle, general-purpose depth model, DEPTH16 fusion pipeline, or universal object instance-segmentation model is bundled in this source archive.

See `TITAN_V26_FOCUS_VIDEO_COLOR_REPORT.md` for changed files, implementation details, validation and limitations.
