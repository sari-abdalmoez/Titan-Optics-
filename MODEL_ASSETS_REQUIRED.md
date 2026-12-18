# Titan Optics v26 — model inventory and remaining assets

## Bundled and used

| Asset | Purpose | Active path |
|---|---|---|
| `face_landmarker.task` | Dense face landmarks and relative facial-surface Z | Still-photo analysis |
| `selfie_multiclass_256.tflite` | Hair, face-skin, body-skin, clothes, others and background masks | Still-photo analysis |
| `hair_segmenter.tflite` | Dedicated hair matte | Still-photo analysis |
| `nafnet_sidd_width32_fp16.tflite` | Image denoising | Optional dark still-photo path only |

## Still missing: full-scene depth

A general object/background depth model is not currently bundled. The supplied `model.tflite` is the six-class selfie segmentation model, not a depth estimator. Face Landmarker Z values only provide a relative facial-surface cue.

A candidate LiteRT export of Depth Anything V2 Small was inspected:

- Input: `[1,3,518,686]` normalized RGB NCHW.
- Output: `[1,518,686]` relative depth; not metric distance.
- Candidate size: about 27.7 MB for the dynamic INT8 weights / FP32 interface export.
- Its documented Android runtime path uses the newer `CompiledModel` API. Titan currently uses LiteRT 2.3.0 for its NAFNet path.

This model is not copied into the APK or activated until the runtime graph is validated, the NAFNet path remains compatible, and performance is measured on the target phone. Do not replace the existing LiteRT runtime or add an unverified binary just to claim depth support.

## Device policy

- Keep segmentation and NAFNet out of camera startup and out of the per-frame video path.
- Run optional still-image models lazily on scaled proxies and skip safely under memory or thermal pressure.
- Preserve the original camera capture whenever optional processing fails.
- Video processing remains spatial and current-frame-only. No temporal denoising, frame blending or optical flow.
