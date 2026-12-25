# Titan Optics v26.3.12 — Photo Lighting, Skin Detail, and MOON Repair

## Scope and preservation

This update changes the still-photo enhancement path and the dedicated MOON capture/measurement path only.

- The camera preview surface, preview transforms, preview aspect ratio, and preview mirroring code are unchanged.
- The video recording and video processing paths are unchanged.
- `HdrPipeline` and its existing fast HDR merge path are unchanged. The spatial analysis overload is used by `GlPhotoProcessor` only; preview and HDR still use the original histogram-only overload.
- No library version was changed.

## Photo lighting and backlight

`SmartLightingAnalyzer` now combines the existing 256-bin global histogram with an inexpensive 8x8 luminance-cell analysis on the already downsampled photo proxy. It can detect a bright window next to a dark room even when the clipped-pixel percentage is below the old global 1.2% trigger.

`GlPhotoProcessor` now uses the spatial statistics for the still-photo backlight tone target. In backlit scenes the black-point correction remains capped at 0.010 to avoid flattening or crushing room shadows, while local contrast rises gently with spatial range (0.15–0.19). Portrait and sky scenes keep more conservative haze/contrast settings. The spatial-only trigger is capped at 50% bright cells so a broadly bright portrait (bright wall/skin plus dark hair or clothing) is not mistaken for a localized window. Severe globally clipped scenes remain covered by the original histogram trigger.

This is still a statistics-guided local tone pass, not semantic window segmentation. It can balance available detail but cannot recreate pixels clipped in every source frame. It also cannot fully remove optical lens flare/veiling glare that originated inside the lens; it only applies restrained tonal/local-contrast treatment and avoids a strong global dehaze shift.

## People, skin, hair, and detail

- Portrait scene denoise is reduced to preserve pores, beard/stubble, brows, and fine hair.
- Luminance denoise is weaker than chroma denoise; face/hair mattes reduce both smoothing and detail suppression.
- Global dehaze/black-point shift is disabled for a detected portrait to reduce grey/green/washed skin shifts.
- NAFNet is skipped for a confidently classified portrait because the optional restoration model can soften skin texture and facial hair. Non-portrait high-resource scenes may still use it when the device/heap gate allows it.
- A detected person receives only a small shadow lift gated by local darkness; this is not a beauty/skin-whitening operation.

Face detection, hair matte and person segmentation remain optional/local and can fail or time out. The original JPEG is saved before enhancement, and enhancement failure leaves the safe original available. Skin hue/white balance is not hard-coded: the source images supplied in this review had no EXIF metadata, so a reliable per-lighting WB correction could not be derived from them.

## MOON: current improvements

- `MoonDiscDetector` is a lightweight classical-computer-vision candidate detector, not a trained lunar AI classifier. It searches both bright-on-dark and dark-on-bright circular candidates in a small JPEG proxy, so it can find a bright night candidate and a darker daytime candidate. Thresholds are now relative to scene median rather than a fixed 2.5/97.5-percentile rule, which helps when the Moon occupies a very small fraction of the frame.
- Its normalized ROI is mapped from the JPEG stream aspect ratio into the RAW stream aspect ratio before RAW samples are analysed. This prevents a 16:9 JPEG ROI from being blindly reused against a 4:3 RAW frame (or vice versa).
- RAW highlight feedback samples the detected region and can shorten only subsequent lunar frames. A separate environment frame retains its own exposure.
- Lunar reference/detail exposures are deliberately distinct and bounded (reference up to 500,000 ns; detail up to 325,000 ns, constrained by the camera's real exposure range). The environment shot keeps the measured ambient exposure.

Camera2 exposes one global sensor exposure per frame. The implementation therefore uses separate short Moon frames and an environment frame; it does not simultaneously set one exposure for Moon pixels and another for buildings in the same sensor exposure.

## MOON limitations — not claimed as complete

- The candidate detector is not a semantic Moon-vs-Sun/lamp classifier. A round bright light can still be a false candidate; low-contrast crescents and cloud-obscured Moons can be missed.
- There is no phase classifier, crater detector, calibrated lunar atlas registration, lunar-specific super-resolution model, or plane/bird/cloud occlusion segmentation in this update.
- The RAW DNG is captured as an optional reference and used for highlight feedback, but it is **not fused into the final JPEG**. The final MOON JPEG still comes from the JPEG exposure bracket and the existing bounded HDR pipeline. It must not be described as a 50MP RAW-derived final image.
- The 6-second figure is a target/budget with fallback, not a guarantee across camera HALs. If fusion does not finish in budget, the app keeps the environment reference JPEG.
- Aspect mapping assumes the JPEG and RAW outputs are centred crops of the same active array. Vendor-specific off-centre crops and unusual multi-camera pipelines require physical-device calibration.

## Build and dependency compatibility review

Pinned versions were retained:

- JDK 17
- Android Gradle Plugin 8.6.1
- Kotlin Gradle Plugin 2.4.21
- Gradle 8.14.4 in GitHub Actions
- compileSdk 35 / targetSdk 34
- NDK 27.2.12479018 / CMake 3.22.1
- LiteRT and LiteRT GPU 2.3.0 (matched pair)
- ML Kit face 16.1.7, image-labeling 17.0.9, object-detection 17.0.2, selfie segmentation 16.0.0-beta6
- MediaPipe tasks-vision 0.10.14

The declared KGP 2.4.21 supports Gradle 7.6.3–9.7.0 and AGP 8.5.2–9.3.1; AGP 8.6 requires Gradle 8.7 or newer; the selected Gradle 8.14.4 and JDK 17 satisfy those published constraints. AGP 8.6 supports compileSdk/API 35. This is a compatibility-matrix review, not proof of a successful build of this exact source revision.

GitHub Actions continues to install the same pinned JDK/SDK/NDK/CMake/Gradle toolchain and runs unit tests, assembles the debug APK, and verifies the APK. No dependency was upgraded speculatively.

## Validation completed in this environment

- ZIP integrity: passed for the supplied source archive; the updated archive is validated separately after packaging.
- Pure Kotlin smoke compilation and execution for `SmartLightingAnalyzer`, `MoonDiscDetector`, `MoonRawExposureAnalyzer`, and `MoonExposurePlanner`: passed using the available Kotlin 1.9.0 compiler.
- 36 pure JVM tests passed using Kotlin 1.9.0 and a minimal local JUnit-compatible runner (not the project's Gradle/JUnit runtime). They cover synthetic night-bright-disc, daytime-dark-disc, non-disc uniform scene, small daytime disc, oversized connected bright-region rejection, aspect-ratio ROI mapping, spatial backlight detection, broad-bright portrait false-positive rejection, RAW highlight feedback and distinct exposure-plan checks.
- The real supplied kitchen/selfie image files were decoded and passed through the actual `SmartLightingAnalyzer` implementation. The small-window kitchen frame was classified backlit with clipped fraction 0.0073 and a 0.069 shadow-lift target; the second kitchen frame was classified backlit; both the Titan and GCam selfies were not classified as window backlight after the broad-bright-scene guard was added.
- Native CMake build succeeded and CTest passed: 2/2 (`titan_astro_tests`, `titan_hdr_tests`). The native build emitted existing `-Wmisleading-indentation` warnings in Astro/HDR source; these did not fail the build.

## Not validated here

No Android SDK, Gradle executable/wrapper, physical camera, or ADB device was available. Therefore the complete Android Gradle unit-test task, APK build, S25/A06 hardware compatibility, actual camera metering-region behaviour, captured JPEG look, and the real 4–6 second timing target remain to be verified by GitHub Actions and device tests.
