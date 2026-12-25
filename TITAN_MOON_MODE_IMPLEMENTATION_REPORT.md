# Titan Optics — MOON mode implementation report

## Implemented in this source revision

- A dedicated Camera2 MOON capture flow, separate from the long-exposure Astro star stacker. The existing preview surface and preview transform are not changed by this mode implementation.
- The capture uses a three-frame sensor bracket: two short lunar exposures and one separately exposed ambient/environment frame. On manual-sensor cameras the lunar frames explicitly set `SENSOR_EXPOSURE_TIME` and `SENSOR_SENSITIVITY`; on other cameras they use AE compensation and a small centre `CONTROL_AE_REGIONS` rectangle.
- The centre sensor-metering rectangle follows the active zoom crop. The UI tells the user to keep the Moon near the centre; there is no automatic off-centre Moon detector yet.
- The ambient exposure is sampled before Moon spot metering and is not reduced to match the Moon. This is how the capture preserves sky/buildings while the short lunar frames protect the Moon. Camera2 exposure remains global for each frame, not independently adjustable per pixel.
- One optional high-resolution RAW_SENSOR reference is captured when the Camera2 stream combination is supported. The high tier may request up to 50 MP RAW; lower tiers limit RAW output for memory/storage safety. Auxiliary JPEG streams are capped at 25 MP (HIGH), 20 MP (MID), and 12 MP (LOW). Camera HAL stream-combination negotiation can reject RAW+JPEG; the code falls back to JPEG capture rather than failing the whole mode.
- The RAW reference is sampled sparsely in the sensor domain (not from the ISP JPEG). A high-percentile probe (including p99.8) catches small bright areas in the centre patch. If the reference indicates highlight clipping, only the subsequent lunar exposure(s) are shortened; the environment frame is unchanged.
- RAW DNG serialization runs on a separate executor so it does not block the JPEG burst. If RAW is slow, Moon continues in JPEG-only fallback. A pending RAW buffer prevents a new Moon burst until it is released.
- JPEG burst fusion is bounded by the remaining six-second end-to-end budget. The fusion uses the environment JPEG as its full-resolution reference and a reduced working raster for alignment/merge; if processing runs out of time or memory, the app publishes the environment JPEG instead of losing the photo.
- Exactly one final JPEG is published in `Pictures/TitanOptics/Moon`. Temporary source frames and the optional DNG probe are deleted after a successful JPEG save and RAW writer completion.
- The user-provided semi-transparent reference image is included byte-for-byte as an asset. It is not painted over the Moon or used for pixel registration because its phase, libration, orientation, projection, and crater-coordinate calibration are unknown.

## Important limitations — not claimed as complete

- The high-resolution RAW DNG is currently used for sensor highlight feedback and temporary source preservation only. It is **not** demosaiced and fused into the final JPEG. The final JPEG comes from the auxiliary JPEG bracket and is limited to the selected JPEG stream size (up to 25 MP on HIGH tier, less on lower tiers).
- There is no validated lunar-phase classifier or exact crater detector/registration model packaged yet. The supplied alpha image alone is not enough to infer exact crater coordinates across lunar phase, libration, rotation, and camera geometry. It is deliberately not overlaid, which avoids false craters, halos, ghost edges, wrong apparent phase, or changed Moon size.
- Aircraft, birds, and clouds are not yet identified by a dedicated semantic occlusion model. The JPEG fusion has only a conservative local-reference-edge heuristic; it can reduce some ghost-erasure cases but cannot guarantee preservation of every transient object.
- User must keep the Moon near the centre for reliable spot metering. An automatic detector that moves Camera2 AE regions to an off-centre lunar disc is not implemented.
- Daylight Moon capture uses the same short-Moon/ambient bracket and is designed not to force the surrounding daylight scene to the lunar exposure. It has not been physically validated in daylight.
- The six-second objective is best-effort, not a hardware-independent guarantee. Camera HAL stream setup, exposure/frame latency, high-resolution readout, fusion, storage, temperature, and available memory vary by device. The code records end-to-end elapsed time and falls back to the ambient JPEG when it cannot finish fusion within the budget.

## Validation available in this environment

- Source ZIP integrity checked after packaging.
- Six isolated Kotlin test cases passed for the exposure planner and RAW sensor highlight probe, including a small bright patch and non-zero ByteBuffer position.
- Earlier isolated transient-edge fusion smoke test passed; the fusion heuristic has not changed in this revision.
- XML resources parsed successfully in the prior validation pass; the added Moon icon is a valid XML drawable.
- Kotlin parser smoke-check on Android-dependent files produced no syntax diagnostics, but could not type-check them because Android/AndroidX/Gradle dependencies are absent from this environment.
- Full Android Gradle build/APK, complete JUnit suite, Camera2 stream-combination validation, and physical Galaxy S25 / Galaxy A06 tests were not run because this environment has no Gradle installation, Gradle wrapper, Android SDK, or connected device.

## Camera2 design note

`SENSOR_EXPOSURE_TIME` and `SENSOR_SENSITIVITY` are sensor-wide settings for each frame. They cannot give the lunar pixels one shutter/ISO and the buildings another shutter/ISO simultaneously within a single exposure. MOON therefore captures separate short lunar frames and a separate ambient frame using actual Camera2 sensor controls, then fuses the real captures. This is a sensor-level bracket, not just a software darkening filter.
