# Titan Optics v26.3.12

Not built, not run on a device (no Android SDK here). Native C++ tests (g++) pass; whole-tree static checks (brace balance, R.id / R.drawable, XML validity, undefined constants) are clean. Version 26.3.11 -> 26.3.12 (code 41).

## 1. Interface (reference image 1)
- Top bar: "12.5 MP" glass capsule | flash (bigger bolt icon, "A" for auto, yellow when on; the off state is a clean slashed bolt) | HDR / HDR+ circle with a gauge icon. The settings gear and the PRO chip are gone from the screen; Settings and Pro are tiles in the camera-tools sheet (the nine-dot button), so nothing was deleted.
- Zoom capsule shows only 1x and 2 (pinch and the ruler still give any zoom).
- Mode capsule is centred and separate from the thumbnail/flip row (two rows like the reference): VIDEO | PHOTO | PORTRAIT with auto-shrinking labels, so "PORTRAIT" is no longer cut off.
- Glass buttons, thumbnail left / flip right, tools left / ƒ right, amber grid.

## 2. Purple / orange fringes on bright edges (found, reproduced, fixed)
Reproduced on a neutral grey scene with a clipped window and thin bars (any colour is a defect): previous release mean chroma 25.3, 18.2% of pixels above 40 levels. Now 6.9 and 1.65%. Causes, each fixed:
1. Motion confidence and clip handling were decided per colour channel; at a high-contrast edge R, G and B ended up from different frame subsets. Now one decision per 2x2 Bayer cell shared by all four samples; a cell with any clipped colour is excluded from that frame for all colours.
2. Where every frame clips, the merge used the centre frame's clipped value (green far too low, so purple). Now the darkest frame's sample is used and the render clips all channels together, so such areas are neutral.
3. White balance was applied after demosaic. It is now applied before, with one common clip level, so neutral edges have equal R,G,B on both sides.
4. The demosaic gradient correction overshoots on 30x steps; interpolated values are bounded by their nearest same-colour samples.
5. Tile motion vectors in clipped areas were ambiguous and patchy (the blocks in your photos); a 3x3 median now smooths the field.
6. False-colour suppression: chroma fades out inside a 5x5 window whose luminance range exceeds ~30%.
Regression test `testHighlightEdgeFringes` fails on the previous release and passes now. Also the multi-exposure weights and shadow noise results from 26.3.9 are unchanged.

## 3. HDR time and quality
Host measurement at 12 MP, 5 frames, one core: align 0.32 s, merge 0.85 s (was 1.15 s), render 2.3 s (was 1.8 s; the edge handling costs time): about 3.5 s here. A phone is several times slower per core, uses up to 4 threads now (was 3) on 8-core chips, and also pays capture, file writing, JPEG encode and EXIF, so expect roughly 8-20 s; the real figure needs the `TitanHdrRaw` log line of a phone (nativeWall, bitmap, jpegEncode, exif). The front camera has no RAW burst: its JPEG-bracket HDR (single reference JPEG plus a gain map) is slower and softer than one full-resolution frame, so HDR is no longer used on the front camera unless RAW HDR is possible (the selfie in your report is that path).

## Not done / limits
- No device validation of any of this; glass look is layered translucency (no backdrop blur on Android views).
- The rotated 90-degree HDR photo in your report: orientation uses the device-rotation sensor at capture time; I could not reproduce it from source, so it is unchanged (if it recurs, the `TitanHdrRaw start ... orientation=` log line shows the value used).
- Residual false colour remains on 1-2 px thin bars next to extreme highlights in the synthetic test (1.65% of pixels).
