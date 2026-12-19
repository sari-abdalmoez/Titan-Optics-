# Titan Optics v26.2 — follow-up source repairs

## Source-confirmed causes addressed

1. **Astro shutter was routed to video.** `enterAstroMode()` previously set only `astroActive`; it left `settings.mode` as VIDEO. `onShutter()` routes VIDEO directly to `startRecording()` and only calls `captureStill()` in PHOTO. Thus Astro could show active while the shutter started an ordinary video. Astro entry now switches to PHOTO, clears manual Pro overrides, and reapplies the camera settings before capture.
2. **F added an optional YUV output to constrained video sessions.** `restartSession()` included `focusAnalysisReader.surface` alongside preview and recorder. The optional YUV analysis stream is now closed before a VIDEO session is configured. F in video retains Camera2 HAL face metadata and touch AF; the heavier object-inference stream is restricted to still-preview sessions.
3. **Filters were still active in the UI and pipeline.** The filter button and Cinematic tile are removed from the user-facing camera controls. Preferences now force `CinematicFilter.ORIGINAL` and zero filter strength so stale settings cannot re-enable a look.
4. **Smart Lighting defaulted to Strong Auto.** The preference getter/setter now enforce `SmartLighting.OFF`, and the Smart Lighting card is hidden. This prevents the requested feature from reactivating through an old saved preference.

## Important limits

- These are source-level changes. The Android/Kotlin build and on-device Camera2 behavior have not been verified in this environment.
- The video session change removes the optional AI YUV stream, but cannot guarantee every resolution/encoder combination will configure on the handset. The app's existing size/fps fallback still needs a real-device run and logcat capture.
- F OFF restores the normal Camera2 continuous AF path in source; it cannot create autofocus hardware on a fixed-focus front camera. Front-camera exposure/face brightness is a separate AE problem and is not claimed fixed by this patch.
- Astro still requires the camera to advertise RAW_SENSOR and manual ISO/shutter at runtime. This patch fixes the shutter routing; it does not make unsupported hardware expose RAW.
- The saved-video thumbnail problem still needs the actual MP4 to distinguish a poster-generation failure from an invalid or incomplete recording.

## Validation

- XML parse validation: pending in the packaged follow-up.
- Android APK build: not performed (no Android SDK/NDK + Gradle toolchain in this environment).
- Physical-device test: not performed.
