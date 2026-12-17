# Titan Optics v14 — repair report

## Fixed from v13 source

1. Preview layout contract:
   - `activity_main.xml` used a plain `FrameLayout` for `preview_frame`.
   - `MainActivity` calls `setHeightPerWidth`, which belongs to `AspectFrameLayout`.
   - Replaced the XML preview container with `com.titan.optics.AspectFrameLayout` and changed the Kotlin field type to match.
   - This fixes the source-level mismatch and lets the preview container measure itself using the selected aspect ratio instead of occupying an incorrectly sized region.

2. Settings screen safety:
   - Wrapped settings-screen initialization in a guarded initializer.
   - If inflation or setup fails, the Activity shows a diagnostic screen rather than immediately closing.
   - Added logging around the settings launch action in MainActivity.

3. Automatic lighting:
   - New installs default Smart Lighting to Strong Auto instead of Off.
   - The existing GPU/ISP adaptive tone path is retained. Existing user preference values are respected.

4. Video:
   - Kept video processing spatial-only. No temporal frame history, optical flow, interpolation or frame blending was added.

## Verification

- Both XML layouts parse successfully.
- Manifest contains SettingsActivity.
- Preview XML and Kotlin types now match the custom AspectFrameLayout.
- Static checks passed for the repair conditions above.
- ZIP integrity checked after creation.

## Not verified

This environment has no Gradle executable, no Gradle Wrapper in the supplied project, and no Android SDK configured. Therefore an Android APK build, JVM test run, camera preview test, settings tap test, and device-specific exposure/quality test could not be performed here.

The attached photos indicate a dark/noisy low-light capture and a preview occupying a small area of the screen. The preview container mismatch is a concrete source defect. The actual sensor exposure, camera HAL behaviour, front/rear transform, and settings crash root cause still require testing on the target phone and its crash log.
