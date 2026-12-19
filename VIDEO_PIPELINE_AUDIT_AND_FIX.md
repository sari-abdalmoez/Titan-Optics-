# Titan Optics 26.3.2 — Video pipeline audit and repair notes

## Scope and verification boundary

This update audits and changes the video selection, Camera2 session, MediaRecorder encoder, and OpenGL video path in the supplied v26.3 source. It does **not** claim a successful Android APK build or a physical-camera test: this environment has no Android SDK, `android.jar`, Gradle executable, or Gradle wrapper, and no Galaxy A06 is attached.

## Source findings

1. Video choices were inferred too heavily from individual stream capability metadata. A camera can advertise a preview size and a recorder size independently, yet the simultaneous Camera2 session is constrained by the slowest active stream and the available AE frame-rate range. A requested 30 fps is not proof of 30 delivered frames, particularly when the AE range permits a drop toward 15 fps in low light.
2. The prior mode probe checked the output dimensions but did not inspect encoded sample timestamps. A correctly sized MP4 can still contain irregular frame timing or a low effective frame rate.
3. The GL video path has two output targets (display and encoder). Its processing cost is paid for each target. The SurfaceTexture listener also posted another task to the same GL handler, allowing stale callbacks to queue behind rendering work.
4. The GL profile is spatial-only. It does not perform temporal denoising, optical flow, frame interpolation, or post-record NAFNet enhancement. With GPU disabled, video is the normal Camera2-to-MediaRecorder path; with GPU enabled, frames pass through the Titan shader before display/encoding.
5. The application previously defaulted toward a higher recording resolution rather than a broadly sustainable Full-HD mode. The previous bitrate floor also allocated disproportionately high bitrates to small resolutions.

## Changes in this source

- Default video selection now prefers 1920x1080, with a lower-resolution fallback when Full HD is unavailable.
- Video candidate checks combine preview and recorder frame-time limits and the actual encoder size/rate/bitrate capability.
- The AE target range prefers a fixed requested-rate range when the HAL advertises one. The rate is still a target, not a guarantee under every lighting/thermal condition.
- Camera2 session parameters receive the requested AE FPS range when the camera explicitly advertises that key as a supported session parameter; repeating requests still apply it.
- GPU input must be a same-aspect camera preview stream at least as large as the encoder output and fast enough for the requested rate. The GPU path will not enlarge a smaller camera frame to claim a higher-resolution output.
- The GL callback draws directly on its own handler instead of adding another queued task. Repeated/retrograde camera timestamps are ignored, shader locations are cached, optional base-layer readback is skipped when Smart Lighting is OFF, and neighbor-sample shader work is bypassed when denoise/sharpen are zero.
- FrameBudget is aware of the actual selected 24/30/60 fps target.
- Bitrate now scales by pixel count and frame rate, then is bounded and checked against the selected encoder's advertised bitrate range.
- The video mode probe records for four seconds, measures Camera2 sensor timestamps, reads MP4 sample timestamps with MediaExtractor, and rejects modes whose encoded cadence or maximum sample gap fails the target threshold.
- Runtime diagnostics report three separate stages where available: sensor cadence, TextureView preview cadence, and GL encoder-submission cadence. The direct MP4 probe additionally measures the encoded MP4 cadence.

## What the measurements mean

- Sensor cadence low: investigate camera AE range, stream combination, exposure time, thermal limits, and device HAL.
- Sensor cadence good but TextureView cadence low: investigate UI composition, TextureView scheduling, or GL preview rendering.
- Sensor and preview good but GL encoder-submission cadence low: the second GL output/render path is the bottleneck.
- Sensor good but MP4 sample cadence low in the direct probe: investigate MediaRecorder/codec/bitrate and muxed sample timing.

The direct Camera2+MediaRecorder size probe does **not** fully benchmark the separate GL-to-EGL-encoder path. GPU recording therefore still needs a real-device recording and the `TitanVideoPerf` GL encoder cadence log.

## Test results in this environment

- Kotlin pure-logic smoke harness: 11 checks passed (default size, combined stream fps ceiling, AE range selection, GPU source-size rule, target bitrate ordering/cap, and frame-budget behavior).
- Native Astro CMake build: completed.
- Native CTest: 1/1 passed.
- XML parse: 19/19 passed.
- Full Android Gradle build: not run; Gradle wrapper/executable and Android SDK/android.jar are not present.
- Camera2 / MediaRecorder / OpenGL runtime: not run on a physical phone.

## A06 verification procedure

Record 10–15 seconds at Full HD 30 fps, H.264, with GPU video OFF, first in bright light and then indoors. Repeat with GPU video ON. Capture logs:

```bash
adb logcat -c
# make the recording, then:
adb logcat -d -s TitanVideoPerf TitanVideo TitanVideoProbe TitanGL TitanPreview
```

Compare `capture cadence`, `TextureView preview cadence`, and `GL encoder cadence` records. If sensor frame duration approaches/exceeds 33.3 ms or the actual sensor cadence falls, the issue is upstream of rendering. If sensor cadence remains near 30 but preview cadence falls, the problem is the display/GL path. If both remain good but the final MP4 has irregular sample timestamps, inspect the encoder/muxer path. The phone's actual MP4 should also be inspected with `ffprobe` for `avg_frame_rate`, `r_frame_rate`, frame timestamps, and bitrate.

## Remaining work outside this video patch

This patch does not certify or fix the previously reported HDR RAW-burst pipeline, Astro stack completion/focus behavior, Camera2 resume recovery, or preview rotation/crop on the Galaxy A06. Those require separate end-to-end source-path repairs and physical-device evidence. Do not treat the successful pure-logic/native tests as proof that camera capture works on-device.
