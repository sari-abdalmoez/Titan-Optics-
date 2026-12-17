# Titan Optics AI imaging pipeline

## Still-photo flow
1. Capture with Camera2 and retain the original JPEG as the lossless fallback if an optional processing step fails.
2. Check dimensions and heap headroom before decoding a working bitmap.
3. Run bundled/local ML Kit analysis on a scaled proxy: face boxes, global scene labels, and single-image person foreground segmentation on sufficiently capable devices.
4. Build a soft face-protection mask and a conservative upper/side hair-region prior from face boxes. The hair prior is not a strand-accurate hair matte; it is combined with local image content and is only used to reduce over-smoothing.
5. Use person/background segmentation plus scene labels (portrait, architecture, vegetation, landscape, general) to guide restrained local treatment. This is foreground/background segmentation and scene classification, not full multi-class semantic segmentation of every object.
6. For dark still photos only, run the bundled NAFNet-SIDD width32 LiteRT GPU model when the device has sufficient memory/CPU/GPU support. It uses independent 256x256 spatial tiles with overlap blending and retains more of the captured pixels in face/hair regions. There is no CPU fallback for this GPU-specific graph.
6. Apply the existing full-resolution OpenGL ES spatial pass: edge-aware smoothing, gradient-gated local detail, Smart Lighting and the selected grade.
7. Save the processed image, or the original JPEG when any optional stage fails.

### NAFNet asset status
The 62.45 MB FP16 model is bundled at `app/src/main/assets/nafnet_sidd_width32_fp16.tflite`. Its SHA-256 was verified against the published file fingerprint: `f8fbaa422411683c53e802cf7cc7cf9be0a0de00886ad4af057232e26b172a0c`. The asset manifest records source, license, tensor contract and task. The app loads it locally; no runtime download is used.

NAFNet-SIDD is a denoising model, not a super-resolution, deblurring or general low-light relighting model. No unvalidated SR/low-light weights are included. A separate model should be selected only after verifying its actual task, Android graph compatibility, weight license, device performance and output quality.

## HDR stills
- The HDR button requests five JPEG stills using a constant zero-EV compensation, records each frame's measured exposure time and ISO, aligns frames at reduced working resolution, rejects inconsistent/moving samples, fuses radiance and applies an exposure-anchored tone map to the reference JPEG.
- This is a computational JPEG burst, not Google's proprietary HDR+ pipeline and not RAW Bayer fusion. Alignment is translation-based; large rotations, parallax and independently moving subjects remain limitations.
- RAW is not enabled by default. Raw sensor data is not inherently noisier; it simply exposes the sensor noise before the camera ISP's denoising. It can be used internally and exported as JPEG/HEIF, but requires more memory and device support.

## Video rule
The video path is spatial-only. It never stores or samples a previous frame and does not perform temporal denoising, optical flow, motion-compensated fusion, interpolation or frame blending. NAFNet and ML Kit still-photo analysis are not in the video path.

## Device adaptation
- Face, hair-region prior and scene analysis work on a small proxy, never the full-resolution raster.
- Person/background segmentation and NAFNet are gated by heap/CPU/resource checks; NAFNet is additionally GPU-only and skips on unsupported devices.
- Histogram work uses a bounded CPU pool (up to four workers, reserving one logical CPU where possible).
- Video spatial effects reduce or stop when frame time or Android thermal status exceeds the budget.
- Large/unsupported or memory-heavy photos are kept as the original rather than risking a lost capture.
