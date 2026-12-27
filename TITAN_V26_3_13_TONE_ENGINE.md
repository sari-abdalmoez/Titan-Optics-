# Titan Optics v26.3.13 - local tone engine and a 10-second HDR budget

Not built and not run on a device (no Android SDK here). Verified on a host with g++: the native HDR suite (now 11 tests) and the Astro suite pass; Kotlin/XML only got static checks (brace balance, R.id / R.drawable, undefined constants, native call signatures). The JNI bridge was syntax-checked against a minimal stub jni.h only.

Version 26.3.12 -> 26.3.13 (code 42). Applies to the RAW HDR path (rear camera, or Auto HDR on a backlit scene). Normal single-JPEG photos, front-camera photos and the JPEG-bracket fallback are unchanged.

## 1. Local tone engine (hdr_merge.cpp)
One smooth gain field (in stops) multiplies R, G and B equally, so colour cannot shift; it is computed on a coarse grid (8 px cells, 16 px in the fast tier) and applied per pixel with joint-bilateral upsampling guided by the pixel's own luminance, so a window frame or a branch takes the gain of its own side of the edge (no halo).
- Base layer: guided filter (He et al.) on log-luminance. Wide surround: two box blurs.
- Shadows: partial lift toward a mid key (strength from the shadow-lift setting), capped at +1.6 stops (+2.1 for faces).
- Bright spots: a region more than 1.1 stops above its surround is pulled down toward ~1 stop above it (max -1.2 stops); overall very bright areas are compressed gently. Only high regions move; the rest of the frame is not touched.
- Sky: classical detector (no model): bright, smooth, blue or colourless cells connected to the scene's top edge (orientation-aware), refined with the guided filter. Sky keeps its brightness (no lift, only mild compression).
- People: face boxes already produced by the camera's face detector (no extra model, no extra cost) become soft face and body ellipses snapped to luminance edges; faces are lifted toward a skin-like level.
- Colour guard: if the whole frame is far from neutral (green or magenta), R/B (or G) are nudged by at most 25%.
- Noise follows the gain: chroma smoothing and a 3x3 luma smoothing strengthen where the gain is larger; sharpening is reduced there.

Measured on a synthetic scene (sky / dark wall / bright window / face in shadow / branches): sky 235 -> 224, wall 46 -> 80, window 249 -> 177 (still the brightest object), face 29 -> 72, wall beside the window 73 vs 79 far away (no halo), lifted wall chroma 6.0 (noise level). Gains stay inside -1.2 .. +2.1 stops.

## 2. Speed
- Demosaic reads a padded per-strip buffer; display curve, log2 and exp2 use lookup tables. 12 MP, 5 frames, one desktop core: render 2.8 s -> 1.9 s, total 3.1 s (3 frames: 2.5 s).
- HdrBudget plans every shot for <= 9 s: it picks 5 or 3 frames, the full or fast tier, and the worker threads (cores - 2, fewer if the phone is warm or in battery saver), from this phone's own measured capture, native, encode and overhead times (stored after every shot, exponential average). The first shot uses a conservative guess from the core count. The log tag `TitanHdrBudget` prints predicted vs real total for every shot.
- This is a target, not a guarantee: I could not time it on a phone. If the first shots exceed 10 s, the next ones drop to 3 frames and the fast tier automatically; send me the `TitanHdrBudget` lines if they stay above 10 s.

## 3. Limits (honest)
- No sky or person segmentation model exists in the project and I cannot download one here, so the sky is found by a heuristic (a bright white wall touching the top edge can be mistaken for sky; it is then only treated more gently) and people are face-anchored ellipses, not a pixel-accurate cut-out. A real model (for example MediaPipe selfie segmentation) can replace those two masks later without changing the rest.
- A highlight clipped in every frame stays white; the engine makes it neutral, it cannot recover detail.
- Face lift is limited by sensor noise in very dark faces.
