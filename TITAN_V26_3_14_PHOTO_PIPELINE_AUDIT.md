# Titan Optics v26.3.14 - normal-photo pipeline audit and first repairs

Not built and not run on a device (no Android SDK, no phone, no GCam here). Static checks (brace balance, R.id / R.drawable) are clean; the orientation formula was checked against the documented Android formula for all 32 sensor/facing/device combinations. Nothing below claims parity with GCam; no side-by-side measurement was possible.

## Normal photo pipeline (as found in v26.3.13)
1. Camera2 still request: noise reduction HIGH_QUALITY, **edge mode OFF** (preference list started with OFF), JPEG quality 95, AE/AWB auto. -> ISP JPEG.
2. Original JPEG saved, then **every photo** went through GlPhotoProcessor: decode to ARGB bitmap, ML Kit face + labelling + selfie segmentation + hair segmenter, optional NAFNet (dark scenes), GL shader pass in tiles (chroma/luma denoise, tone gain from a 64x48 base, dehaze, face/person lift, detail), read back, **re-encode JPEG 94**, only the orientation EXIF tag copied, second file saved, original deleted.
3. Consequences: one extra generation of JPEG loss and lost EXIF on every photo; seconds of processing even for well-exposed scenes; no processing stage was able to add real information, because the ISP edge enhancement had been switched off at capture.

## Root causes found (with evidence)
| Symptom | Cause | Evidence |
|---|---|---|
| Rear (and front) landscape photos upside down | `Selection.mediaOrientation` used back = sensor - device, front = sensor + device; the documented formula is the opposite (back = sensor + device, front = sensor - device) | Android `Camera.Parameters.setRotation` / `SENSOR_ORIENTATION` docs; unit tests had encoded the wrong sign. Portrait (device 0) is unaffected, landscape is 180 degrees off - matches the upside-down landscape photo |
| Softer, less detailed JPEG than the stock camera | Edge mode preference list for stills began with EDGE_MODE_OFF | `Selection.pickMode` returns the first supported entry; Titan then had no sharpening anywhere (the shader detail term is limited to +-0.014 luma) |
| Slow processing, extra noise/halo risk on good photos | The full AI + shader + re-encode pass ran for every photo | Code path above |
| Missing EXIF (time, camera, ISO, GPS) on processed photos | Only orientation was copied | `copyOrientation` |

## Changes
- Orientation formula corrected, unit tests rewritten (SelectionTest).
- Stills use EDGE_MODE_HIGH_QUALITY (then FAST, then OFF).
- **Do-no-harm rule**: after the cheap luminance statistics, a well-exposed scene (median luma >= 90 and not backlit) keeps the ISP JPEG untouched - no decode of tiles, no AI, no re-encode, no second file. Dark scenes and backlit scenes are still enhanced.
- Re-encoded photos: JPEG 95 (was 94) and capture metadata (date, make/model, exposure, ISO, focal length, flash, GPS) is copied back.
- Removed the wide local-contrast term I added in 26.3.13 (it used the 64x48 base as a local mean).
- `TitanPhotoPerf` log lines: skipped (with the statistics) or enhanced (size, total ms, in/out KB).

## Findings I could not confirm
- **Selfie halo and noisy/cyan selfie (your two Titan selfies)**: I simulated the shader's tone-gain math on a dark head against a bright wall; it produces under 2% brightening next to the head, so it is not the source of the white outline. The outline, the noise and the colour shift match the JPEG-bracket HDR path (gain map upsampled from a 1600 px fusion, shadows lifted up to 6x from a noisy reference). v26.3.12 stopped using that path on the front camera unless RAW HDR is possible; if these two photos came from that or an earlier build, they are already addressed. If they came from 26.3.13, send the `TitanPhotoPerf` / `TitanHdrRaw` log lines for them.
- **AI models**: LiteRT NAFNet is configured for the GPU accelerator only (no CPU fallback), so on a phone without a usable LiteRT GPU delegate it is skipped; I did not and cannot verify inference here. ML Kit models are fetched by Google Play services. No model was added.
- **White-balance cast on the selfie**: the ISP's AWB is used as-is; nothing in Titan's request overrides it.

## Follow-up in v26.3.15
- NAFNet keeps its existing weights. Its patch-composition buffers are reused instead of allocated for every inference, and the log now reports patch count and total model time for device benchmarking.
- The SplitterNet weights were not adopted: the upstream release is CC BY-NC-SA 4.0 and cannot be bundled in this commercial app without separate permission.
- When front-camera RAW HDR is unavailable, manual HDR still intentionally falls back to a single full-resolution image; the UI warns that HDR was not used rather than generating the lower-quality JPEG bracket.

## Not done (needs a phone, GCam and the same scene)
The side-by-side benchmark (SSIM/PSNR/LPIPS/MTF/Delta E), real timing of every stage on a Galaxy A06, build logs and ABI testing, face-aware noise reduction improvements beyond the existing shader, and any claim about matching GCam.

Version 26.3.13 -> 26.3.14 (code 43).
