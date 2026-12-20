# Titan Optics v26.3.5 — iPhone-inspired control-surface refinement

## Scope
This is a focused UI-surface update based on the supplied iPhone Camera references. It is not a camera-engine rewrite.

## Changes
- Refined the top control bar with a softer translucent dark surface and slightly more spacious height.
- Replaced the bottom black fade with a translucent glass-like gradient to better match the reference camera controls.
- Refined the mode selector, resolution chip, and round secondary buttons with subtle translucent fills and fine borders.
- Preserved all existing view IDs and their MainActivity bindings, so the existing camera actions and feature handlers remain connected.
- Updated app version to 26.3.5 / versionCode 34.

## Explicitly untouched
- `preview_frame` and every child within it, including `TextureView`, grid, focus overlays, scopes, status and capture overlays.
- `AspectFrameLayout`, preview size selection, camera transform, texture lifecycle, Camera2 session configuration, and preview rendering code.
- Photo, HDR, Astro, Video, Pro, AI, focus, and processing engines.

## Validation
- XML parsing and resource-reference checks were run on the changed layout/drawables.
- The original preview XML block was compared byte-for-byte with the uploaded project and is unchanged.
- No Gradle wrapper or configured Android SDK was present in this environment; Android compilation and device rendering were not run. This package must not be described as a verified APK build.
