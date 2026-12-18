# Titan Optics v26 — AI imaging and rendering pipeline

## What v26 changes

- Corrects EV100 calculation: ISO compensation is subtracted, so increasing ISO for a dim scene lowers EV100 instead of incorrectly making the scene appear brighter. Invalid camera metadata is ignored.
- Camera2 ISP processing is used only when the required tone-map/color-matrix modes are advertised; the GPU pass skips an operation already applied by ISP to avoid double grading.
- Still photographs combine the luminance histogram with camera exposure metadata. Soft face/person masks estimate subject brightness independently of the whole-frame average and drive a bounded shadow lift.
- Face Landmarker now supplies dense facial landmarks. A small relative facial-surface depth guide is interpolated from landmark Z values and used only inside the face mask for restrained cheek/nose/jaw contour lighting.
- The video renderer now uses the stored EV100 value in its tone curve. Its former synchronous `glReadPixels` readback of the 64x48 base image has been removed from the per-frame path.
- Camera2 face metadata can provide the video face rectangle and optional eye/mouth anchor points. The shared preview/encoder shader applies feathered, spatial face-aware chroma cleanup and subtle facial contour lighting. Fallback face anchors are used when the HAL supplies only a rectangle.
- Preview and GPU encoder continue to use the same shader. Video filtering remains spatial-only and samples the current frame; it does not keep previous frames.

## Still-photo path

1. Camera2 captures JPEG. The original bytes remain the fallback if an optional stage fails.
2. A 256px long-edge proxy supplies a global luminance histogram.
3. The Face Landmarker, ML Kit fallback, six-class selfie segmenter and dedicated hair segmenter run on scaled still-image analysis inputs. They produce soft face, hair and person masks.
4. MediaPipe landmark Z values are rasterized into a 128x96 *relative facial-surface guide*. It is not a whole-scene depth map and is not metric distance.
5. Subject luminance is measured under the face/person masks. Bounded face and person shadow gains adapt to their own brightness rather than blindly lifting the entire image.
6. NAFNet-SIDD can remove noise on dark stills when its LiteRT/GPU, memory and thermal checks pass. It is a denoiser, not a super-resolution or general relighting model.
7. Full-resolution OpenGL ES processing performs edge-aware spatial denoising, restrained detail recovery, global tone mapping, subject-aware shadow lift, and face-surface contour lighting.
8. Output is PNG. The original JPEG remains the fallback if decoding, memory or GPU processing fails. PNG preserves processed pixels; it cannot recreate sensor detail that was never captured.

## Video path

- Camera2 exposure metadata drives Strong Auto through EV100; the value is actually consumed by the video shader in v26.
- Camera2 HAL face bounds and (when available) left-eye, right-eye and mouth positions drive a feathered face region and approximate facial planes on the optional GPU preview/encoder path. The GPU path is now actually wired to the existing setting; it remains opt-in by default because direct TextureView is the safer startup path.
- Each frame is processed independently with the existing OpenGL ES pass. Spatial edge-aware denoising and detail recovery remain available and are not disabled.
- There is no NAFNet, no still-photo ML segmentation, no full-scene depth inference, no temporal denoising, no frame blending, no optical flow, no interpolation and no motion-compensated fusion in video.
- The 64x48 GPU base luminance texture remains available to the shader, but the CPU readback was removed from the per-frame path to avoid a synchronous GPU/CPU stall.
- Effects are still bounded by the frame/thermal budget. When Camera2 does not deliver face metadata, the face-specific video effect is disabled safely.

## Important depth limitation

The user-supplied `model.tflite` is the six-class selfie segmentation model, not a depth estimator. The current v26 facial depth guide comes from Face Landmarker Z values and applies to facial surface geometry only. There is still no general object/background depth model in the package.

A separately exported Depth Anything V2 Small LiteRT model was identified, but it is not included or activated: the available LiteRT runtime in this project is 2.3.0, while the candidate model's published Android example targets the newer CompiledModel API. The model uses a fixed 1x3x518x686 input and produces relative (not metric) depth; it needs a compatible runtime/graph validation and Galaxy A06 performance test before it is safe to integrate. Do not interpret the face guide as whole-scene depth.

## Existing model assets

- `face_landmarker.task` — supplied MediaPipe Face Landmarker bundle.
- `selfie_multiclass_256.tflite` — supplied six-class segmentation model.
- `hair_segmenter.tflite` — dedicated hair segmentation model.
- `nafnet_sidd_width32_fp16.tflite` — still-photo denoising model.

Models initialize lazily. Optional AI failures should not prevent the original photo from being saved.

## Validation status

- Source-level checks and standalone Kotlin tests for EV100 and tone-target behavior were run.
- Archive integrity and model asset presence/hashes are checked at packaging time.
- Full Android compilation, APK generation, MediaPipe/LiteRT delegate execution, shader compilation on device, camera orientation calibration, thermal tests and Galaxy A06 runtime tests remain unverified because this environment has no Android SDK, Gradle executable/wrapper, emulator or attached phone.
