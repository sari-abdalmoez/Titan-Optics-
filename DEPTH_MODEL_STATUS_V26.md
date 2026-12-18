# Depth model status — Titan Optics v26

- `model.tflite` supplied by the user is used as the six-class selfie segmentation asset (`selfie_multiclass_256.tflite`). It does not output depth.
- `face_landmarker.task` supplies per-landmark relative Z values. v26 rasterizes these to a facial-surface guide for portrait contour lighting.
- The facial guide is restricted to the face mask; it is not scene depth, absolute distance or reliable geometry for arbitrary objects.
- A LiteRT Depth Anything V2 Small export was inspected as a candidate. It expects `[1,3,518,686]` normalized RGB NCHW and returns `[1,518,686]` relative depth. It is a separate model asset and has not been added.
- The project currently depends on LiteRT 2.3.0 for its NAFNet path. The candidate export's documented Android execution path uses newer `CompiledModel` APIs. A blind runtime bump could break NAFNet or other delegate behavior, so full-scene depth is held back pending a compatibility build and target-device benchmark.
