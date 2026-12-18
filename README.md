# Titan Optics v24 source

Android Camera2 application source, with optional local LiteRT/ML Kit image processing.

## Open and build

1. Extract the ZIP.
2. Open the extracted folder in Android Studio (recent stable version).
3. Allow Android Studio to sync the Gradle project and install the requested Android SDK/platform/build tools.
4. Build the `app` debug variant and install it on an Android 11+ device.

This source package does not include a Gradle wrapper. Android Studio therefore needs to use an installed compatible Gradle distribution when syncing.

## Bundled model

`app/src/main/assets/nafnet_sidd_width32_fp16.tflite` is the supplied NAFNet-SIDD-width32 FP16 LiteRT model. It is an optional GPU-only still-image denoiser. It does not provide super-resolution, semantic scene masks, or video enhancement.

## Device requirements and fallbacks

- Camera2 features are enabled only where the camera HAL reports support.
- NAFNet skips devices that do not meet its memory/core/thermal budget or cannot create the LiteRT GPU runtime.
- ML Kit face detection, image labeling and person segmentation run locally; optional failures do not block saving the original JPEG.
- Video enhancements are spatial-only per frame. No temporal frame fusion is implemented.

See `TITAN_V20_IMPLEMENTATION_REPORT.md` for scope, validation and limitations.


## v24 repair

Version 24 restores JPEG photo output, uses overlapped tile-based still-photo processing with an original-JPEG fallback, limits concurrent still capture work, corrects camera orientation metadata and ISO-normalized EV, separates still-photo errors from preview errors, and wires the opt-in OpenGL preview/encoder switch to its guarded fallback. See `TITAN_V24_REPAIR_REPORT.md` for limitations and validation status.
