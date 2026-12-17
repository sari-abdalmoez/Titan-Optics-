# Titan Optics v15 — Five-frame computational burst

## Implemented in this source update
- Still-photo HDR now requests five frames at constant exposure compensation (0 EV), using the center frame as the geometric/color reference.
- This follows the key HDR+ burst principle: repeat a short, consistent exposure rather than using a wide exposure bracket. Measured exposure time × ISO is still recorded per frame and used to normalize small AE variations.
- The HDR fusion pipeline now accepts equal measured exposures; the previous minimum exposure-spread rejection was removed.
- Existing translation alignment and per-pixel robust consensus/ghost rejection remain enabled.
- The full-resolution reference JPEG remains the output base; the low-resolution fused result is applied as a gain map, preserving the reference resolution.
- Video processing remains independent and does not use temporal frame stacking.

## Important technical limits (not hidden)
- The current capture output is JPEG, not RAW Bayer. This is not a full Pixel HDR+ RAW pipeline.
- Alignment is translation-based at a bounded working resolution, not Google's proprietary FFT/Halide implementation. It does not yet provide sub-pixel/local optical-flow alignment.
- Five frames are requested through Camera2 captureBurst, but actual burst speed depends on the camera HAL, selected output size, JPEG pipeline, exposure time and device thermal/load state. No universal high-speed guarantee is possible.
- Ghost rejection is statistical and reduces double-image risk; it cannot guarantee perfect rejection for every moving subject.
- No NAFNet/MIRNet/Restormer model weights were fabricated or bundled. A real learned restoration model needs a compatible, licensed model file and device benchmarks before it can be safely enabled.

## Verification
- Source-level checks: five-frame request, center reference, equal-exposure acceptance, measured exposure metadata, ghost rejection enabled, no video temporal stacking.
- Android Gradle build and on-device camera tests were not run in this environment.
