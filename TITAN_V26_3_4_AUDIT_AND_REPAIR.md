# Titan Optics v26.3.4 — audit and repair report

Version change: 26.3.3 (code 32) -> 26.3.4 (code 33), only so the changed build is distinguishable.

## What was and was not verified (read this first)
| Level | Result |
|---|---|
| Source inspection | Done for CameraEngine lifecycle, MainActivity lifecycle/Astro handler, AstroStackCoordinator, AstroRawFrameWriter, native stacker, GlRenderer frame loop, HDR pipeline entry points |
| Native C++ (g++ -std=c++17, host) | Baseline Astro test suite built and **passed** (registration, stacking, rejection, tiling/cancel, streaming IO, memory budget, quality, full-res export, tone). No native code was changed |
| Kotlin / Gradle / APK build | **NOT possible here**: no Android SDK, Gradle, kotlinc or network. Edited Kotlin was only checked for brace/paren balance. **It has not been compiled. No APK exists.** |
| Device tests (Galaxy A06, app switching, video FPS) | **NOT done.** Every fix below needs device validation |

## Root-cause table (proved from source)
| Problem | File / function | Evidence | Root cause | Repair |
|---|---|---|---|---|
| "Camera session could not be configured" after switching apps / returning | CameraEngine.closeCamera, start, openCamera | `device.close()` was fire-and-forget; no `onClosed` handler existed; `start()` re-opened immediately and re-used the same preview Surface | CameraDevice.close() is asynchronous. Re-opening and creating a session before `onClosed` can hit CAMERA_IN_USE or a Surface still connected to the old device | Track closing devices; `openCamera` waits for `onClosed` (poll 40 ms, 1.5 s cap, then proceeds with a warning) |
| Wrong camera after fast front/rear switch | CameraEngine.openCamera.onOpened | Only checked `device != null`, not which open request or camera id it belonged to | A late `onOpened` from the previous camera was accepted for the new request | `openToken` per request; `onOpened` rejects stale token or `info.id != camera.id` and closes it. `stop()` also invalidates pending opens |
| False "Camera could not start" overlay | onDisconnected / onError | Stale devices still called `listener.onCameraError` | Errors from retired devices reached the UI | Only the current device reports errors |
| No recovery from in-use at open | onError | Retry existed only for the thrown CameraAccessException, not for `onError(ERROR_CAMERA_IN_USE/MAX/DEVICE/SERVICE)` | The common provider-busy path went straight to the error screen | Bounded exponential retry (4) for those codes |
| Astro UI stuck on "stacking" | AstroStackCoordinator.stack | Worker body had no try/catch; any Throwable killed the thread and `onFinished` never ran; no timeout | No guaranteed completion state | Single-completion guard, catch Throwable, 20 min watchdog that cancels the native stacker, frame-plane validation, timing log |
| Astro leaves a folder of frames | MainActivity.onAstroCaptureFinished | Every frame was saved to the gallery as DNG before stacking | Unmerged frames were published by design | Frames stay private; only the final image is saved; temp frames deleted after a successful save; kept on failure |
| Astro merge | native stacking.cpp integratePixel/stackFrames | Reads all frames per tile, warps, weighted sigma/winsorized rejection, writes one plane | **Verified it merges** (baseline tests pass); not a collect-only stub | none |
| Astro focus | CameraEngine.captureNextAstroFrame | AF off, `LENS_FOCUS_DISTANCE=0f` on every frame (same value, no hunting) | Stability is by construction; whether 0f is true infinity on the A06 is **unverified** | Per-frame log of reported focus distance and lens state for a device log |
| Video: budget cuts denoise/sharpen needlessly | GlRenderer.drawFrame | `budget.onFrame` timed the whole frame including the blocking preview `eglSwapBuffers` | Vsync/consumer wait counted as GPU load, pushing FrameBudget toward scale 0/0.5 | Swap time is excluded from the budget input |
| Video: GL thread stalls, encoder draw delayed | GlRenderer.initGl | No `eglSwapInterval` call anywhere; encoder draw runs after the preview swap | Default interval 1 blocks the single GL thread before the encoder frame | `eglSwapInterval(display, 0)` |
| Video: per-frame GPU sync with Smart Lighting | GlRenderer.drawFrame | `glReadPixels` on every frame | Pipeline stall each frame | Histogram readback every 4th frame; base layer still drawn each frame |
| Encoder surface config | GlRenderer.initGl | EGL config lacked EGL_RECORDABLE_ANDROID | Some drivers need it for MediaCodec input surfaces | Request it first, fall back to plain config |
| HDR slow and no better than stock | HdrPipeline.process | 5 JPEG frames at EV -2..+2, fusion at 1280/1600 px, result = full-res single reference JPEG plus upsampled gain map | Full-resolution detail and noise come from one ISP-processed JPEG; multi-frame merge only at low resolution, on CPU in Kotlin | **NOT repaired** (see below) |

## Modified files
- app/src/main/java/com/titan/optics/CameraEngine.kt
- app/src/main/java/com/titan/optics/MainActivity.kt
- app/src/main/java/com/titan/optics/GlRenderer.kt
- app/src/main/java/com/titan/optics/astro/AstroStackCoordinator.kt
- app/build.gradle.kts (version 26.3.4 / 33)
- this report

## Not done (honest limitations)
1. **RAW burst HDR is not implemented.** It needs a native Bayer alignment/merge/demosaic/tone pipeline plus device tuning, and it cannot be compiled or measured in this environment. The existing native Astro library (tile warp, weighted merge, CFA export) is the natural base to extend, with a RAW capability check and the current JPEG path as fallback.
2. NAFNet on Galaxy A06, hair/face/segmentation model execution, and video encoder/FPS diagnostics were not investigated in depth; no claim is made about them.
3. No video FPS measurements, memory or thermal measurements, and no new unit tests were produced.
4. Orientation/preview-transform review was not completed.
