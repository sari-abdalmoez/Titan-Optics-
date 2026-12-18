# Titan Optics v24 — JPEG, capture stability, orientation and preview-path repair

This package is rebuilt from the only source archive available in the current workspace: `Titan-Optics-v23-source.zip`. It does not include changes from later v25/v26 archives because those files were not present to inspect or merge.

## Changes made

- Gallery photo output is JPEG again. `MediaStoreSaver.savePhoto()` writes a validated JPEG payload directly to `DCIM/TitanOptics`; it no longer decodes/re-encodes every capture as PNG.
- The still-photo GPU pipeline now decodes the source through `BitmapRegionDecoder` and processes 768px cores with 24px context overlap. It generates one low-resolution scene-analysis proxy for global exposure statistics and AI masks, crops the proxy masks per tile, and copies only each processed tile's core into the output raster.
- The processed photo is JPEG quality 94 and keeps the original EXIF orientation. If enhancement fails or the heap guard rejects the operation, the original camera JPEG is saved instead.
- Added conservative heap budgeting and bounded per-photo capture admission. A second still capture is rejected while the previous capture is processing; failed/timed-out capture paths release the gate. OOM while receiving the JPEG is caught and reported.
- Added a feathered, low-strength face shadow lift to the OpenGL preview/encoder shader using current Camera2 HAL face rectangles. This is per-current-frame metadata and does not use temporal denoising, frame blending or optical flow.
- Corrected EV100 normalization: `log2(N²/t) - log2(ISO/100)`. At a fixed aperture and shutter time, a higher ISO now reports a lower ISO-100 scene EV, allowing Strong Auto to recognize dim scenes and lift shadows more appropriately. The unit test was corrected to enforce the one-stop relationship.
- Corrected photo/video orientation-hint direction to match Android's front/back camera convention and the live preview rotation rules.
- Wired the existing optional GPU-preview path into `onSurfaceTextureAvailable`; previously the renderer factory existed but the startup path always constructed a direct `Surface`, so the saved GPU-preview preference did not activate the GL path. GPU remains opt-in; the first-frame watchdog falls back to direct TextureView on failure.
- Release the GL renderer after the camera session stops when the TextureView is destroyed.
- Added stale cleanup limited to Titan-owned `gl_`, `hdr_`, and `probe_` cache files older than six hours.
- Added a photo-specific error callback. Failed/still-busy photo requests no longer invoke the global camera-start error handler that sets `running=false` and covers a healthy preview.
- Changed the still-capture gate so the watchdog only releases a request that never delivered an image; it no longer clears the gate while a delivered photo is still being processed/saved.
- Increased Android versionCode/versionName to 24 / 24.0.

## Deliberately unchanged / limitations

- The existing standard MediaRecorder path still relies on the orientation metadata hint. The GPU encoder likewise retains its current unrotated-frame plus orientation-hint convention. No unverified rotation rewrite was made because the `video_1.mp4` binary was not present to inspect its encoded dimensions/rotation metadata.
- Face shadow lift is active only when the OpenGL preview/encoder path is active and the camera HAL supplies face rectangles. It is not an ML face segmentation or depth model.
- The `thumb` is intentionally a 52dp gallery shortcut. `openLatest()` delegates full-resolution display to an external viewer; this source does not contain an in-app full-screen photo viewer. The preview matrix continues to center-crop the selected camera stream to fill the viewport; orientation-change events now trigger a recalculation. If the reported half-screen issue persists, the original MP4 and a live-device preview recording are required to distinguish layout sizing from the device's actual output stream.
- `BitmapRegionDecoder` still assembles a full-size output bitmap before JPEG encoding. This substantially reduces simultaneous full-resolution working copies but does not make the output raster itself streaming. On unsafe heap budgets the processor falls back to the original JPEG.

## Validation

- Source inspection confirms JPEG-only file naming/MIME and no PNG conversion in `MediaStoreSaver`.
- Source inspection confirms the processing pipeline uses tile decode/render, overlapped borders, and JPEG quality 94 output.
- Source inspection confirms Camera2 face metadata is sent to the GL shader for local face shadow lift when GPU preview is enabled and the HAL reports faces.
- Source inspection confirms the standard recorder and JPEG capture now use the corrected sensor/device orientation formula.
- The pure EV100 calculation was checked against the ISO-100 normalization formula and the updated unit test relationship.
- ZIP integrity and structural source checks passed for the delivered archive.
- Android Gradle build, emulator test, and Galaxy A06 camera test were not run: this source tree has no Gradle wrapper and the environment has no Android SDK/Gradle installation. Actual encoded video dimensions/rotation and the precise crash stack still require the original MP4 and device `logcat`.
- Tile processing reduces simultaneous full-resolution working copies, but it is not a fully streaming encoder: one full-size output bitmap and the final JPEG byte array coexist temporarily. On memory pressure the enhancement is skipped and original JPEG is saved unchanged.
- The GPU face lift remains dependent on the optional GPU preview setting and Camera2 HAL face rectangles. It is not a full neural face relighting system or depth-aware relighting.
