# Titan Optics v21 — Optional segmentation model assets

The v20 source already bundles NAFNet. Two additional model weights are required before strand-level hair matting and pixel-wise scene classes can run offline. They are intentionally not replaced with empty files or approximated models.

## 1) Hair matting

- Asset name: `hair_segmenter.tflite`
- Destination: `app/src/main/assets/hair_segmenter.tflite`
- Upstream: Google MediaPipe Hair Segmenter, Apache-2.0
- Size: 781,618 bytes (about 782 KB)
- SHA-256: `2628cf3ce5f695f604cbea2841e00befcaa3624bf80caf3664bef2656d59bf84`
- Direct download: https://storage.googleapis.com/mediapipe-models/image_segmenter/hair_segmenter/float32/latest/hair_segmenter.tflite
- Model card: https://huggingface.co/litert-community/MediaPipe-ImageSegmenter-Hair
- Input: 512x512x4 float32; MediaPipe ImageSegmenter supplies its task-specific prior channel.
- Output: two per-pixel confidence channels: background and hair.
- It is a hair-region matte, not a guaranteed physically accurate reconstruction of every individual strand in motion or occlusion.

## 2) Scene semantic segmentation

- Asset name: `pidnet_s.tflite`
- Destination: `app/src/main/assets/pidnet_s.tflite`
- Upstream conversion: PIDNet-S Cityscapes LiteRT, MIT
- Size: about 30.6 MB
- SHA-256: `9f11e66b223eefb9a35ca70bf1451b6a0104623e4c178e422f7cf3eb72eace26`
- Direct download: https://huggingface.co/litert-community/PIDNet-S-Cityscapes-LiteRT/resolve/main/pidnet_s.tflite
- Model card: https://huggingface.co/litert-community/PIDNet-S-Cityscapes-LiteRT
- Input: `[1,3,1024,1024]` NCHW RGB, ImageNet mean/std normalization.
- Output: `[1,19,128,128]` class logits. Cityscapes classes include building (2), vegetation (8), sky (10), person (11), and vehicles.
- Important limitation: class 8 is vegetation, not a tree-only class. The model is optimized for road/outdoor scenes, not general indoor or arbitrary landscape segmentation.

## Device policy

Both are optional still-photo analysis stages. They must be loaded lazily, gated by available memory/thermal state, and skipped safely when unsupported. They must not run in the camera startup path or on every video frame. A missing model must never prevent camera preview, capture, or saving the original JPEG.

## Source references

- MediaPipe Hair Segmenter model card and tensor details: https://huggingface.co/litert-community/MediaPipe-ImageSegmenter-Hair
- PIDNet-S model shape, classes, preprocessing and MIT license: https://huggingface.co/litert-community/PIDNet-S-Cityscapes-LiteRT
- Android Camera2 continuous-video AF semantics: https://developer.android.com/reference/android/hardware/camera2/CameraMetadata#CONTROL_AF_MODE_CONTINUOUS_VIDEO

## v25 camera-depth note

Titan Optics v25 logs Camera2 camera IDs, advertised `DEPTH_OUTPUT` capability, `DEPTH16` output sizes and logical-camera physical IDs under logcat tag `TitanDepthProbe`. This is capability discovery only. It does not yet capture/fuse DEPTH16 because stream-combination support and RGB/depth registration must be verified on the exact device. A secondary 2 MP rear module is not by itself proof that a registered DEPTH16 stream is exposed.

## v26 focus, portrait and depth status

- Smart Focus uses ML Kit's generic object detector in streaming mode, with one prominent object, not a custom universal object model. Touch AF works independently of semantic object recognition.
- The current Portrait mode uses person/face/hair masks on still photos only. It is a mild matte-based separation effect, not metric-depth bokeh.
- `DEPTH16` capability discovery exists, but no depth stream is synchronized/fused with RGB yet. No Depth Anything model is bundled.
- Face Landmarker 478-point geometry and a universal animal/object instance-segmentation model remain future assets/features; do not assume they are active in v26.
