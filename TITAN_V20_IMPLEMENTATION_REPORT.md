# Titan Optics v20 — Professional camera, HDR and AI update

## Core stability and preview
- Kept the full-size camera viewport: the preview container fills the area allocated by the camera screen and the TextureView transform applies a centered crop while respecting sensor rotation and front-camera mirroring.
- The settings layout has explicit width/height attributes for all Android view elements. Settings controls are connected to persistent preferences and the camera/processing code reads those preferences.
- Stopped Pro scopes sampling and cleared the overlay when the preview surface is destroyed, preventing a delayed preview-bitmap sampling callback from running against a dead surface.
- The direct TextureView camera path remains the startup default. Optional GL preview cannot block camera startup and the existing watchdog/retry fallback remains in place.

## Pro camera and monitoring
- Retained existing supported manual camera controls: ISO, exposure time, EV compensation, manual lens focus when exposed by the HAL, and the camera's available AWB presets.
- Added optional preview-only live tools in Pro mode: a 32-bin luminance histogram, a coarse highlight/zebra estimate, and a coarse edge/focus-peaking guide. Samples are taken from a 96x54 TextureView bitmap roughly every 0.9 seconds, or more slowly under moderate thermal load.
- These scopes are display aids from the rendered preview, not calibrated raw-sensor metering. They do not modify or get written into captured media.
- Existing cinematic colour profiles remain selectable and adjustable through the filter-strength control.

## HDR
- Replaced the previous all-zero exposure-compensation request with a real exposure bracket derived from the camera's reported compensation range and step size, centred on zero EV. The range is limited to a practical maximum of about +/-2 EV; the pipeline captures three or five distinct frames depending on sensor support.
- The zero-EV frame is the high-resolution reference image.
- Registration now estimates translation and then performs a bounded similarity search for small in-plane rotation and uniform scale. This is not projective homography, rolling-shutter correction, depth-aware parallax handling, or dense motion estimation.
- Fusion normalizes using measured exposure time x ISO, uses exposure-aware weighting, median radiance consensus and conservative per-pixel outlier rejection.
- Working fusion resolution is 1280px long edge by default and may rise to 1600px only with explicit heap headroom. Full-resolution output applies an edge-aware gain map to the reference JPEG in strips. This preserves the reference photo's output dimensions but does not recreate high-frequency information from all bracket frames at full sensor resolution.
- On OOM, HDR retries at the conservative working size and retains a normal JPEG fallback path.

## On-device AI
- The uploaded NAFNet-SIDD-width32 FP16 LiteRT weight remains bundled at `app/src/main/assets/nafnet_sidd_width32_fp16.tflite` and is checksum-verified against the supplied file.
- NAFNet is GPU-only, optional, still-photo-only, tile-based, and limited to darker captures. It skips unsupported GPUs, low-memory/low-core devices and devices reporting severe thermal pressure. Classic spatial processing remains the fallback.
- Face-aware processing uses ML Kit face boxes to protect face regions from excessive denoising. The hair protection is a soft estimated halo around detected faces, gated by the person foreground mask; it is not strand-level hair matting.
- Scene analysis uses offline ML Kit global image labels, and person segmentation uses an offline selfie foreground mask. This is not pixel-wise semantic segmentation for separate sky/tree/building/animal classes.
- The scene category selects conservative global processing strengths; masks guide face/person local protection.

## Video and image profiles
- Video processing remains spatial per frame. Smart Lighting now derives its tone target from the current frame instead of smoothing across prior frames. No temporal denoising, optical flow, frame interpolation, or frame blending was added.
- Existing cinematic colour presets and video quality profiles are retained. GPU video processing remains optional and the existing adaptive frame budget / thermal throttle limits optional spatial passes.
- Manual Kelvin white balance, explicit persistent AE/AF lock controls, calibrated raw histogram/zebra, dedicated low-light enhancement weights, and a validated super-resolution model are not included in this revision. The current NAFNet weight is a denoiser, not a super-resolution or low-light relighting model.

## Validation and known constraints
- XML parsing, view dimensions, ID references, pure Kotlin HDR core compilation and synthetic HDR bracket/alignment smoke checks were run.
- The supplied NAFNet model is present and its SHA-256 is `f8fbaa422411683c53e802cf7cc7cf9be0a0de00886ad4af057232e26b172a0c`.
- Full Android Gradle build, instrumented camera test, APK installation, thermal behavior test and physical preview validation could not be run because this workspace has no Android SDK or Gradle executable and the project has no Gradle wrapper.
- Thus this is a source update, not a verified installable APK. The final viewport crop, device-specific camera characteristics, ML delegate compatibility and frame rates must be tested on the target phone.
