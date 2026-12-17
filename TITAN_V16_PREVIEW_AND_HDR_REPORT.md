# Titan Optics v16 – Preview startup hardening

## Changes
- The TextureView SurfaceTexture now receives a camera-advertised preview buffer size before it is wrapped in `Surface`.
- Normal camera startup now uses the direct TextureView/Camera2 path instead of a persisted optional GL preview path. This prevents a stale GPU-preview preference or GL driver failure from black-screening the viewfinder.
- CameraEngine.start() closes any partially-open previous CameraDevice/session before retrying, preventing the old `device != null` guard from discarding the new `onOpened` callback.
- Camera pipeline errors are now persistent and visible in the preview as a tappable retry message, rather than only a short Toast.
- HDR UI text now accurately says five-frame computational burst.

## HDR / RAW / AI truth
- The existing v15 HDR path captures five JPEG frames at constant AE compensation (0 EV), stores per-frame exposure time and ISO, aligns at reduced working resolution, performs robust fusion and applies a gain map to the full-resolution reference JPEG.
- It is NOT Google's proprietary HDR+ implementation and is NOT RAW Bayer fusion. It currently uses translation-only alignment and JPEG data.
- No NAFNet/MIRNet/Restormer/Real-ESRGAN model weights are bundled in this source. ML Kit face/label/segmentation components are scene-analysis tools, not image restoration networks.
- RAW is optional: a final JPEG/HEIF can be saved after internal RAW processing. RAW does not intrinsically create noise; it preserves sensor data before ISP processing, but requires more memory and may be unsupported or slow on some devices.

## Verification
- Source-level checks and XML parsing performed.
- Gradle/Android build and on-device Camera2 testing were not available in this environment. Therefore this package is a source patch, not a verified APK.
- If preview remains black, the newly visible retry/error overlay should expose the actual Camera2 failure reason instead of hiding it. A device logcat/diagnostic capture will still be needed to identify vendor-specific failures.
