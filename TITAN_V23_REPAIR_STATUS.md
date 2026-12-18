# Titan Optics v23 repair and integration status

## Verified source changes in v23
- Version code/name advanced to 23 / 23.0.
- Still-photo GPU output is encoded as PNG instead of JPEG.
- MediaStore now labels PNG data as `image/png` with a `.png` filename. JPEG fallback captures are decoded and re-encoded to PNG when memory permits; if conversion fails, the original JPEG is preserved so a capture is not lost.
- PNG orientation metadata is retained through the AndroidX ExifInterface path when supported by the platform/library.
- HDR output passes through the same final still-photo processing and PNG save path; if enhancement is unavailable, the saver converts its JPEG output to PNG when possible.

## Previously implemented in source
- Bundled `hair_segmenter.tflite` (MediaPipe Image Segmenter hair model).
- Added MediaPipe Tasks Vision 0.10.14.
- Added a single-image, on-device `HairSegmenter` wrapper using the model's metadata label map and confidence mask.
- Wired the hair confidence matte into the existing photo AI analysis. Existing face/person-based hair prior remains the fallback if model initialization or inference fails.
- Hair inference is limited to still-photo processing. No video segmentation, temporal smoothing, frame blending, or optical flow was added.
- Existing NAFNet, face detection, person segmentation and GL photo processing paths remain in place.

## Not integrated
- `pidnet_s.tflite` was inspected and its FlatBuffer strings include `min_runtime_version` = `2.9.0`, while this project currently pins LiteRT 2.3.0. Its input/output tensor contract and semantic class mapping have not been validated here. It is deliberately not copied into assets or wired blindly.
- Sky/vegetation/building masks are therefore not claimed as implemented.

## Verification limits
- The uploaded hair file has a valid `TFL3` header and MediaPipe metadata strings. Its SHA-256 is `2628cf3ce5f695f604cbea2841e00befcaa3624bf80caf3664bef2656d59bf84`.
- Source and archive integrity checks can be performed in this environment.
- The hair mask coordinate conversion is intentionally retained: the analyzer rotates its proxy upright, while the hair model maps raw-output mask coordinates back into that upright model input. Removing that rotation would misalign the hair mask.
- PIDNet-S remains excluded: its model declares a 2.9.0 minimum runtime while this project uses LiteRT 2.3.0, and its tensor/class contract is not validated.
- Gradle and Android SDK are not installed in this environment. No APK build, Kotlin compilation, runtime inference test, PNG orientation test on Android, device preview test, or camera autofocus test has been performed.
- The app must be Gradle-synced and built in Android Studio/CI before this source integration can be considered compile-verified.
