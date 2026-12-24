# Titan Optics v26.3.12 – Photo Resource Scheduler & Backlight Repair

## Scope
This patch is based on the uploaded `Titan-Optics-v26_3_12-ui-fringes (1).zip` source. It changes still-photo processing and still-photo HDR only. It does not change the preview surface, preview transforms/aspect ratio/rotation, video recording pipeline, or video performance logic.

## Changes

### 1. One-time device profile
- Added `TitanDeviceProfile`.
- Detects logical CPU count, best-effort high-capacity core count from Linux `cpu_capacity`, total RAM, Android memory class, and app heap limit.
- Stores the hardware fingerprint and selected tier in app SharedPreferences. The profile is reused on subsequent calls and recalculated only when the fingerprint changes.
- Classifies devices conservatively as LOW / MID / HIGH.
- Selects bounded still-photo worker counts (1 / up to 2 / up to 3), RAW merge workers, tile edge and JPEG-HDR working edge.
- Android's scheduler still chooses the actual physical core for each worker; Titan limits concurrency and priorities rather than forcing CPU affinity.

### 2. Live resource safeguards
- The saved device profile is not repeatedly benchmarked.
- Before a photo task, Titan checks current Java-heap headroom and Android thermal status and lowers worker concurrency when necessary.
- Tile size is reduced for the current capture when heap headroom is low.
- NAFNet is now eligible only on HIGH-tier devices and only when current thermal and heap headroom are acceptable.
- Person segmentation and the hair model are skipped on LOW-tier devices; lightweight face/label analysis and the existing non-AI GPU path remain available.
- CPU histogram work uses a lazily created, bounded pool instead of a fixed pool sized from `availableProcessors() - 1` for every device.

### 3. Window/backlight exposure handling
- Expanded histogram analysis with low/high percentiles and a conservative backlit-scene detector.
- Added a separate automatic backlight tone target. It activates only when deep shadows and a meaningful highlight tail coexist; ordinary bright scenes do not trigger it.
- The correction uses the existing GPU local-tone shader path, preserving the user's Smart Lighting OFF setting for ordinary scenes.
- JPEG HDR computes the same lightweight backlight statistics from its reference frame and applies a restrained adaptive toe/shoulder to the fused radiance before reference-anchored gain-map rendering.
- The correction does not invent clipped detail. Real window detail must come from a shorter-exposure frame in the existing bracket.

## Dependencies
No new heavyweight imaging dependency was added. Existing OpenGL ES photo processing, Camera2 RAW/JPEG capture, LiteRT, and ML Kit components are reused. NAFNet remains an optional high-tier-only pass.

## Validation performed
- Kotlin compiler checks passed for `TitanDeviceProfile` using Android API stubs.
- Kotlin compiler checks passed for the pure histogram/backlight analyzer and HDR fusion classes.
- Focused backlight logic checks passed for a synthetic window-like histogram and a normal bright scene.
- Full Android Gradle build and device testing were not run: this uploaded archive has no Gradle wrapper, and the environment has no installed Gradle executable or Android SDK. Therefore this ZIP is a source patch, not a verified APK.

## Important limitations
- GCam and Apple internal source code/models are proprietary; this patch implements lightweight, documented computational-photography principles rather than copying their private implementations.
- The current project does not contain a verified semantic sky/window segmentation model. This patch does not claim pixel-accurate sky masks; the backlight detector is histogram-based and local tone mapping uses the existing GPU base-luminance map.
- Actual device-specific speed, RAM peak, thermals, and image quality still require on-device profiling and sample-photo comparison, especially on Galaxy A06.
