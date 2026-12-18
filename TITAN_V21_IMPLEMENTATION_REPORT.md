# Titan Optics v21 — autofocus stability and model asset readiness

## Autofocus corrections
- Tap-to-focus now has a bounded 3-second hold. The app explicitly sends `CONTROL_AF_TRIGGER_CANCEL` at the end of the hold and resumes continuous autofocus; this avoids leaving a continuous-video AF lens locked after a tap.
- Manual lens-distance override is not applied while recording. Video keeps the camera HAL's continuous-video AF mode when available.
- Face metering uses a nearest-face preference with size hysteresis, a larger movement deadband, lower metering weight, and an 850 ms update interval to reduce focus-region churn and visible hunting.
- User tap focus has priority over automatic face metering until the hold expires.

## Model assets identified
- Hair: Google MediaPipe Hair Segmenter, Apache-2.0, 781,618 bytes, SHA-256 `2628cf3ce5f695f604cbea2841e00befcaa3624bf80caf3664bef2656d59bf84`.
- Scene: PIDNet-S Cityscapes LiteRT, MIT, about 30.6 MB, SHA-256 `9f11e66b223eefb9a35ca70bf1451b6a0104623e4c178e422f7cf3eb72eace26`. It predicts building, vegetation, sky, person, and road-scene classes. Vegetation is not tree-only.
- The execution environment could not resolve external model hosts (DNS failure), so these two binary weights could not be downloaded or bundled. They are documented with exact URLs and checksums in `MODEL_ASSETS_REQUIRED.md`. No placeholder weights were added.

## Not claimed complete
- Strand-level hair segmentation is not active until `hair_segmenter.tflite` is present and integrated.
- Independent sky/building/vegetation masks are not active until `pidnet_s.tflite` is present and integrated.
- PIDNet Cityscapes is road-scene oriented; a broader ADE20K-class model would be needed for robust segmentation in arbitrary scenes.
- This revision does not claim Sony-like PDAF/subject recognition where the phone sensor/HAL does not expose it. Camera2 continuous-video AF remains hardware-driven.

## Validation
- Reviewed the Camera2 focus request path and updated AF cancellation/face-region control.
- Project XML parse and source-level checks performed.
- Full Android Gradle build and physical-device tests were unavailable because this environment has no Android SDK or Gradle executable.
