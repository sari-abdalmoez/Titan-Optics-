# Titan Optics v26.3.10 - fixes from the screenshot report

Version 26.3.9 -> 26.3.10 (code 39) because behaviour changed. Not built, not run on a device: no Android SDK here. Native C++ tests (g++) pass.

## Found in v26.3.9 (my own delivery)
`MAX_CONFIGURE_REOPENS` was used but never defined (a replace had silently not matched), so v26.3.9 would not have compiled. Defined now. A whole-tree check for undefined constants, R.id / R.drawable references, XML validity and brace balance is clean.

## 1. "Camera session error (reason 3)"
That text comes from `createCaptureSession` throwing CameraAccessException CAMERA_ERROR: the device itself is unusable (typically right after another camera app held the sensor), not a bad stream list. The old code kept shrinking photo sizes on that dead device. Now CAMERA_ERROR / DISCONNECTED / IN_USE / MAX_CAMERAS_IN_USE, a closed-device IllegalStateException and a failed setRepeatingRequest all close the device, wait for onClosed and reopen it (3 attempts: 0.3 / 1.2 / 2.7 s) before the error screen. Needs a device run to confirm; logs: `TitanCameraSession`, `TitanCameraLifecycle`.

## 2. Flash and timer
- Top bar: 48 dp touch targets with 28 dp vector icons (flash / flash-off / timer) and a label (A, 3s, 10s) instead of 13 sp glyphs.
- Flash was never given a precapture sequence, the preview ran with plain AE_MODE_ON (so AE never reported FLASH_REQUIRED), and FLASH_MODE_OFF was sent even with the AE flash modes. Now: photo preview uses ON_AUTO_FLASH / ON_ALWAYS_FLASH; a still with flash first sends CONTROL_AE_PRECAPTURE_TRIGGER_START, waits (max 2 s) for AE to leave PRECAPTURE, then captures; forced flash adds FLASH_MODE_SINGLE; AUTO leaves the decision to AE; video never uses the AE flash modes. Logs: `TitanFlash`. HDR is skipped while flash is forced ON.

## 3. Photo and video resolution
- Photo: only 12-50 MP sizes are offered (>= 11.5 MP, <= 52 MP) when the camera has any; a camera with nothing that large keeps its real sizes. The "2.1 MP / 16:9" in your screenshot was a 1080p-only 16:9 list; the ratio toggle now refuses a ratio the camera cannot deliver at 12 MP+ (with a message) instead of flipping to a tiny size, and a saved 16:9 setting falls back to 4:3 on such a camera. No upscaling or fake resolution is used. Tests updated (108 MP / 64 MP streams are above the 50 MP cap).
- Video: the top chip shows FHD / FHD+ / 2K / 2K+ / QHD / 4K with FPS and opens a dropdown under the toolbar, as in your reference: Flash (torch), Video quality (one button per validated size above 720p, names FullHD, FullHD+, 2K, 2K+, QHD, QHD+, 4K, HD+; same-name sizes get the aspect ratio), Frames per second (real rates plus A = Auto, saved in `videoFpsAuto`), and the H.264/HEVC switch. Options still come from the validated list (camera, encoder, concurrent streams) and refresh on camera/codec change.

## 4. Backlight and haze
A single JPEG cannot recover a window the ISP already clipped, so two layers:
- Auto HDR (new, default on, tools sheet tile): when HDR is off, a 64x48 preview sample with >=3% near-white and >=20% near-black triggers the exposure-bracket HDR for that shot ("Backlight detected: using HDR").
- Photo shader: black-point correction from the 5th percentile (removes the milky veil, bounded to 0.12) and luma-only local contrast around the tone-mapped local mean (0.14 dark / 0.22 normal / 0.34 backlit). Logged as `dehaze ...` in `TitanGlPhoto`.
Unverified visually: thresholds are reasoned, not tuned on real scenes.
