# Titan Optics v26.3.9 - audit of v26.3.8 and fixes

Version: build.gradle.kts still said 26.3.7 / code 36 although the UI report was 26.3.8. Set to 26.3.9 / code 38 so the build matches this source.

## Verified here (host only)
- Native C++ (g++): Astro suite and HDR suite pass. Resource audit: every R.id / R.drawable used in Kotlin exists; all 27+ XML files parse; Kotlin braces balance.
- NOT done: Gradle/Android build, APK, any device run. There is no gradlew in the archive.

## Defects found and fixed
1. **RAW bracket merge (hdr_merge.cpp)** - reference frame was chosen by "sharpness" of the radiance-normalised proxy, which picks the darkest frame (its noise is multiplied by the normalisation). The reference sample then entered with weight 1 whatever its noise, and alternates were clamped to 0.5x-2x. Measured on a physical 5-frame bracket (0.25x..4x, shot+read noise, clipping): shadow relative error^2 1.98 - worse than the middle frame alone (1.05); highlights 0.0102. Fix: reference = frame closest to the anchor exposure; inverse-variance weights evaluated at one common radiance estimate (no self-weighting bias); fade weights out before clipping (clipping censors noisy samples and biases the mean low). After: shadow 0.118, mid 0.0036, highlights 0.0029. New regression test `testPhysicalBracket` fails on the old code (3 failures) and passes now.
2. **RTL mirroring** - `supportsRtl=true` and no layout direction: on an Arabic phone the whole camera UI mirrored (earlier screenshot: zoom row "PRO 10 5 3 2 x1", mode pill "Photo Video More"). Root layout and code-built sheets are now `ltr`, like the iPhone Camera.
3. **Zoom row** - removed the pill container, selected level is a dark translucent circle with yellow text, unselected numbers white with a soft shadow (iOS style).
4. **"Camera session could not be configured"** - after a failed configuration the engine only retried sessions on the same device. It now closes the device, waits for onClosed and reopens (3 attempts, 0.3 / 1.2 / 2.7 s) before showing the error; the counter resets after any successful session. Needs a device run to confirm.

## Already correct in 26.3.8
Shutter no longer cancels HDR (toast instead); the generic AI pass (NAFNet) is no longer run on HDR output.

## HDR time (host measurement, 1 core Xeon, 12 MP)
5 frames: align 0.34 s + merge 1.10 s + render 1.02 s = 2.4 s single thread; 3 frames 1.8 s. A Cortex-A55/A75 phone is several times slower and also pays RAW capture, writing 5 x 24 MB files, JPEG encode and EXIF: expect roughly 8-20 s, not 4 s. Only `TitanHdrPerf` / `TitanHdrRaw` logs from the phone can confirm it.

## Not changed / limits
- JPEG HDR (front camera, or when no RAW size <= 16.5 MP matches) still lifts shadows from the noisy reference; RAW path is the quality route.
- No lens-shading correction in the RAW render (corner vignette/colour shading can show).
- Astro: still 12 x 1 s; Pixel-style 15 x 16 s with a stillness check was not implemented in this round.
