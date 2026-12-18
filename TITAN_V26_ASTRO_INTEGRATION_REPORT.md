# Titan Optics v26 — Astro engine integration

## Included in this source revision

- Added an **ASTRO** tile with a dedicated star/moon icon to Titan's existing **More** mode sheet. No SARI Activity, layout, gallery, settings screen, or app navigation was copied.
- Added Camera2 RAW_SENSOR capability discovery. The Astro entry is enabled only when the rear camera advertises RAW_SENSOR output and manual sensor controls, and the Titan native stacker is loadable.
- Added a sequential RAW capture path. It receives one RAW frame at a time to limit peak RAM, writes each capture as a DNG original, and writes a black-level-corrected linear F32 mosaic for the stacker. The default sequence is 12 frames at a camera-clamped 1-second exposure and ISO 1200; manual values are clamped to the camera's reported ranges.
- Added an automatic stack step after the capture sequence completes. It uses the native star detection, registration, stacking, quality, memory-budget, and export pipeline.
- Added an in-preview top banner for RAW capture and tile-by-tile stacking progress.
- Publishes DNG originals and the rendered PNG result to `Pictures/TitanOptics/Astro`. The lossless linear F32 master and intermediate files remain in Titan's private app storage.
- Updated sigma-rejection iteration so a candidate rejection pass that would leave fewer than three valid samples is not committed.
- FITS export metadata identifies the origin as `TITAN OPTICS ASTRO`.

## Hardware and safety gates

- RAW capture is not emulated from JPEG. If a camera does not expose RAW_SENSOR, Astro is disabled.
- Astro also requires manual ISO and shutter support. If the camera lacks either, Titan reports that it cannot run this RAW sequence.
- Before capture, Titan checks the native memory plan and available storage for the selected RAW size. If the set does not fit the safe budget, capture does not start.
- The RAW size is selected from the camera's advertised RAW_SENSOR sizes; the largest size that passes the native memory and storage checks is used.
- Normal Photo and Video capture paths remain JPEG/video and are not routed through Astro.

## Validation completed in this environment

- Native C++ core built successfully with CMake/Ninja.
- Native CTest suite passed: 1/1 tests.
- Native CTest suite passed again under AddressSanitizer and UndefinedBehaviorSanitizer: 1/1 tests.
- JNI translation unit compiled against the available JDK JNI headers and a minimal Android log header stub, checking the renamed Titan JNI symbols and C++ syntax.
- AndroidManifest.xml and the new Astro vector drawable parsed as valid XML.

## Not verified here

- An Android APK build and Kotlin/Android API compilation could not be run in this environment: there is no Gradle executable or Gradle wrapper in the supplied Titan source, and no Android SDK/NDK or `android.jar` is installed.
- Camera2 RAW session configuration, DNG delivery, real sensor timing, and image quality still require installation and testing on a RAW-capable physical device. Some phones, including budget models, do not expose RAW_SENSOR at all; the runtime gate intentionally prevents a false claim of support.
- The stack task runs on Titan's background executor while the app process remains alive. It is not yet a WorkManager/foreground-service job guaranteed to resume after Android kills the app process.
