# Titan Optics — MOON mode implementation status (v26.3.12)

## Current implemented path

- A dedicated `MOON` entry and shutter path remain separate from Photo, Video, ordinary HDR, and Astro.
- The current capture flow requests a short JPEG exposure bracket (Moon reference, Moon detail, environment) and, when supported and allowed by the device/storage budget, one optional RAW_SENSOR reference on the first frame.
- A lightweight classical-vision candidate detector analyses a small JPEG proxy. It can identify compact bright-on-dark or dark-on-bright disc-like regions and returns a normalized ROI when confidence is sufficient. Oversized connected sky/cloud components are fully marked visited before rejection to prevent repeated flood-fills and pathological daytime processing time.
- The JPEG ROI is used for AE-region mapping and is converted between JPEG and RAW stream aspect ratios before sparse RAW highlight analysis.
- RAW feedback can adjust later Moon frames without changing the separate environment frame.
- The final output uses the existing bounded JPEG `HdrPipeline` and attempts to publish one JPEG within a six-second processing budget; if fusion cannot be completed, the environment JPEG is retained.

## Important limitations

- The disc detector is not a trained Moon classifier and does not distinguish Moon from Sun/lamp by semantic understanding. Small low-contrast crescents and cloud-obscured Moons can be missed.
- There is no phase recognition, crater detection/correspondence, reference-atlas registration, moon-specific multi-frame super-resolution, or occlusion model for aircraft, birds, or clouds.
- The RAW DNG is an optional captured reference for sparse exposure feedback; it is not currently merged into the final JPEG. The final JPEG is based on the JPEG bracket and the generic bounded HDR fusion path.
- One Camera2 exposure controls the full sensor frame. Moon and environment are handled as separate exposures, not independent pixel-wise sensor exposures in one frame.
- Six seconds is a target with a reference-JPEG fallback, not a guaranteed completion time on every camera HAL.

## Validation

- 36 pure JVM tests/smoke checks passed in a standalone Kotlin harness; these cover synthetic bright and dark disc candidates, uniform and oversized-scene rejection, small daytime discs, ROI aspect mapping, RAW highlight sampling, and exposure-plan distinctness. This is not a substitute for the Gradle test task or a physical camera test.
- The current environment does not include Android SDK/Gradle or a physical camera, so Android APK build and on-device Moon tests have not been completed.
