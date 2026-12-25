# Titan Optics — Moon mode implementation status

## Implemented in this source update

- Added a dedicated `MOON` entry to the More/camera-tools modes and a Moon-specific shutter path. It does not change the Photo, Video, HDR, Astro, or preview rendering paths.
- Moon capture uses the existing Camera2 RAW_SENSOR/DNG capture infrastructure, but requests a short exposure (nominal 4 ms, clamped to the camera's advertised exposure range) and derives ISO from the live AE exposure product, capped conservatively at ISO 800 where the sensor range permits.
- Captures a five-frame RAW burst sequentially, using the largest supported RAW stream size allowed by a conservative device-tier and free-storage budget (LOW 16MP cap, MID 32MP cap, HIGH uncapped).
- Adds `MoonFrameSelector`, which validates the saved linear RAW planes and selects the sharpest available frame using a sampled Laplacian-variance score. It does not invent or paint lunar surface detail.
- Publishes the selected untouched DNG to `Pictures/TitanOptics/Moon`. Failed gallery publication keeps the private capture files for recovery.
- Moon mode exits safely on camera switching or switching to another camera mode.

## Important limitations — not implemented yet

This is a safe first Moon capture workflow, **not the complete lunar fusion/AI system requested**.

- The current Camera2 capture API uses one RAW stream size for the whole burst. It does not yet capture one 50MP reference plus separate medium-resolution auxiliary frames.
- The five frames are inspected for sharpness; they are **not yet registered and stacked into one fused image**. The existing native Astro registration is star-feature based and is intentionally not reused for the Moon because that can fail on a close-up lunar disk.
- No lunar reference atlas/transparent feature maps, phase classifier, crater correspondence model, aircraft/bird/cloud occlusion segmentation, or lunar-specific super-resolution model has been added. No suitable verified model assets were included in the uploaded archive.
- The current short exposure is a conservative starting point. It needs device testing and potentially a live highlight-aware exposure controller before it can be considered optimal for all moon phases and atmospheric colours.

## Validation performed

- Uploaded ZIP integrity passed before extraction.
- `MoonFrameSelector.kt` compiled independently with Kotlin using a stub frame type.
- Source call paths and mode wiring were reviewed; Astro's native star stacker is not called from Moon mode.
- Full Android Gradle/APK build and physical-device tests were not run: this environment has no Gradle executable/wrapper or Android SDK. No claim of APK build success is made.

## Next engineering stage

Implement a lunar-specific registration/stacker (crater/limb features plus gyro-assisted translation/rotation), mixed-resolution capture sequencing with session reconfiguration, reference-map assets with provenance, and occlusion-aware fusion. Validate on real RAW bursts from each supported camera module before enabling the fused output by default.
