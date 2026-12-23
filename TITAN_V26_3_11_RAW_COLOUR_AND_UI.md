# Titan Optics v26.3.11 - RAW colour fix, glass UI, front camera

Not built and not run on a device (no Android SDK here). Native C++ tests pass (g++); whole-tree static checks (brace balance, R.id / R.drawable, XML validity, undefined constants) are clean.

## 1. Purple / magenta cast in RAW photos - root cause found in the code
`HdrRawFrameWriter.buildMeta` read both colour matrices with `ColorSpaceTransform.getElement(row, col)`. The Android signature is `getElement(column, row)`, so the DNG forward matrix and the HAL colour-correction transform were **transposed**. A camera matrix has big positive diagonals, negative off-diagonals and rows that sum to 1; its transpose does not preserve white. Neutral grey (1,1,1) through a typical matrix gives (1.55, 0.25, 1.20): red and blue high, green low = magenta.
- Reproduced in the native test: the same neutral scene rendered with the transposed matrix gives RGB 188/65/165 (magenta); with the correct matrix 120/120/120.
- The 26.3.8 code also mixed two colour systems (white balance from the neutral colour point with the HAL's transform). Now: path A = DNG model (gains = 1/AsShotNeutral, matrix = XYZ(D50)->sRGB x ForwardMatrix), path B = the HAL's gains together with its transform; never mixed. A candidate is accepted only if its matrix preserves white (rows sum to ~1, positive diagonal, positive determinant); if neither passes, RAW HDR is refused and the JPEG HDR is used rather than saving a coloured image. The chosen path and numbers are logged (`TitanHdrRaw colour=...`).

## 2. Noise, shadows, contrast (native render, hdr_merge.cpp)
- Negative noise was clamped to zero before white balance, which turns zero-mean noise of the amplified red/blue channels into a positive bias (purple shadows). The pipeline is now signed until after the colour matrix.
- Clipped green made highlights magenta (old render: 255/199/255). Highlights with any near-full raw channel are blended towards a neutral highlight (now 255/255/255).
- Edge-aware 5x5 chroma denoise (stronger in shadows): coloured speckle std 17.2 -> 9.6 in the test, luminance edge preserved (92 -> 203). Black point from the darkest 0.5% of cells (max 1% linear), S-curve strength 0.25 -> 0.32.
- Cost: render at 12 MP went from 1.0 s to 1.8 s single-thread on the host (phone will be slower).
- New tests (`testColourRender`): neutral stays neutral at three levels, transposed matrix is detected as magenta, chroma noise reduced without smearing an edge, clipped highlight stays neutral. Three of these fail on the old render.

## 3. Interface (glass, from your last reference image)
Glass capsules and circles (translucent dark fill, soft top highlight, thin light rim): resolution chip, flash (centre, yellow when active, "A" for auto), HDR button (HDR / HDR+), settings gear, zoom capsule, tools (nine dots), Smart Focus, flip, mode capsule. Timer and aspect leave the top bar (they stay in the tools sheet and appear in the bar only when active). Grid lines are thin amber. Not a pixel copy: Android has no backdrop blur for ordinary views, so the "glass" is layered translucency.

## 4. Front camera
Photos always use the single largest output the front camera advertises (no 12-50 MP window), the resolution chip is hidden for front photos, the aspect toggle is disabled, and the saved 4:3 / 16:9 choice no longer leaks between cameras. Limit: if the HAL rejects that stream the engine's existing safety fallback can still step down; the phone cannot be forced past what it advertises. Front video keeps the validated >720p list.

Version 26.3.10 -> 26.3.11 (code 40).
