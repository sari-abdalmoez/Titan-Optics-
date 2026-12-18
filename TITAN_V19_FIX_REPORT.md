# Titan Optics v19 — Settings and Preview Repair

## Fixed
- Added explicit `layout_width` and `layout_height` to every `SettingsSection` TextView. This addresses the `InflateException` at `activity_settings.xml` line 46 and prevents the same failure at the other section headings.
- Changed `AspectFrameLayout` to consume the full height allocated by its parent. The preview stream ratio is now handled by the existing `TextureView` center-crop transform rather than measuring a small sensor-shaped rectangle.
- Kept the preview's original camera buffer selection and rotation/mirroring transform; only the display viewport sizing changed.
- Corrected the settings error fallback to display actual line breaks.

## Settings controls now persisted and connected
- Smart Lighting level (Off / Medium / Strong Auto).
- HDR burst enable/disable.
- GPU preview, GPU video, grid, OIS, EIS, HEVC (existing controls).
- Face and hair protection toggle.
- Person/background segmentation toggle (ML Kit selfie segmentation; not semantic per-class masks for sky/buildings/trees).
- NAFNet toggle (dark still photos only, GPU-only optional inference).
- Video quality profile.

AI settings are read when a still photo is processed. Disabling face-aware AI skips face detection and produces neutral face/hair masks. Disabling person segmentation skips the selfie segmentation task. Disabling NAFNet skips the neural denoiser. Optional AI failures continue to fall back to the regular photo path.

## Not claimed as fixed
- HDR alignment remains the current pipeline's limited alignment implementation; this revision does not add a validated affine/homography/optical-flow alignment system or robust motion segmentation. Ghost rejection in difficult fast-motion scenes remains a known limitation.
- Scene understanding is image labeling plus person/background segmentation, not independent pixel masks for sky, foliage, architecture, etc.
- Hair protection remains a soft region estimated around detected faces, not strand-level hair segmentation.
- Video processing remains spatial per-frame; no temporal fusion was added.

## Validation
- All Android XML resource files parse successfully with Python's XML parser.
- Settings control IDs were checked against their Kotlin bindings.
- The ZIP includes the supplied NAFNet weight asset.
- No Android SDK/Gradle installation was available in this environment; no APK build or physical-device test was possible. In particular, the preview sizing change needs verification on the user's phone and may crop more of the camera image to fill the tall viewport, by design.
