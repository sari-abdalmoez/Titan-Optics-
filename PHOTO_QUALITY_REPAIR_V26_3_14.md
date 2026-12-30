# Titan Optics v26.3.14 — Photo quality repair

## Scope

This patch changes only the still-photo enhancement path, JPEG HDR tone/gain handling, the default NAFNet preference, and HDR regression tests. It does not modify `GlRenderer`, camera preview surfaces/transforms, video capture/processing, or camera lifecycle code.

## Changes

- Reduced still-photo chroma denoise tuning from the former 0.16–0.54 range to approximately 0.03–0.12, with scene-specific lower strengths for architecture, vegetation, portraits and animals.
- Capped the GPU chroma blend at 0.18 and reduced the luminance-detail residual cap. The pass remains chroma-only; it does not blur luminance edges.
- Reduced global black-point/dehaze strength and disabled the dehaze correction when Smart Lighting is OFF.
- Fixed the photo path so Smart Lighting OFF is actually respected; it no longer silently substitutes MEDIUM.
- NAFNet is now disabled by default for new installs and, when explicitly enabled, is gated to very dark scenes (median luma below 48) to avoid routine texture softening.
- Added a low-resolution flat-region chroma-noise estimate. Well-exposed clean images remain untouched, while visibly chroma-noisy images can receive a restrained chroma-only pass even when their median brightness is high.
- Increased final still-photo JPEG encoding quality from 95 to 97.
- Reduced HDR shadow-toe lift and bounded per-channel gain in near-black pixels to reduce grey shadow veil and coloured blotches.
- Added HDR regression tests for restrained shadow lift and bounded gain.

## Validation performed

- Source archive ZIP integrity passed before extraction.
- Host-side Kotlin smoke test compiled and ran `ColorMath.kt` + `HdrFusion.kt`; it passed tone monotonicity, midtone preservation, highlight shoulder, bounded gain and finite-fusion checks.
- Sample-image proxy measurements were inspected for the five supplied JPEGs. The portrait sample `1000072081.jpg` showed higher flat-region chroma residual than `1000072084.jpg`, supporting the added noise gate. This is a heuristic and not a perceptual-quality proof.
- No Android Gradle build was possible in this environment: the source archive has no Gradle wrapper, and this runtime has no Gradle installation or Android SDK. No physical Galaxy A06 or other Android device is attached. The full Android test suite and runtime photo output remain unverified.

## Known limitations

- This patch does not implement optical-flow/local deformation alignment for HDR. The existing similarity alignment still cannot fully solve parallax, rolling shutter or independently moving objects.
- The JPEG HDR path still operates on ISP-processed JPEG frames; it is not equivalent to a true linear RAW merge.
- The chroma-noise detector is a conservative heuristic and may miss luminance noise. It may also trigger on some naturally textured colour patterns; the applied cleanup strength is deliberately low.
- The patch does not claim that the 6-second HDR target or A06 performance has been verified.
