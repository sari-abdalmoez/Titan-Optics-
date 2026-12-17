# Titan Optics v18 implementation report

## Included
- Bundled `nafnet_sidd_width32_fp16.tflite` in `app/src/main/assets/` (62,454,048 bytes).
- Verified SHA-256: `f8fbaa422411683c53e802cf7cc7cf9be0a0de00886ad4af057232e26b172a0c`.
- LiteRT GPU-only NAFNet inference on dark still photos, using 256x256 spatial tiles with overlap blending.
- Increased face/person/hair guidance masks to 128x96.
- Face-aware protection: NAFNet blends more of the original captured pixels back into detected face regions; the OpenGL pass also reduces denoising and detail manipulation there.
- Hair-region protection: a conservative soft prior above and beside detected face boxes, further used to retain original detail. This is not a strand-accurate hair segmentation model.
- Person/background segmentation through the bundled ML Kit selfie segmenter, plus global scene labels for portrait, architecture, vegetation, landscape and general scenes.
- Scene-aware denoise/detail tuning remains local to still-photo processing.
- App version updated to 18.0 (versionCode 18).

## Safety and fallbacks
- NAFNet is optional and GPU-only. If the asset, LiteRT GPU delegate, device memory budget or inference is unavailable, Titan falls back to the existing spatial OpenGL photo processing.
- ML analysis is local/on-device and only used for captured still images. It is not added to camera preview or video.
- The video path remains spatial-only: no temporal denoising, optical flow, frame blending or frame interpolation.
- This is not full multi-class semantic segmentation (for example separate sky/building/tree pixel masks). The current segmentation is person foreground/background, complemented by scene classification.

## Verification limits
- The uploaded model file size and SHA-256 were verified.
- Source references and asset packaging were checked.
- This environment does not have Gradle, a Kotlin compiler, Android SDK or a physical device, so an APK build, Android compilation and camera/runtime testing could not be performed here. Install/build testing is still required before release.
