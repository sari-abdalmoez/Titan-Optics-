# Titan Optics v26.3.7 — Adaptive RAW HDR and two-mode photo resolution

## Scope

This update is based on the supplied v26.3.6 source project. It modifies the existing camera implementation; it does not recreate the app. The preview layout and preview rendering path were intentionally left untouched.

## Implemented changes

### 1) Two truthful still-photo resolution modes

`Selection.photoOptions(...)` now exposes at most two camera-advertised JPEG sizes for the selected aspect ratio:

- Standard / pixel-combined output: the advertised stream closest to the common sensor combination ratios (4:1, 9:1 or 16:1), favouring 6–20 MP.
- Full resolution: the largest advertised JPEG output in the same aspect family.

Representative expected mappings when those streams are actually advertised by Camera2:

- 50 MP sensor: about 12.5 MP + 50 MP.
- 64 MP sensor: about 16 MP + 64 MP.
- 108 MP sensor: about 12 MP + 108 MP.

The selector never synthesizes a size. It also does not claim to force physical pixel binning: Android Camera2 has no generic binning-enable request key. The selected standard size is the HAL-advertised output commonly used for binned/combined readout. A device exposing only one stream correctly gets one option, not a fake second mode.

`CameraCapabilities` now records `SENSOR_INFO_PIXEL_ARRAY_SIZE`, and `MainActivity` builds the two options from the active camera's actual metadata. The existing resolution control cycles between the standard and full-size modes.

### 2) RAW HDR bracket for mid-range and budget devices

`RawHdrExposurePlanner` is a new pure Kotlin helper with tested exposure planning:

- 5-frame profile: -2, -1, 0, +1, +2 EV for devices with more memory headroom.
- 3-frame profile: -1.5, 0, +1.5 EV for more constrained devices.
- ISO is kept fixed across a burst; shutter time changes to create the bracket. This avoids changing ISO-dependent black-level/noise calibration while the native Bayer merger uses one calibration set.
- The centre exposure is moved within a safe range to preserve the metered exposure product while leaving headroom for both ends of the bracket.
- If the requested fixed-ISO bracket cannot fit the device's exposure/ISO range, RAW HDR declines safely and the existing JPEG bracket fallback is used.

The previous per-frame ISO adjustment was removed. The RAW writer now builds calibration for every captured frame and checks that black level, white level, WB gains, CCM and noise profile remain compatible with the reference calibration. If the HAL changes calibration materially during the burst, the RAW set is rejected instead of silently merging frames with inconsistent colour/noise references.

The RAW request locks AWB only when the camera advertises both AWB-lock support and AUTO AWB mode. The JPEG bracket likewise locks AWB when supported.

### 3) Adaptive fallback and processing cost

- JPEG HDR uses 3 bracket frames on app memory classes below 384 MB, and retains 5 on larger memory classes.
- JPEG working raster is adaptive: 1024 px for low-heap/low-headroom devices, 1280 px normally, and 1600 px only with substantial heap headroom. Full-resolution reference rendering remains the preferred output path.
- Alignment logs now record per-frame duration and estimated transform; overall decode/align/merge/render/encode/total durations are logged under `TitanHdrPerf`.
- Kotlin similarity alignment was narrowed from the previous 144 candidate transforms per frame to a 30-candidate bounded search after translation estimation.
- Native RAW HDR uses a maximum of 3 worker threads (2 on devices reporting at most 4 logical processors) to reduce little-core contention and thermal pressure.
- Native RAW input remains memory-mapped rather than copied into a second full in-memory frame vector.
- RAW pipeline logs bitmap allocation, native wall time, native alignment/merge/render times, JPEG encoding, EXIF work, output bytes and total time.

### 4) Preview preservation

`app/src/main/res/layout/activity_main.xml` is byte-identical to the supplied source (`SHA-256: 26d6442054b11cd005c7ccdffcbb251ba10021beb31e1ebb329aef7c3df9cf61`). No preview view dimensions, TextureView, transform, crop, rotation, or preview session code was changed in this update.

## Key files changed

- `app/build.gradle.kts` — versionName 26.3.7, versionCode 36.
- `app/src/main/java/com/titan/optics/Models.kt` — sensor pixel array and AWB-lock capability metadata.
- `app/src/main/java/com/titan/optics/CameraCapabilities.kt` — reads actual sensor pixel-array and AWB-lock capability.
- `app/src/main/java/com/titan/optics/Selection.kt` — two advertised photo resolution modes, same-aspect filtering, RAW/photo-size matching.
- `app/src/main/java/com/titan/optics/MainActivity.kt` — resolution selection, economy JPEG bracket and adaptive RAW frame count policy.
- `app/src/main/java/com/titan/optics/CameraEngine.kt` — fixed-ISO RAW bracket, AWB locking, per-frame calibration validation.
- `app/src/main/java/com/titan/optics/hdr/RawHdrExposurePlanner.kt` — new exposure planner.
- `app/src/main/java/com/titan/optics/hdr/HdrRawFrameWriter.kt` — strict sensor calibration and burst-calibration consistency checks.
- `app/src/main/java/com/titan/optics/hdr/HdrRawPipeline.kt` — adaptive worker count and detailed stage timing.
- `app/src/main/java/com/titan/optics/hdr/HdrPipeline.kt` — adaptive working raster and detailed JPEG HDR timings.
- `app/src/main/java/com/titan/optics/hdr/Align.kt` — reduced similarity-search candidate count.
- `app/src/main/cpp/titan_astro/hdr/hdr_merge.cpp` — global proxy displacement plus narrowed per-tile search, branch-and-bound SAD, and reusable render scratch buffers.
- `app/src/main/cpp/titan_astro/hdr/hdr_jni.cpp` — read-only memory-mapped RAW file inputs with exact size validation, avoiding a second full copy of every RAW frame in native heap memory.
- `app/src/test/java/com/titan/optics/SelectionTest.kt` — sensor-specific resolution selection tests.
- `app/src/test/java/com/titan/optics/hdr/RawHdrExposurePlannerTest.kt` — new exposure planner tests.

## Verification performed

- Clean host CMake/Ninja build of the native core: succeeded.
- CTest: 2/2 passed (`titan_astro_tests`, `titan_hdr_tests`).
- HDR synthetic test output: noise MSE improved from 1.026e-03 (reference frame) to 1.759e-04 (merged); reported alignment 2 ms, merge 9 ms at the small synthetic test dimensions. This is a host synthetic test, not a real phone performance result.
- Pure Kotlin RAW exposure planner harness: passed 3-frame, 5-frame, long-metering headroom and invalid-range fallback checks.
- Pure Kotlin selection harness: passed 50 MP -> 12.5 MP + 50 MP, 64 MP -> 16 MP + 64 MP, and 108 MP -> 12 MP + 108 MP representative mappings.
- XML parse: 27/27 files parsed successfully.
- ZIP integrity: verified after packaging.

## Not verified / limitations

- A full Android Gradle build was not run: the supplied project has no Gradle wrapper, and this environment has no configured Android SDK or installed Gradle executable.
- Android JNI compilation for `arm64-v8a` and `armeabi-v7a` was therefore not verified in this run; host CMake tests compile the native core, not Android's JNI shared-library target.
- No APK was produced.
- No physical Galaxy A06 or other phone was available for Camera2/RAW runtime, thermal, color-chart, or real-scene HDR tests.
- The 3–5 second Pixel research result is not promised here. The changes remove known avoidable work and adapt the burst/working size, but actual time must be measured on the target handset with `TitanHdrPerf` logs.
- Camera2 does not offer a generic force-binning control. The two modes depend on the JPEG output sizes the OEM HAL advertises.
- Full-resolution HDR on a high-megapixel sensor may still fall back to the JPEG path when no RAW stream safely matches the selected photo mode and the native RAW size ceiling.
