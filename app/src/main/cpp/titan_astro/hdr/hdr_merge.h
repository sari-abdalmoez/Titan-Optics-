// Titan RAW burst merge ("HDR+ style"): Bayer-domain tile alignment, noise-aware robust merge,
// Malvar-He-Cutler demosaic, shadow-lift tone mapping and controlled sharpening.
// Self-contained C++17 so it can be unit-tested on a host without Android.
#pragma once
#include <cstdint>
#include <vector>

namespace titanhdr {

struct Params {
  int w = 0, h = 0;          // mosaic size in sensor pixels (cropped to even values internally)
  int cfa = 0;               // Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
  float black[4] = {0, 0, 0, 0};  // by 2x2 raster position (y&1)*2+(x&1), raw counts
  float white = 1023.f;      // raw white level
  float wb[3] = {1, 1, 1};   // R, G, B gains applied after black subtraction
  float ccm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};  // white-balanced camera RGB -> linear sRGB (row major)
  float noiseS[4] = {2e-4f, 2e-4f, 2e-4f, 2e-4f};  // Camera2 noise profile per CFA position: var = S*x + O (x in 0..1)
  float noiseO[4] = {4e-6f, 4e-6f, 4e-6f, 4e-6f};
  // Per-frame radiance normalization: anchor(exposure*ISO) / frame(exposure*ISO).
  // Empty means all frames have equal exposure, preserving the original API semantics.
  std::vector<float> frameScale;
  float rejectK = 2.0f;      // larger = accept more disagreement between frames before rejecting
  float exposureGain = 1.0f; // digital gain applied before tone mapping (compensates deliberate underexposure)
  float shadowLift = 0.6f;   // 0..1 strength of the smooth shadow lift
  float sharpen = 0.25f;     // 0..1 unsharp amount on luma, overshoot clamped
  int threads = 4;
  // Scene hints for the local tone engine (all optional).
  int upSide = 0;                 // which raster edge is "up" in the scene: 0 top, 1 right, 2 bottom, 3 left
  std::vector<float> faces;       // x0,y0,x1,y1 per face, normalised to the raster (0..1)
  int quality = 1;                // 0 = fast tier (coarser tone grid, smaller chroma filter), 1 = full
  float toneStrength = 1.0f;      // 0 disables the local tone engine (plain exposure), 1 = default
};

enum class Status { Ok = 0, InvalidArgument = 1, OutOfMemory = 2 };

struct Report {
  int referenceIndex = 0;
  double alignMs = 0, mergeMs = 0, renderMs = 0;
  std::vector<std::pair<int, int>> frameShift;  // median tile shift per frame, in sensor pixels (x, y)
  double rejectedFraction = 0;                  // share of alt-frame samples with weight < 0.1
  double toneMs = 0;                            // time spent building the tone field
  float skyFraction = 0, personFraction = 0;    // share of the frame the tone engine treated as sky / person
  float castGreen = 1.f;                        // global green-vs-red/blue balance before the colour guard (1 = neutral)
  float meanGainEV = 0;                         // average local gain in stops
};

struct Mosaic {
  int w = 0, h = 0;
  std::vector<float> d;  // black-subtracted, normalised so 1.0 is the white level
};

// Aligns every frame to the sharpest one and merges them into one low-noise mosaic.
Status mergeToMosaic(const std::vector<const uint16_t*>& frames, const Params& p, Mosaic& out, Report* rep);

// Demosaics, white-balances, colour-corrects, tone maps and sharpens. rgba is w*h*4 bytes (w,h cropped to even).
Status renderMosaic(const Mosaic& m, const Params& p, uint8_t* rgba, Report* rep);

inline Status mergeBurst(const std::vector<const uint16_t*>& frames, const Params& p, uint8_t* rgba, Report* rep) {
  Mosaic m;
  Status s = mergeToMosaic(frames, p, m, rep);
  if (s != Status::Ok) return s;
  return renderMosaic(m, p, rgba, rep);
}

}  // namespace titanhdr
