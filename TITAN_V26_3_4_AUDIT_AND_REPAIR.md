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

## Second round (preview, AI, RAW burst HDR)
| Problem | Source / function | Evidence | Root cause | Repair |
|---|---|---|---|---|
| Preview sideways (screenshot) | MainActivity.configureTransform + previewRotation; Selection.previewTransform | Default path is TextureView (gpuPreview=false). Matrix rotated the content by `sensorOrientation - display*sign` (270 on front) | Camera2 already delivers TextureView content rotated to the natural display orientation; rotating again by the sensor angle gave a sideways, mis-cropped image. V26.1 changed this formula without a device check | New `Selection.textureViewContentTransform`: undo stretch, centre-crop, front mirror, display-rotation correction only. Tap-to-focus keeps the sensor-geometry mapping (unchanged, still correct). Numerically verified + 2 new unit tests (not run: no Gradle). **Needs device confirmation**; GPU preview path unchanged and unverified |
| AI gives no visible improvement | Prefs.smartLighting getter hard-coded OFF; GlPhotoProcessor tone | `level == OFF` produced `ToneParams(0,0,1,0)`: no tonal change, only mild denoise/detail | The lighting stage never ran | Gentle statistics-driven tone (MEDIUM target) when the AI photo pass runs; logged |
| NAFNet silently skipped | NafNetGpuDenoiser.hasDeviceBudget | Gate needed memoryClass>=256, heap>=256 MB, 6 cores and returned false with no log | Typical 3-4 GB phones failed with no diagnostic | Gate relaxed (192/192 MB/4 cores/64 MB free) and every skip logs the actual values. Also only runs when median luma < 105 (dark scenes) by design; per-photo cost on an 8 MP image is high (~170 tiles) - unmeasured |
| HDR slow / no better than stock | HdrPipeline (JPEG bracket) | 5 JPEGs fused at 1280-1600 px, output = one ISP JPEG + upsampled gain map | No multi-frame detail/noise gain at full resolution | **New RAW burst HDR** (below); JPEG bracket kept as automatic fallback |

### RAW burst HDR (new)
- Native `titan_astro/hdr/hdr_merge.cpp`: Bayer half-res luma pyramid, reference = sharpest frame, 3-level tile block matching (16 px tiles, 32 sensor px), per-colour-plane merge with Camera2 noise-profile weighting (signal-dependent variance, 3x3-averaged disagreement), saturation exclusion, Malvar-He-Cutler demosaic, WB from neutral colour point, DNG forward-matrix colour, smooth shadow-lift gain map, mild S-curve, clamped unsharp.
- Kotlin: `hdr/HdrRawFrameWriter`, `HdrRawPipeline`, `HdrRawNative`; `CameraEngine.captureHdrRaw` (6 frames, shutter <= 1/30 s, -0.5 EV with digital gain compensation, continuous AF); UI falls back to JPEG HDR on any failure.
- Host tests (g++, passed): alignment recovers all 6 known shifts; noise MSE improves 6.95 dB with 6 frames (ideal 7.8); moving block does not ghost (merged error below reference error); render lifts a dark region (mean 68 vs bright 199); gray ramp stays neutral; single frame rejected. Timings on a 384x288 synthetic: align 10 ms, merge 9 ms, render 10 ms - **not representative of a phone at 12 MP**.
- Limitations: integer (2 sensor px) alignment, no sub-pixel/rotation/perspective; tile edges have no overlapped windows; RAW sizes above 16.5 MP are not used (falls back to JPEG HDR); single forward matrix (no illuminant interpolation); JNI/Kotlin/engine code is **uncompiled and untested on a device**; no real-sensor image quality was evaluated.

## Modified files
- app/src/main/java/com/titan/optics/CameraEngine.kt
- app/src/main/java/com/titan/optics/MainActivity.kt
- app/src/main/java/com/titan/optics/GlRenderer.kt
- app/src/main/java/com/titan/optics/astro/AstroStackCoordinator.kt
- app/src/main/java/com/titan/optics/Selection.kt, GlPhotoProcessor.kt, ai/NafNetGpuDenoiser.kt
- app/src/main/java/com/titan/optics/hdr/HdrRawNative.kt, HdrRawFrameWriter.kt, HdrRawPipeline.kt (new)
- app/src/main/cpp/titan_astro/hdr/hdr_merge.h, hdr_merge.cpp, hdr_jni.cpp, tests/test_hdr.cpp (new), CMakeLists.txt
- app/src/test/java/com/titan/optics/SelectionTest.kt (2 new tests)
- app/build.gradle.kts (version 26.3.4 / 33)
- this report

## Not done (honest limitations)
1. RAW burst HDR exists now but is only host-tested in C++ (see above); the Android integration is uncompiled.
2. NAFNet on Galaxy A06, hair/face/segmentation model execution, and video encoder/FPS diagnostics were not investigated in depth; no claim is made about them.
3. No video FPS measurements, memory or thermal measurements, and no new unit tests were produced.
4. Front/rear mirror and the GPU preview path orientation are unverified on a device.

## Third round: iPhone-style UI redesign (source-only, not built, not seen on a device)
Reference: the red-marked control at the top-left of the supplied iPhone screenshot is the resolution selector, so it is now the first control in the top bar.

| Item | Change | Connected to |
|---|---|---|
| Top bar | Resolution pill (left) -> Smart Focus -> Flash, Timer, Ratio, Filters, **Settings gear (right end, round button)**; translucent dark rounded controls | `res_btn`, `focus_mode_btn`, `flash_btn`, `timer_btn`, `ratio_btn`, `filter_btn`, `settings_btn` keep their ids and click handlers |
| Settings gear | Moved to the end of the bar, 40 dp round button | Still starts the real `SettingsActivity` (existing handler untouched) |
| Resolution selector | In Video mode the pill shows "label . fps v" and opens an iOS-style bottom sheet (slide-up, dim, rounded, scrollable, max 55% of screen height). Groups by category (HD+, Full HD, Full HD+, 2K, QHD, 2.5K, 3K, UHD 4K, DCI 4K), shows exact WxH and one chip per supported frame rate. Sizes at or below 720p are excluded. Header shows Front/Rear camera. H.264 / H.265 switch appears only if an HEVC encoder exists | Built from `videoOptions` (Camera2 sizes + concurrent-stream ceiling + EncoderCaps + real-recording probe), `fpsOptionsFor`, `pickFps`, `videoFallbacksFor`, `toggleHevc`; applies `applyPreviewLayout/applySettings/updateTopBar`, writes `prefs.videoFps`. Options are rebuilt on camera switch and codec change by the existing code. If nothing above 720p validates, the sheet says so instead of inventing modes |
| Photo mode pill | Unchanged behaviour: cycles real megapixel options | `cycleResolution` |
| Bottom row | Gallery thumbnail moved to the left (circular), camera flip to the right in a round translucent button, shutter centred; pause button still replaces the thumbnail while recording | `thumb -> openLatest`, `flip_btn`, `shutter` unchanged |
| Settings screen | Cards restyled (14 dp radius, iOS grouped fill); section titles renamed: Camera controls & Pro tools, Photo - HDR & processing, AI & Smart Focus, Video - stabilization, Video - quality & GPU, Video - codec, App - diagnostics. All switch/segment bindings untouched | `Prefs` |
| Pro mode | Not changed (layout, rulers and engine integration preserved); only the shared chip/button styling changed | existing |
| Insets | Root layout keeps `fitsSystemWindows=true`, so the toolbar and bottom controls stay inside the status/navigation bars; the bottom sheet is a dialog window docked above the system bars | not verified with gesture vs 3-button navigation |

New unit test: `SelectionTest.resolutionSheetExcludes720pAndBelowAndCategorisesSizes` (the category rules were re-checked in a separate script, but the Gradle test itself has not been run).

Not done / honest limits: no Gradle build, no unit-test run, no screenshots, no device or insets testing. Astro/Storage settings sections do not exist in the current settings screen, so none were invented. The "camera tools" grid/sheet from the reference (flash, timer, exposure, aspect ...) and the translucent over-preview toolbar were not recreated; the existing top-bar buttons keep their direct actions. Flash and timer remain text buttons, not icons. The visual match to the reference is partial and unverified until it is built and viewed on a phone.

## Fourth round: camera tools button and bottom-row layout (applied to Titan-Optics-latest.zip)
Your latest zip is identical to the previous delivery (v26.3.4), so these changes were made on top of it.
- **Bottom row now follows the reference:** Smart Focus "f" round button | shutter | **camera tools "..." button**; below it gallery thumbnail (circle) | Photo/Video/More pill | camera flip. During recording the pause button takes the tools slot; the single-camera case keeps the row symmetric.
- **Camera tools sheet** (tap "..."): 3-column iOS-style grid, translucent dark sheet, handle bar, live values, yellow when active. Tiles and what they call: Flash -> `cycleFlash`, Timer -> `cycleTimer`, Exposure -> inline slider using `setEv`, Aspect -> `toggleRatio`, HDR -> `toggleHdr` (dimmed with a reason when unsupported or in video), Filters -> `showFilterDialog`, Grid -> `toggleGrid`, Smart Focus -> `toggleSmartFocus`, OIS / EIS -> `toggleOis` / `toggleEis` (only if the camera has them), Pro -> `enterPro` (dimmed unless `proAvailable`). Unavailable tools show a short explanation instead of doing nothing.
- Mode selector restyled: yellow text on a soft translucent pill. Six new vector icons (flash, timer, exposure, aspect, grid, tools).
- Unchanged: camera engines, capture, recording, Pro panel, settings preferences, native code.

**Not verified:** nothing here was compiled, run or seen on a screen (no Android SDK in this environment). The most likely first-build issues are Kotlin type or import errors in `showCameraTools` / `showVideoSelector`; please send the compiler output if any appear. Insets are handled by the root layout's `fitsSystemWindows` and docked dialog windows; gesture versus three-button navigation has not been tried.
