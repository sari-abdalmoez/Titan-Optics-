# Titan Optics v26 — imaging improvements

## Implemented in source

### Exposure and tonal response
- Corrected EV100 ISO compensation in `SmartLighting.ev100`.
- Rejects invalid aperture, shutter or ISO metadata.
- Still-photo tone mapping blends whole-image histogram evidence with EV100; highlights are protected by a bounded shoulder.
- Video Strong Auto consumes EV100 directly and adapts shadow lift/highlight roll-off without a synchronous CPU readback of the preview texture.

### Face and subject lighting in still photos
- Reads face and person mask luminance from the scaled image proxy.
- Derives bounded face/person shadow-lift values from measured subject brightness.
- Applies RGB-proportional gain in the shader to avoid a large hue shift while lifting dark subject regions.
- Uses face/hair masks to protect facial texture and hair edges from excessive denoising and sharpening.

### Facial geometry and 2.5D contour cue
- Uses the supplied Face Landmarker task to obtain dense 3D normalized face landmarks.
- Interpolates landmark Z values into a 128x96 guide and computes a restrained contour-lighting cue from its gradient.
- The guide is relative facial surface depth only. It is neither camera-calibrated nor a depth estimate for the body, objects or background.

### Video face-aware processing
- Wires the existing GPU-preview preference into surface creation while retaining direct TextureView as the default and preserving the watchdog fallback.
- Uses Camera2 HAL face rectangles and optional eye/mouth points as low-cost live metadata.
- Adds a feathered face region, conservative cheek/nose/jaw light shaping and chroma cleanup.
- Applies the same shader to preview and GPU encoder.
- Removes per-frame CPU `glReadPixels` of the 64x48 base layer. The texture is still sampled on GPU.
- Fixed GLSL issues found by compiling the video shader: renamed a reserved identifier and added the missing luma helper.
- Keeps current-frame spatial denoising/detail only; no temporal filters or optical flow.

## Deliberately not claimed

- Full-scene depth is not integrated. The supplied `model.tflite` is semantic selfie segmentation, not Depth Anything.
- Depth Anything V2 Small was not bundled because a compatible model/runtime path could not be validated in this environment. No unverified runtime upgrade is included.
- NAFNet remains a still-photo denoiser and is not routed into video.
- No claim is made that the shader or models compile/run correctly on the target phone until an Android build and device test succeeds.

## Verification

Standalone Kotlin checks cover EV100 direction, invalid exposure metadata and tone-target response. Video/base/photo shader sources were compiled and linked in a software GLES context after substituting the unavailable external-OES sampler with a regular 2D sampler for syntax validation. These checks do not replace Android-driver, Camera2, model-inference or device tests.
