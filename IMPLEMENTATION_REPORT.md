# TitanOptics camera: implementation report

## Status

Source is complete for the first camera milestone. Device-specific camera behavior still requires a
physical device (see "Device test checklist"). Pure selection and filter logic is covered by JVM unit
tests.

## What is implemented

- Live preview on a TextureView, sized to the chosen ratio (4:3 or 16:9), transformed for sensor and
  display rotation, and mirrored for the front camera. The transform fills the preview without stretching
  the camera image or leaving letterbox bars.
- Rear and front cameras, with the switch button shown only when both exist.
- Photo capture (JPEG, quality 95, correct JPEG orientation) saved to DCIM/TitanOptics via MediaStore.
- Video recording with MediaRecorder on the Camera2 surface, with pause and resume where the device
  supports them. Audio is recorded when RECORD_AUDIO is granted. Files are saved to Movies/TitanOptics
  and are published only after the encoder finishes.
- Video resolution: the default is 2K (2560x1440) when the camera offers it. Otherwise the largest
  16:9 size not wider than 2K is used. Camera- and encoder-supported 4K/2K sizes are offered without
  requiring a previous recording probe; if recording fails at the selected size, the next smaller size
  is tried. Resolution and frame-rate options use a compact quick-selector.
- Frame rate: 24, 30 or 60 fps, offered only where the camera exposes a fixed AE range for it.
- Codec: H.264 by default; HEVC is offered only when a hardware HEVC encoder is listed.
- Zoom: a pill built from the camera's real zoom range (for example 0.6x ultra-wide when present,
  then 1x, 2x, 3x, 5x, 10x within range). Pinch also zooms.
- Tap to focus with a yellow reticle, mapped through the crop region and mirror correctly.
- Vertical drag adjusts exposure compensation, shown as an EV label.
- Flash cycles OFF, AUTO, ON and TORCH. Shown only when the camera has a flash.
- Timer: OFF, 3 s, 10 s. Tapping the shutter during a countdown cancels it.
- Photo resolution (megapixel options) and 4:3 / 16:9 toggle.
- Grid overlay (on by default), toggled in MORE.
- Thumbnail of the latest photo or video; tapping it opens the file in another app.
- Pro controls (ISO and shutter, logarithmic sliders) shown only when the camera reports manual sensor
  support. "Auto" returns to automatic exposure.
- Ten live cinematic color grades are available on cameras reporting manual post-processing support.
  Camera2 applies the color transform and tone curve to preview, still, and video capture requests.
- Video bitrate scales with resolution, up to 60 Mbps. Continuous video autofocus remains preferred;
  supported high-quality edge enhancement is requested to retain detail.
- Camera permission prompt, with a tap to request again.
- Lifecycle: the camera is closed on pause and reopened on resume. An in-progress recording is saved
  when the app goes to the background. The camera thread is shut down on destroy.

## Deliberately not included in this milestone

- PORTRAIT tab: needs depth or segmentation to be real. It is omitted rather than shown as a dead button.
- RAW/DNG capture and white balance controls are not started. OIS/EIS can be toggled when supported.
- Panorama, night mode, and the HDR and astro engines: not connected to this app yet.
- Gallery: the thumbnail opens the file in the system viewer. There is no in-app gallery.
- Portrait orientation is locked. Rotation handling is therefore simplified.

## Layout

The screen follows the reference layout: a settings and resolution top bar, a full-width preview with
grid, a zoom pill, a shutter row, and a MORE / VIDEO / PHOTO mode row. Video quality and frame rate
selectors use dark rounded panels with circular choices.

## Tests

- JVM unit tests (`SelectionTest`): video default, zoom pill, frame rate rules, photo options, preview
  aspect selection, cinematic presets, labels, and bitrate scaling. These run in CI with
  `:app:testDebugUnitTest`.

## Device test checklist (requires a physical phone)

1. Permission prompt appears on first launch; denial shows the prompt; granting starts the preview.
2. Preview is upright, fills the view without distortion or black bars, and the front preview is mirrored.
3. Photo: shutter saves a JPEG that opens in the gallery, in the right orientation.
4. Video: default is 2K if the phone lists 2560x1440; record, pause, resume and stop; the file plays.
5. 2K and 4K appear when supported by the camera and encoder; verify recording and fallback behavior.
6. Resolution and frame-rate chips update the displayed selection; only supported frame rates appear.
7. Zoom pill shows only the levels the camera supports; pinch matches the pill.
8. Tap to focus moves the reticle and the focus; drag changes EV.
9. Flash, timer, ratio and resolution each change the result.
10. Switch camera while idle; the button is hidden on single-camera devices.
11. Verify each cinematic filter on preview, saved photos, and recorded video where manual post-processing is supported.
12. Background during recording: the file is saved and playable; return resumes the preview.
13. Rotation is locked; the screen never recreates during use.
