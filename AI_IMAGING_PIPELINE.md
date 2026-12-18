# Titan Optics v24 AI imaging pipeline

## Still-photo flow
1. Camera2 captures a JPEG and keeps that original as the fallback if optional processing fails.
2. Dimensions and available heap are checked before processing. A small analysis proxy is decoded once; full-resolution pixels are decoded from JPEG in bounded overlapping tiles. The final output bitmap is still full-size, so the processor skips enhancement when the heap budget is unsafe.
3. Bundled ML Kit models run locally on a scaled proxy: optional face boxes, global image labels, and person foreground segmentation when device resources allow.
4. A soft face mask protects detected face regions. A conservative hair-region prior is estimated around the upper and side face boundary and intersected with the foreground mask. This is not strand-level hair segmentation.
5. Person/background masks and global scene labels (portrait, architecture, vegetation, sky, animal, landscape and general) guide conservative scene-aware treatment. The labeler classifies the image as a whole; it does not create independent pixel-accurate masks for every semantic class.
6. Dark still photos may use the bundled NAFNet-SIDD width32 LiteRT FP16 GPU model. The model works on independent overlapping 256x256 tiles and preserves more of the original pixel contribution in face/hair regions. It is optional and skips on unsupported GPU/runtime, memory/core budget failure or severe thermal pressure. There is no general CPU fallback.
7. Each tile is processed by a bounded OpenGL ES spatial pass using the full-frame exposure analysis and matching crops of the semantic masks. Tile cores are assembled into one output raster, with overlapping context to reduce seams.
8. The processed image is encoded as high-quality JPEG and saved as `image/jpeg`. If processing is unavailable or the memory guard rejects it, the original camera JPEG bytes are saved unchanged.

## NAFNet asset
The 62.45 MB FP16 model is bundled at `app/src/main/assets/nafnet_sidd_width32_fp16.tflite`. SHA-256: `f8fbaa422411683c53e802cf7cc7cf9be0a0de00886ad4af057232e26b172a0c`.

NAFNet-SIDD is an image-denoising model. It is not a super-resolution, deblurring or general low-light relighting model. No unvalidated SR/low-light weights are included. Additional models require task-specific validation, a compatible Android graph/delegate, licensing review and device benchmarks before inclusion.

## HDR stills
- The HDR button requests a three- or five-image JPEG burst from the actual camera exposure-compensation range and step, centred on zero EV. The reference image is selected from the zero-EV sample.
- Each frame's measured exposure time and ISO are used for exposure normalization.
- Registration estimates translation and then a bounded similarity transform for small in-plane rotation and uniform scale. It is not a projective homography, dense optical flow, rolling-shutter correction or depth/parallax solution.
- Fusion uses exposure-aware weights, per-pixel radiance consensus and conservative outlier rejection. Very fast movement, parallax or low-texture areas may still produce ghosting or fall back towards the reference image.
- The working raster is 1280px on its long edge by default, or 1600px only with clear heap headroom. The gain map is then applied to the full-resolution zero-EV reference JPEG in strips. Thus the output remains full resolution, but the full high-frequency detail of every source frame is not fused at native sensor resolution.
- This is a computational JPEG burst, not proprietary Google HDR+ and not RAW Bayer fusion. RAW is not required for the normal output path.

## Still-photo execution order
1. Camera2 autofocus, exposure and white balance settle before capture.
2. Optional exposure-bracket frames are registered and fused by the HDR pipeline.
3. A scaled still-image proxy is analyzed: face detection, global labels, person segmentation, and the dedicated hair matte run as independent tasks where available.
4. The resulting soft masks guide NAFNet denoising, which is optional and only enabled under its GPU/runtime/memory/thermal checks.
5. The full-resolution spatial GL pass performs restrained detail recovery, local lighting and colour grading.
6. The final still is encoded as high-quality JPEG. JPEG is the consistent output for normal and HDR captures.

## Video rule
The video path is spatial-only. Each optional denoise/detail sample comes from the current frame; the renderer does not retain or blend prior image frames. There is no temporal denoising, optical flow, motion-compensated fusion, interpolation or frame blending. Smart Lighting derives its tone target from the current frame's base luminance sample. NAFNet and ML Kit still-photo analysis are not in the video path.

## Device adaptation
- Face, hair-region prior and scene analysis work on a small proxy, not the full-resolution raster.
- Person/background segmentation and NAFNet are gated by memory/CPU/resource checks; NAFNet is additionally GPU-only and skips under severe thermal pressure.
- Histogram work uses a bounded CPU pool (up to four workers, reserving one logical CPU where possible).
- Video spatial effects reduce or stop when frame time or Android thermal status exceeds the budget. Strong Auto uses the ISO-100-normalized scene EV (`log2(N²/t) - log2(ISO/100)`) so high ISO does not make a dark scene appear brighter than it is.
- Large/unsupported or memory-heavy optional photo processing falls back to the original capture rather than risking a lost photo.

## Current professional controls
- Pro mode exposes the camera-supported ISO, shutter time, EV compensation, manual focus and AWB preset modes.
- Optional live Pro overlays provide a preview-derived histogram, coarse highlight warning and edge-based focus-peaking guide. These are estimates from a tiny rendered preview sample, not calibrated raw-sensor scopes.
- Colour looks remain selectable from the built-in presets with adjustable strength.
- Kelvin white-balance tuning, explicit persistent AE/AF lock controls, calibrated raw scopes, dedicated semantic masks for sky/foliage/buildings, and validated low-light/SR models are not part of v20.
