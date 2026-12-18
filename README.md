# Titan Optics v26 source

Android Camera2 camera application with optional OpenGL ES preview/encoder processing, ML Kit, MediaPipe Tasks Vision and LiteRT still-photo enhancement.

## Open and build

1. Extract the ZIP.
2. Open the `source` folder in Android Studio.
3. Install the Android SDK/platform and compatible Gradle distribution requested by Android Studio.
4. Sync the project, run the `app` debug variant, then install it on an Android 11+ device.

This package does not include a Gradle wrapper. Android Studio must use an installed compatible Gradle distribution.

## v26 imaging pipeline

- Corrected EV100 exposure calculation and connected camera exposure metadata to Strong Auto.
- Still photos use face/person masks, adaptive subject shadow recovery, face landmark-relative surface depth, edge-aware denoising and local detail recovery.
- NAFNet-SIDD remains a conditional dark-still denoiser only; it is not super-resolution or general relighting.
- The opt-in GPU preview setting is now connected to surface creation. Direct TextureView remains the default for startup reliability and a watchdog falls back if GL preview fails.
- GPU preview and encoder share a spatial-only shader with optional Camera2 face geometry. No temporal denoising, frame blending or optical flow is used.
- The user-supplied six-class model is segmentation, not depth. Full-scene Depth Anything V2 has not been bundled because its runtime path still requires compatibility validation.

## Validation limits

EV100/tone behavior was exercised in standalone Kotlin checks, and video/base/photo shader sources were compiled and linked with a software GLES compiler. The video sampler was substituted from Android external-OES to 2D only for that syntax check; the Android-specific external texture binding remains unverified. The Android project itself has not been compiled or installed here: Android SDK, Gradle executable/wrapper, emulator and connected target phone are unavailable. Camera alignment, model inference, thermal behavior and actual photo/video output still require testing on the device.

See `AI_IMAGING_PIPELINE.md`, `TITAN_V26_IMAGING_IMPROVEMENTS.md`, and `DEPTH_MODEL_STATUS_V26.md` for implementation details and limits.
