# Titan Optics v26.3.3 — Camera lifecycle/session recovery audit

## Evidence from the supplied screenshot

The screenshot confirms that the preview is black and Camera2 reports `Camera session could not be configured`. A second toast contains `reason 3`, but the screenshot does not establish whether that numeric reason came from `CameraAccessException` while opening/configuring the session or from another callback. `onConfigureFailed()` itself does not provide a numeric reason. A device log is required to identify the exact HAL failure.

## Source findings

1. `CameraEngine.start()` and `stop()` are serialized on the camera HandlerThread, but the previous implementation did not invalidate every late `CameraCaptureSession.StateCallback`. A callback from a retired session could still be accepted if the same `CameraDevice` instance remained active during a rapid mode/lifecycle transition.
2. `restartSession()` retried only when the optional Smart Focus YUV output was rejected. It did not try a lower camera-advertised JPEG output size when a vendor HAL rejected the preview + JPEG combination.
3. `openCamera()` immediately surfaced some transient camera-provider access failures. After switching to another camera app, a provider may take a short period to release the camera resource.
4. The screenshot does not prove that the app needs to be reinstalled because of persisted corruption. It does prove that the current camera session is not being configured and the app's user-facing diagnostic is insufficient.

## Changes in this source

- Added a monotonically increasing session generation. `onConfigured` and `onConfigureFailed` now ignore callbacks from retired sessions or a replaced preview surface.
- Added bounded, delayed `openCamera` retries for transient `CAMERA_IN_USE`, `MAX_CAMERAS_IN_USE`, and `CAMERA_ERROR` access failures, while the preview surface remains valid.
- Added diagnostic logging for the camera id, mode, output count, selected photo stream, Smart Focus output, recording/GPU state, Astro state, and CameraAccessException stack trace.
- If a still-photo session is rejected, the engine now retries with up to three smaller JPEG sizes advertised by that camera and close in aspect ratio. The user's selected size remains the requested setting; the smaller size is a session fallback only.
- Reset fallback state when a new camera start or photo configuration is applied.
- Version bumped to `26.3.3`, versionCode `32`.

## Validation performed

- Native Astro C++ CMake build: passed.
- Native Astro CTest: 1/1 passed.
- Kotlin source parser pass: no Kotlin syntax/`expecting` errors were reported. Full Kotlin/Android type compilation was not possible because Android SDK/Gradle wrapper are not present in this environment.
- ZIP integrity check: performed after packaging.

## Not claimed as fixed or device-verified

- No Galaxy A06 physical Camera2 test was available.
- The supplied screenshot alone cannot reveal the HAL's exact rejected output combination. The new `TitanCameraSession` and `TitanCameraLifecycle` logs are needed to distinguish stream-combination failure from provider/device failure.
- This patch specifically addresses camera session recovery and lifecycle handling. It does not claim to complete the RAW HDR+ pipeline, guarantee Astro's final single-image export, or prove video smoothness on the phone. Those require separate end-to-end image/video tests and device logs.
