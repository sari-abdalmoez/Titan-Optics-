# Titan Optics v26.3.12 — HDR latency and reliability follow-up

## Changes in this follow-up
- Kept the interactive JPEG HDR bracket at three frames (short, zero-EV reference, long).
- Extended the end-to-end HDR budget from 5 seconds to a 6-second ceiling target, including capture time and the remaining processing budget.
- Added a catch-all processing failure path. Unexpected JPEG/EXIF/alignment/storage exceptions now attempt to save the zero-EV reference JPEG and notify the UI instead of silently ending the IO task.
- Optimized the three-valid-frame fusion path to use an allocation-free median-of-three rather than sorting a scratch array for every pixel.
- Preserved the existing full-resolution reference-image output with an edge-aware HDR gain map; the low-resolution fusion raster is not substituted as the normal output.
- Confirmed video recording attempts only the selected `cfg.video` size and reports unsupported camera/encoder combinations instead of silently downgrading to 1080p.

## Validation performed
- ZIP integrity check passed.
- Compiled `HdrFusion.kt` and `ColorMath.kt` with Kotlin/JVM using minimal stubs for Android-independent types.
- Executed a smoke test covering three-frame fusion and deadline cancellation; it passed.
- Static review confirms the HDR timeout and processing budget are both set to 6,000 ms.

## Not verified
- A complete Android Gradle build/APK was not run in this environment because Gradle and the Android SDK are not installed.
- No physical Galaxy A06 or other handset was available for timing, camera HAL, sensor-bracket, or image-quality tests.
- The uploaded comparison JPEGs contain no readable EXIF metadata. The orange/red cast in the ordinary photo cannot be safely attributed to AWB, ISP colour correction, or the app's grade from rendered JPEGs alone. No global colour cast correction was hard-coded because that could damage skin and other lighting conditions. A reliable fix needs matched original captures with EXIF (preferably RAW/DNG or Camera2 capture-result logs).
- A 6-second target is a deadline/fallback policy, not a universal hardware guarantee. Camera HAL latency, JPEG encoding, storage, and non-interruptible driver operations vary by device. If processing misses the deadline, the reference JPEG is the safety fallback rather than a falsely labelled HDR image.

## Preserved paths
- Camera preview surfaces, transforms, rotation, and aspect-ratio handling were not modified.
- Video frame processing and encoder configuration were not modified; only the existing exact-selected-resolution behavior was reviewed.
