# Titan Optics v25 — Face and semantic segmentation integration

## Integrated assets

- `app/src/main/assets/face_landmarker.task`
  - Supplied MediaPipe Face Landmarker task bundle.
  - SHA-256: `64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff`
  - Loaded lazily through MediaPipe Tasks Vision 0.10.14 in IMAGE mode.
  - Produces normalized facial landmarks and face bounds for the still-photo face protection mask.
  - ML Kit face detection remains a fallback if the task cannot initialize or inference fails.

- `app/src/main/assets/selfie_multiclass_256.tflite`
  - Supplied model renamed from `model.tflite` after metadata inspection.
  - SHA-256: `c6748b1253a99067ef71f7e26ca71096cd449baefa8f101900ea23016507e0e0`
  - Model metadata identifies a MediaPipe ImageSegmenter model with labels: `background`, `hair`, `body-skin`, `face-skin`, `clothes`, `others`.
  - Used to build soft hair, face-skin, body-skin and foreground masks for still-photo processing.
  - The dedicated existing hair model remains preferred for the hair matte; the multiclass hair output is its fallback.
  - The geometric face mask from Face Landmarker is intersected with the model's face-skin confidence mask.

## Video integration

- Camera2 HAL face rectangles are read from `CaptureResult.STATISTICS_FACES` during recording.
- The selected face rectangle is normalized against the active crop and sent to `GlRenderer`.
- The shared preview/encoder shader uses the rectangle for restrained, spatial-only chroma cleanup inside the face region. Luminance and fine texture are retained.
- This avoids CPU frame copies and avoids running both segmentation networks on every video frame.
- The two uploaded MediaPipe models currently run on still-photo analysis; the video face region is supplied by Camera2 HAL metadata, not by per-frame Face Landmarker inference. If the camera HAL does not expose faces, the face-specific video pass is disabled safely.
- No temporal denoising, frame blending, optical flow, motion interpolation or previous-frame cache was added.

## Runtime and safety

- MediaPipe Tasks Vision dependency already exists at 0.10.14; no new network dependency was added.
- Model files are packaged uncompressed (`tflite`, `task`) and initialized lazily, not during camera startup.
- The original capture fallback remains available when optional AI fails.
- The face-aware video shader is only active on the existing GPU recording path. The direct Camera2/MediaRecorder fallback remains unchanged.

## Verification limits

- Asset hashes and task/model metadata were inspected.
- Source wiring and archive integrity were checked.
- This environment has no Android SDK, Gradle executable/wrapper or connected Galaxy A06, so Kotlin/Gradle compilation, APK creation, runtime inference, thermal testing and camera alignment have not been verified. Treat the face rectangle-to-texture mapping as requiring on-device validation before release.
