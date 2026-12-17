# Titan Optics AI imaging pipeline

## Automatic flow
1. Capture the image through Camera2 and preserve its original JPEG.
2. Decode a bounded working copy only after checking dimensions and heap budget.
3. Run a small, offline ML Kit analysis proxy:
   - accurate face detection;
   - bundled default image labels (global labels);
   - single-image person segmentation on higher-resource devices only.
4. Use the AI hints as conservative controls, not as synthetic replacement pixels:
   - protect face texture against excessive denoising;
   - slightly lift detected face/person shadows;
   - adjust denoise/detail strengths from the global scene class.
5. Run full-resolution spatial processing on OpenGL ES: edge-aware bilateral smoothing, gradient-gated detail recovery and Smart Lighting.
6. Save the result. Any optional-stage failure returns the original capture.

## Video rule
The video pipeline is intentionally spatial-only. It never stores or samples a previous frame and does not perform temporal denoising, optical flow, motion-compensated fusion, interpolation or frame blending. ML Kit image analysis is not invoked in the video path.

## Device adaptation
- Face detection and global image labels are available as bundled models.
- Person segmentation is gated by heap and CPU characteristics; it is skipped on lower-resource phones.
- Histogram work uses at most four CPU workers and reserves one logical CPU where possible.
- Video spatial effects are reduced or disabled when frame processing time or Android thermal status exceeds the budget.
- Large/unsupported or memory-heavy photos are retained unprocessed rather than risking a lost capture.

## Scope honesty
The package includes offline AI scene understanding, not neural image restoration. It does not ship NAFNet, a neural super-resolution model, a neural deblurring model, or a neural low-light enhancement model. Those require compatible trained model weights, preprocessing/postprocessing, device validation and licensing review; merely adding a LiteRT dependency without the matching validated model would not make them functional.
