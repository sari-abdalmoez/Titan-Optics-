# Titan Optics v26.3.1 — HDR, Astro and AI processing repair

## Source changes

### HDR
- Replaced the costly per-frame rotation/scale similarity search in the HDR hot path with the existing coarse-to-fine detail-map translation registration. The capture is a short burst; this avoids spending CPU fitting moving objects/parallax as camera motion. Existing exposure normalization, ghost rejection, anchored tone mapping and full-resolution gain-map application remain enabled.
- Added a lower 960px working tier when the app heap is constrained; 1280px remains the normal tier and 1600px remains reserved for high-headroom heaps.
- Disabled NAFNet only in the post-HDR finishing pass. HDR has already combined several exposures; a second neural denoise pass was an avoidable source of latency and could soften fine detail. The normal still-photo NAFNet preference remains available.

### Astro RAW
- Corrected dynamic black-level handling to read the four channels from Android's `RggbChannelVector` rather than treating the value as an array. This preserves separate red, green-even, green-odd and blue black levels and avoids CFA colour bias.
- Kept DNG orientation mapped to EXIF orientation constants (1/3/6/8), and retained the linear F32 mosaic path used by the native stacker.
- Changed the default manual Astro capture point to 1.5 s / ISO 800, clamped to the camera's reported sensor ranges. The RAW sequence remains sequential and memory-budgeted.
- Made the stack progress executor reference volatile to make cancellation/progress teardown safer across worker/UI threads.

### NAFNet / entry-level devices
- Relaxed the preflight device gate: devices are no longer rejected solely for having fewer than six logical CPUs or a 256MB-only app heap. A lower 750k-pixel per-tile ceiling and 64MB free-headroom threshold are used on the entry tier; stronger devices retain the higher limits.
- GPU execution remains optional and guarded. This does **not** guarantee NAFNet on every Galaxy A06 variant: LiteRT GPU driver support, actual heap headroom and thermal state still decide whether the model initializes and runs. No unvalidated CPU fallback was added because it could make multi-tile capture processing unacceptably slow.

## Validation performed
- Native Astro C++ core configured and built with host CMake/Ninja.
- Native CTest: 1/1 passed.
- Pure Kotlin HDR core (`ColorMath`, `Align`, `HdrFusion`, `HdrBracket`) compiled successfully with `kotlinc`.
- Android resource XML parsing is checked separately in the build verification script.

## Not verified
- No Android Gradle wrapper, Gradle installation, Android SDK/NDK or `android.jar` is present in this execution environment. Therefore a full Kotlin/Android compile and APK build were not possible here.
- No Galaxy A06 or RAW-capable physical camera was connected. Camera2 RAW session configuration, LiteRT GPU availability, real capture timings, sensor black-level values and final image quality require handset validation.
- The HDR alignment is intentionally translation-only in this fast path; it is not a proprietary HDR+ implementation and does not solve strong parallax, rolling shutter or large scene motion.
