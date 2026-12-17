# Titan Optics v17 source changes

## Preview reliability
- Added a TextureView frame watchdog. A session that configures but produces no displayed frames is now detected rather than remaining silently black.
- On the first detected no-frame condition, the app retries once with another preview output size advertised by that camera, rebuilds the Surface after closing the old session, and shows a visible retry message if frames still do not arrive.
- A manual retry and a new Activity/Surface lifecycle reset the fallback. This is a defensive recovery, not proof that every vendor camera HAL works; physical testing is still required.

## AI/photo processing
- Added LiteRT 2.3.0 GPU dependencies and a GPU-only NAFNet-SIDD width32 tiled-restoration adapter, called only for dark still photos and only when the exact `.tflite` asset is present and device budgets allow it.
- NAFNet is deliberately not run at preview/video time. The existing spatial GL path remains the fallback and has reduced its second denoise pass when NAFNet actually succeeds.
- The NAFNet binary itself is absent because outbound DNS/network access to the model host was unavailable in the editing environment. The exact expected filename, official source, MIT license and SHA-256 are in `app/src/main/assets/NAFNET_MODEL_REQUIRED.txt`. No fake/empty file is substituted.
- No compatible, verified super-resolution or neural low-light model binary is bundled. ML Kit scene analysis is not represented as image restoration.

## Existing HDR and video behavior retained
- HDR remains a five-JPEG computational burst at fixed EV compensation with per-frame measured exposure, translation alignment, ghost rejection and gain-map-style full-resolution application. It is not RAW Bayer HDR+.
- Video remains current-frame-only spatial processing. No temporal denoise, optical flow, frame blending or interpolation was introduced.

## Verification limitations
- All resource XML files parsed successfully; changed source call sites and model references were checked. The NAFNet adapter passed a Kotlin compile check against local API stubs, not against the official Android/LiteRT binaries.
- This environment has no Gradle executable, Android SDK, attached Android device or Gradle wrapper in the supplied ZIP. Therefore no full APK build or real-device camera/HDR/inference test could be run.
