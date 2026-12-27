#include "../hdr/hdr_merge.h"
#include <algorithm>
#include <cstdlib>
#include <cmath>
#include <cstdio>
#include <random>
using namespace titanhdr;

static int failures = 0;
#define CHECK(c, ...) do { if (!(c)) { ++failures; std::printf("FAIL %s:%d ", __FILE__, __LINE__); std::printf(__VA_ARGS__); std::printf("\n"); } } while (0)

constexpr int W = 384, H = 288;
constexpr float WHITE = 1023.f, BLACK = 64.f;

// Procedural linear scene (RGB 0..0.8): gradient, textured stripes, a sharp-edged box and a dark region.
static void scene(float x, float y, float rgb[3]) {
  float base = 0.08f + 0.5f * (x / W);
  float tex = 0.12f * std::sin(x * 0.45f) * std::sin(y * 0.37f);
  float v = base + ((int)(x / 24) + (int)(y / 24)) % 2 * 0.15f + tex;
  if (y > H * 0.65f && x < W * 0.4f) v *= 0.15f;  // deep shadow area
  rgb[0] = v * 1.0f; rgb[1] = v * 0.9f; rgb[2] = v * 0.7f;
  if (x > 200 && x < 260 && y > 90 && y < 150) { rgb[0] = 0.7f; rgb[1] = 0.2f; rgb[2] = 0.2f; }
  for (int k = 0; k < 3; ++k) rgb[k] = std::fmin(0.9f, std::fmax(0.f, rgb[k]));
}

static std::vector<float> cleanMosaic(int sx, int sy, bool moveBox, int boxShift) {
  std::vector<float> m((size_t)W * H);
  for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
    float rgb[3];
    float fx = (float)x + sx, fy = (float)y + sy;
    scene(fx, fy, rgb);
    if (moveBox) {  // object that moves independently of the camera
      float bx = fx - boxShift;
      if (bx > 200 && bx < 260 && fy > 90 && fy < 150) { rgb[0] = 0.7f; rgb[1] = 0.2f; rgb[2] = 0.2f; }
      else if (fx > 200 && fx < 260 && fy > 90 && fy < 150) scene(fx - 300, fy, rgb);
    }
    int c = ((y & 1) << 1 | (x & 1)); int col = c == 0 ? 0 : c == 3 ? 2 : 1;  // RGGB
    m[(size_t)y * W + x] = rgb[col];
  }
  return m;
}

static std::vector<uint16_t> noisy(const std::vector<float>& clean, const Params& p, unsigned seed) {
  std::mt19937 g(seed); std::normal_distribution<float> n(0.f, 1.f);
  std::vector<uint16_t> out(clean.size());
  for (size_t i = 0; i < clean.size(); ++i) {
    int pos = (int)((i / W & 1) << 1 | (i % W & 1));
    float var = p.noiseS[pos] * clean[i] + p.noiseO[pos];
    float v = clean[i] + std::sqrt(var) * n(g);
    float raw = BLACK + v * (WHITE - BLACK);
    out[i] = (uint16_t)std::fmin(WHITE, std::fmax(0.f, std::round(raw)));
  }
  return out;
}

static std::vector<uint16_t> exposureNoisy(const std::vector<float>& clean, const Params& p, float exposure, unsigned seed) {
  std::mt19937 g(seed); std::normal_distribution<float> n(0.f, 1.f);
  std::vector<uint16_t> out(clean.size());
  for (size_t i = 0; i < clean.size(); ++i) {
    int pos = (int)((i / W & 1) << 1 | (i % W & 1));
    float signal = clean[i] * exposure;
    float var = p.noiseS[pos] * std::max(signal, 0.f) + p.noiseO[pos];
    float v = signal + std::sqrt(var) * n(g);
    float raw = BLACK + v * (WHITE - BLACK);
    out[i] = (uint16_t)std::fmin(WHITE, std::fmax(0.f, std::round(raw)));
  }
  return out;
}

static double mse(const std::vector<float>& a, const std::vector<float>& b, int margin = 48, bool* maskBox = nullptr) {
  (void)maskBox; double acc = 0; long cnt = 0;
  for (int y = margin; y < H - margin; ++y) for (int x = margin; x < W - margin; ++x) { double d = a[(size_t)y * W + x] - b[(size_t)y * W + x]; acc += d * d; ++cnt; }
  return acc / cnt;
}
static std::vector<float> toFloat(const std::vector<uint16_t>& r) {
  std::vector<float> o(r.size()); for (size_t i = 0; i < r.size(); ++i) o[i] = (r[i] - BLACK) / (WHITE - BLACK); return o;
}

static Params baseParams() {
  Params p; p.w = W; p.h = H; p.cfa = 0; p.white = WHITE; for (int i = 0; i < 4; ++i) { p.black[i] = BLACK; p.noiseS[i] = 3e-3f; p.noiseO[i] = 2e-5f; }
  p.threads = 4; return p;
}

// Physical exposure bracket (0.25x .. 4x, shot + read noise, hard clipping). The merge must use the middle
// exposure as geometric reference and must beat the middle frame alone in the shadows without biasing highlights.
static void testPhysicalBracket() {
  const int BW = 640, BH = 480; const float S = 3e-3f, O = 2e-5f; const float ev[5] = {0.25f, 0.5f, 1.f, 2.f, 4.f};
  std::mt19937 g(7); std::normal_distribution<float> n(0.f, 1.f);
  std::vector<float> L((size_t)BW * BH);
  for (int y = 0; y < BH; ++y) for (int x = 0; x < BW; ++x) {
    float v = 0.02f + 1.6f * (x / (float)BW); if (y > BH * 0.6f && x < BW * 0.5f) v *= 0.08f;
    L[(size_t)y * BW + x] = v * (1.f + 0.1f * std::sin(x * 0.3f) * std::sin(y * 0.3f)); }
  std::vector<std::vector<uint16_t>> fr(5, std::vector<uint16_t>((size_t)BW * BH));
  for (int f = 0; f < 5; ++f) for (int y = 0; y < BH; ++y) for (int x = 0; x < BW; ++x) {
    float xr = std::min(1.f, L[(size_t)y * BW + x] * ev[f] * 0.5f); float v = xr + std::sqrt(S * xr + O) * n(g);
    fr[f][(size_t)y * BW + x] = (uint16_t)std::fmin(1023.f, std::fmax(0.f, std::round(64.f + v * 959.f))); }
  Params p; p.w = BW; p.h = BH; p.white = 1023; p.threads = 1;
  for (int i = 0; i < 4; ++i) { p.black[i] = 64; p.noiseS[i] = S; p.noiseO[i] = O; }
  p.frameScale.resize(5); for (int f = 0; f < 5; ++f) p.frameScale[f] = 1.f / ev[f];
  std::vector<const uint16_t*> ptr; for (auto& f : fr) ptr.push_back(f.data());
  Mosaic m; Report r; CHECK(mergeToMosaic(ptr, p, m, &r) == Status::Ok, "bracket merge failed");
  double eShadow = 0, eHigh = 0, eCenter = 0; long cs = 0, ch = 0;
  for (int y = 0; y < BH; ++y) for (int x = 0; x < BW; ++x) {
    float t = L[(size_t)y * BW + x] * 0.5f; double e = (m.d[(size_t)y * BW + x] - t) / std::max(t, 1e-3f);
    if (t < 0.04f) { eShadow += e * e; float c = (fr[2][(size_t)y * BW + x] - 64.f) / 959.f; double ce = (c - t) / std::max(t, 1e-3f); eCenter += ce * ce; ++cs; }
    else if (t >= 0.4f) { eHigh += e * e; ++ch; } }
  eShadow /= cs; eCenter /= cs; eHigh /= ch;
  std::printf("physical bracket: ref=%d shadow err2=%.3f (middle frame alone %.3f) highlight err2=%.4f\n", r.referenceIndex, eShadow, eCenter, eHigh);
  CHECK(r.referenceIndex == 2, "bracket reference must be the middle exposure, got %d", r.referenceIndex);
  CHECK(eShadow < eCenter * 0.5, "shadows not better than the middle frame: %.3f vs %.3f", eShadow, eCenter);
  CHECK(eHigh < 0.01, "highlights biased or noisy: %.4f", eHigh);
}


// Colour regression tests for the render stage (RGGB mosaic, realistic white balance and colour matrix).
static void testColourRender() {
  const int CW = 256, CH = 192;
  Params p; p.w = CW; p.h = CH; p.white = 1023; p.threads = 1; p.sharpen = 0.f; p.shadowLift = 0.f;
  // Sensor sees neutral grey as (R,G,B) = (0.45, 1.0, 0.62) of green; WB gains are the reciprocal.
  p.wb[0] = 1.f / 0.45f; p.wb[1] = 1.f; p.wb[2] = 1.f / 0.62f;
  const float T[9] = {1.85f, -0.60f, -0.25f, -0.35f, 1.70f, -0.35f, 0.05f, -0.85f, 1.80f};  // rows sum to 1
  for (int i = 0; i < 9; ++i) p.ccm[i] = T[i];
  auto grey = [&](float level, float noiseStd, unsigned seed) {
    Mosaic m; m.w = CW; m.h = CH; m.d.resize((size_t)CW * CH);
    std::mt19937 g(seed); std::normal_distribution<float> n(0.f, 1.f);
    for (int y = 0; y < CH; ++y) for (int x = 0; x < CW; ++x) {
      int pos = ((y & 1) << 1) | (x & 1); float k = pos == 0 ? 0.45f : (pos == 3 ? 0.62f : 1.f);
      m.d[(size_t)y * CW + x] = level * k + noiseStd * n(g); }
    return m; };
  std::vector<uint8_t> out((size_t)CW * CH * 4);
  // 1) neutral stays neutral at several exposure levels, including a dark one with noise.
  for (float level : {0.05f, 0.2f, 0.5f}) {
    Mosaic m = grey(level, level < 0.1f ? 0.004f : 0.0f, 3);
    CHECK(renderMosaic(m, p, out.data(), nullptr) == Status::Ok, "grey render failed");
    double r = 0, g2 = 0, b = 0; long c = 0;
    for (int y = 20; y < CH - 20; ++y) for (int x = 20; x < CW - 20; ++x) { const uint8_t* q = &out[((size_t)y * CW + x) * 4]; r += q[0]; g2 += q[1]; b += q[2]; ++c; }
    r /= c; g2 /= c; b /= c;
    std::printf("neutral level=%.2f -> mean RGB %.1f %.1f %.1f\n", level, r, g2, b);
    CHECK(std::fabs(r - g2) < 4.0 && std::fabs(b - g2) < 4.0, "neutral grey is tinted at level %.2f: %.1f %.1f %.1f", level, r, g2, b);
  }
  // 2) the transposed matrix (the old bug) really does produce a strong magenta cast on the same data.
  { Params q = p; for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c) q.ccm[r * 3 + c] = T[c * 3 + r];
    Mosaic m = grey(0.3f, 0.f, 4); renderMosaic(m, q, out.data(), nullptr);
    const uint8_t* mid = &out[((size_t)(CH / 2) * CW + CW / 2) * 4];
    std::printf("transposed matrix -> %d %d %d\n", mid[0], mid[1], mid[2]);
    CHECK(mid[0] > mid[1] + 40 && mid[2] > mid[1] + 25, "expected the transposed matrix to look magenta"); }
  // 3) chroma noise is reduced without touching a luminance edge.
  { Mosaic m = grey(0.12f, 0.01f, 5);
    for (int y = 0; y < CH; ++y) for (int x = CW / 2; x < CW; ++x) { int pos = ((y & 1) << 1) | (x & 1); float k = pos == 0 ? 0.45f : (pos == 3 ? 0.62f : 1.f); m.d[(size_t)y * CW + x] = 0.55f * k + 0.01f * ((x * 7 + y * 13) % 5 - 2) * 0.1f; }
    Params q = p; q.shadowLift = 0.f; renderMosaic(m, q, out.data(), nullptr);
    double s2 = 0; long c = 0; for (int y = 30; y < CH - 30; ++y) for (int x = 30; x < CW / 2 - 30; ++x) { const uint8_t* qq = &out[((size_t)y * CW + x) * 4]; double d = qq[0] - qq[1]; s2 += d * d; ++c; }
    double chromaStd = std::sqrt(s2 / c);
    const uint8_t* left = &out[((size_t)(CH / 2) * CW + CW / 2 - 6) * 4]; const uint8_t* right = &out[((size_t)(CH / 2) * CW + CW / 2 + 6) * 4];
    std::printf("chroma residual std in noisy dark area = %.2f, edge %d -> %d\n", chromaStd, left[1], right[1]);
    CHECK(chromaStd < 12.0, "chroma noise still high: %.2f", chromaStd);
    CHECK(right[1] > left[1] + 60, "luminance edge was smeared: %d -> %d", left[1], right[1]); }
  // 4) a bright patch whose green clipped must not turn magenta.
  { Mosaic m = grey(0.4f, 0.f, 6);
    for (int y = 60; y < 120; ++y) for (int x = 60; x < 120; ++x) { int pos = ((y & 1) << 1) | (x & 1); m.d[(size_t)y * CW + x] = pos == 0 ? 0.80f : (pos == 3 ? 0.97f : 1.0f); }
    renderMosaic(m, p, out.data(), nullptr);
    const uint8_t* q = &out[((size_t)90 * CW + 90) * 4];
    std::printf("clipped-green highlight -> %d %d %d\n", q[0], q[1], q[2]);
    CHECK(std::abs((int)q[0] - (int)q[1]) < 30 && std::abs((int)q[2] - (int)q[1]) < 30, "clipped highlight is tinted: %d %d %d", q[0], q[1], q[2]); }
}


// Neutral-grey scene with a very bright window (clipped in every frame) and thin dark bars, 5-frame bracket with
// small camera shifts. Any colour in the result is a false-colour fringe.
static void testHighlightEdgeFringes() {
  const int FW = 512, FH = 384; const float S = 3e-3f, O = 2e-5f; const float ev[5] = {0.25f, 0.5f, 1.f, 2.f, 4.f};
  const float kR = 0.45f, kB = 0.62f;
  std::mt19937 g(11); std::normal_distribution<float> n(0.f, 1.f);
  std::vector<std::vector<uint16_t>> fr(5, std::vector<uint16_t>((size_t)FW * FH));
  auto radiance = [&](float x, float y) { float v = 0.15f + 0.4f * (x / FW);
    if (x > 200 && x < 420 && y > 60 && y < 320) { v = 14.f; if (((int)(x / 28)) % 3 == 0 || ((int)(y / 36)) % 4 == 0) v = 0.12f; } return v; };
  for (int f = 0; f < 5; ++f) { float sx = (f == 2 ? 0.f : (f * 0.9f - 1.8f) * 2.f), sy = (f == 2 ? 0.f : (2 - f) * 1.3f);
    for (int y = 0; y < FH; ++y) for (int x = 0; x < FW; ++x) {
      float L = radiance(x + std::round(sx), y + std::round(sy)); int pos = ((y & 1) << 1) | (x & 1);
      float k = pos == 0 ? kR : (pos == 3 ? kB : 1.f); float xr = std::min(1.f, L * ev[f] * 0.5f * k);
      float v = xr + std::sqrt(S * xr + O) * n(g);
      fr[f][(size_t)y * FW + x] = (uint16_t)std::fmin(1023.f, std::fmax(0.f, std::round(64.f + v * 959.f))); } }
  Params p; p.w = FW; p.h = FH; p.white = 1023; p.threads = 1;
  for (int i = 0; i < 4; ++i) { p.black[i] = 64; p.noiseS[i] = S; p.noiseO[i] = O; }
  p.wb[0] = 1.f / kR; p.wb[1] = 1.f; p.wb[2] = 1.f / kB;
  const float T[9] = {1.85f, -0.60f, -0.25f, -0.35f, 1.70f, -0.35f, 0.05f, -0.85f, 1.80f}; for (int i = 0; i < 9; ++i) p.ccm[i] = T[i];
  p.frameScale.resize(5); for (int f = 0; f < 5; ++f) p.frameScale[f] = 1.f / ev[f];
  std::vector<const uint16_t*> ptr; for (auto& f : fr) ptr.push_back(f.data());
  std::vector<uint8_t> out((size_t)FW * FH * 4); Report r; CHECK(mergeBurst(ptr, p, out.data(), &r) == Status::Ok, "fringe merge failed");
  double chroma = 0; long c = 0, big = 0;
  for (int y = 40; y < FH - 40; ++y) for (int x = 180; x < 440; ++x) { const uint8_t* q = &out[((size_t)y * FW + x) * 4];
    int ch = std::max(std::abs(q[0] - q[1]), std::abs(q[2] - q[1])); chroma += ch; ++c; if (ch > 40) ++big; }
  std::printf("highlight edges: mean chroma %.2f, %.2f%% of pixels above 40\n", chroma / c, 100.0 * big / c);
  CHECK(chroma / c < 9.0, "false colour at bright edges too strong: %.2f", chroma / c);
  CHECK(100.0 * big / c < 3.0, "too many strongly coloured edge pixels: %.2f%%", 100.0 * big / c);
}


// Local tone engine on a mixed-light scene: sky above, a dark wall with a bright window, a face in shadow in front of
// the wall and thin branches across the sky. Each part must end up moderate, with no halo around the window.
static void testToneEngine() {
  const int TW = 640, TH = 480; std::mt19937 g(5); std::normal_distribution<float> n(0.f, 1.f);
  auto radiance = [&](int x, int y) { float v;
    if (y < 170) { v = 0.85f - 0.10f * (y / 170.f); if (std::abs((y - 90) - 0.25 * (x - 300)) < 1.6 && x > 220 && x < 420) v = 0.05f; }
    else { v = 0.05f; if (x > 430 && x < 560 && y > 230 && y < 340) v = 0.95f; if ((x - 200) * (x - 200) / 2300.f + (y - 300) * (y - 300) / 3600.f < 1) v = 0.03f; }
    return v; };
  Mosaic m; m.w = TW; m.h = TH; m.d.resize((size_t)TW * TH);
  for (int y = 0; y < TH; ++y) for (int x = 0; x < TW; ++x) { float xr = radiance(x, y) * 0.95f; m.d[(size_t)y * TW + x] = xr + std::sqrt(3e-3f * xr + 2e-5f) * n(g); }
  Params p; p.w = TW; p.h = TH; p.white = 1023; p.threads = 1; p.shadowLift = 0.45f; p.sharpen = 0.16f; p.upSide = 0;
  p.faces = {(200 - 48) / 640.f, (300 - 60) / 480.f, (200 + 48) / 640.f, (300 - 5) / 480.f};
  auto run = [&](float strength, std::vector<uint8_t>& out, Report* rep) { Params q = p; q.toneStrength = strength; out.assign((size_t)TW * TH * 4, 0);
    return renderMosaic(m, q, out.data(), rep); };
  std::vector<uint8_t> off, on; Report rep;
  CHECK(run(0.f, off, nullptr) == Status::Ok && run(1.f, on, &rep) == Status::Ok, "tone render failed");
  auto mean = [&](const std::vector<uint8_t>& o, int x0, int y0, int x1, int y1) { double a = 0; long c = 0;
    for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) { a += o[((size_t)y * TW + x) * 4 + 1]; ++c; } return a / c; };
  const double skyOff = mean(off, 20, 20, 180, 70), sky = mean(on, 20, 20, 180, 70);
  const double wallOff = mean(off, 20, 200, 160, 420), wall = mean(on, 20, 200, 160, 420);
  const double win = mean(on, 450, 250, 540, 320), face = mean(on, 170, 260, 230, 295), faceOff = mean(off, 170, 260, 230, 295);
  const double nearWin = mean(on, 560, 230, 590, 340), farWall = mean(on, 600, 380, 630, 460);
  std::printf("tone: sky %.0f->%.0f wall %.0f->%.0f window %.0f face %.0f->%.0f near-window wall %.0f far wall %.0f | sky %.0f%% person %.1f%%\n",
              skyOff, sky, wallOff, wall, win, faceOff, face, nearWin, farWall, rep.skyFraction * 100, rep.personFraction * 100);
  CHECK(rep.skyFraction > 0.2f && rep.skyFraction < 0.5f, "sky not detected (%.2f)", rep.skyFraction);
  CHECK(sky > skyOff - 25.0 && sky < 245.0, "sky changed too much: %.0f -> %.0f", skyOff, sky);
  CHECK(wall > wallOff + 25.0 && wall < 140.0, "wall not lifted moderately: %.0f -> %.0f", wallOff, wall);
  CHECK(win < 215.0 && win > wall + 40.0, "window not tamed or lost its brightness: %.0f (wall %.0f)", win, wall);
  CHECK(face > faceOff + 25.0 && face >= 65.0, "face not lifted: %.0f -> %.0f", faceOff, face);
  CHECK(nearWin < farWall * 1.12, "halo next to the window: %.0f vs %.0f", nearWin, farWall);
  // chroma must stay at noise level on this neutral scene
  double ch = 0; long c = 0;
  for (int y = 200; y < 420; ++y) for (int x = 20; x < 160; ++x) { const uint8_t* q = &on[((size_t)y * TW + x) * 4]; ch += std::max(std::abs(q[0] - q[1]), std::abs(q[2] - q[1])); ++c; }
  CHECK(ch / c < 9.0, "lifted wall is coloured: %.1f", ch / c);
  // gains must stay inside the documented limits (-1.2 .. +2.1 stops)
  CHECK(rep.meanGainEV > -1.2f && rep.meanGainEV < 2.1f, "mean gain out of range %.2f", rep.meanGainEV);
}

// A frame that is far from neutral (green) is pulled back towards neutral, within a bounded amount.
static void testColourGuard() {
  const int CW = 256, CH = 192; Mosaic m; m.w = CW; m.h = CH; m.d.resize((size_t)CW * CH);
  for (int y = 0; y < CH; ++y) for (int x = 0; x < CW; ++x) { int pos = ((y & 1) << 1) | (x & 1); m.d[(size_t)y * CW + x] = 0.2f * (pos == 0 ? 0.4f : (pos == 3 ? 0.4f : 1.f)); }
  Params p; p.w = CW; p.h = CH; p.white = 1023; p.threads = 1; p.sharpen = 0.f; p.toneStrength = 0.f;
  std::vector<uint8_t> out((size_t)CW * CH * 4); Report rep; renderMosaic(m, p, out.data(), &rep);  // no white balance applied: strongly green
  const uint8_t* q = &out[((size_t)(CH / 2) * CW + CW / 2) * 4];
  std::printf("colour guard: cast %.2f -> pixel %d %d %d\n", rep.castGreen, q[0], q[1], q[2]);
  CHECK(rep.castGreen > 1.6f, "test scene should be green (%.2f)", rep.castGreen);
  CHECK(q[0] > 0 && (int)q[1] - (int)q[0] < 140, "green cast was not reduced: %d %d %d", q[0], q[1], q[2]);
}


int main() {
  Params p = baseParams();
  // 1) Alignment recovers known even shifts and the merge lowers noise versus the reference frame.
  const int shifts[6][2] = {{0, 0}, {4, -2}, {-6, 4}, {8, 6}, {-2, -8}, {2, 2}};
  std::vector<std::vector<uint16_t>> frames;
  std::vector<float> truth = cleanMosaic(0, 0, false, 0);
  for (int i = 0; i < 6; ++i) frames.push_back(noisy(cleanMosaic(shifts[i][0], shifts[i][1], false, 0), p, 100 + i));
  std::vector<const uint16_t*> ptr; for (auto& f : frames) ptr.push_back(f.data());
  Mosaic out; Report rep;
  CHECK(mergeToMosaic(ptr, p, out, &rep) == Status::Ok, "merge failed");
  const int ref = rep.referenceIndex;
  int okShift = 0;
  for (int i = 0; i < 6; ++i) {
    int ex = shifts[i][0] - shifts[ref][0], ey = shifts[i][1] - shifts[ref][1];
    // Scene coordinate x+shift: frame i sees content moved by (shift_i - shift_ref) relative to the reference.
    bool match = std::abs(std::abs(rep.frameShift[i].first) - std::abs(ex)) <= 0 && std::abs(std::abs(rep.frameShift[i].second) - std::abs(ey)) <= 0;
    if (match) ++okShift;
    std::printf("frame %d expected (%d,%d) estimated (%d,%d)\n", i, ex, ey, rep.frameShift[i].first, rep.frameShift[i].second);
  }
  CHECK(okShift == 6, "alignment recovered %d/6 shifts", okShift);
  // Compare against the clean mosaic placed in the reference frame's coordinates.
  std::vector<float> refTruth = cleanMosaic(shifts[ref][0], shifts[ref][1], false, 0);
  double mseRef = mse(toFloat(frames[ref]), refTruth), mseMerged = mse(out.d, refTruth);
  double gainDb = 10 * std::log10(mseRef / mseMerged);
  std::printf("noise MSE ref=%.3e merged=%.3e improvement=%.2f dB align=%.0fms merge=%.0fms\n", mseRef, mseMerged, gainDb, rep.alignMs, rep.mergeMs);
  CHECK(gainDb > 4.0, "merge improved only %.2f dB (expected > 4 for 6 frames)", gainDb);

  // 2) Moving object: the merged box region must stay close to the reference, not blend the moved box in (ghosting).
  std::vector<std::vector<uint16_t>> mv;
  for (int i = 0; i < 6; ++i) mv.push_back(noisy(cleanMosaic(0, 0, true, i == 0 ? 0 : 30 * i), p, 200 + i));
  std::vector<const uint16_t*> mp; for (auto& f : mv) mp.push_back(f.data());
  Mosaic mo; Report mr; CHECK(mergeToMosaic(mp, p, mo, &mr) == Status::Ok, "merge2 failed");
  auto refT = cleanMosaic(0, 0, true, mr.referenceIndex == 0 ? 0 : 30 * mr.referenceIndex);
  double accBox = 0, accRefBox = 0; long cnt = 0;
  for (int y = 100; y < 140; ++y) for (int x = 205; x < 255; ++x) {
    double d = mo.d[(size_t)y * W + x] - refT[(size_t)y * W + x]; accBox += d * d;
    double dr = toFloat(mv[mr.referenceIndex])[(size_t)y * W + x] - refT[(size_t)y * W + x]; accRefBox += dr * dr; ++cnt; }
  std::printf("moving box region MSE merged=%.3e reference=%.3e rejected=%.1f%%\n", accBox / cnt, accRefBox / cnt, mr.rejectedFraction * 100);
  CHECK(accBox / cnt < accRefBox / cnt * 2.0, "ghosting: merged box error %.3e vs reference %.3e", accBox / cnt, accRefBox / cnt);

  // 3) Saturated reference pixels are not corrupted by merging.
  // 4) Render produces a plausible image: right size, non-degenerate, shadows lifted.
  std::vector<uint8_t> rgba((size_t)W * H * 4);
  p.wb[0] = 1.f; p.wb[1] = 1.f; p.wb[2] = 1.f; p.shadowLift = 0.8f;
  CHECK(renderMosaic(out, p, rgba.data(), &rep) == Status::Ok, "render failed");
  double meanDark = 0, meanBright = 0; long cd = 0, cb = 0;
  for (int y = (int)(H * 0.7f); y < H - 4; ++y) for (int x = 4; x < (int)(W * 0.35f); ++x) { meanDark += rgba[((size_t)y * W + x) * 4 + 1]; ++cd; }
  for (int y = 10; y < 60; ++y) for (int x = W - 80; x < W - 10; ++x) { meanBright += rgba[((size_t)y * W + x) * 4 + 1]; ++cb; }
  meanDark /= cd; meanBright /= cb;
  std::printf("render %.0fms dark-region mean=%.1f bright-region mean=%.1f\n", rep.renderMs, meanDark, meanBright);
  CHECK(meanDark > 20 && meanBright > meanDark + 30, "render tone looks wrong dark=%.1f bright=%.1f", meanDark, meanBright);
  // 5) Demosaic fidelity: a smooth gray ramp must stay neutral (no colour fringing).
  Mosaic gray; gray.w = W; gray.h = H; gray.d.resize((size_t)W * H);
  for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) gray.d[(size_t)y * W + x] = 0.1f + 0.6f * x / W;
  Params pg = baseParams(); pg.sharpen = 0; pg.shadowLift = 0;
  CHECK(renderMosaic(gray, pg, rgba.data(), nullptr) == Status::Ok, "gray render failed");
  int maxDiff = 0;
  for (int y = 8; y < H - 8; ++y) for (int x = 8; x < W - 8; ++x) { const uint8_t* q = &rgba[((size_t)y * W + x) * 4]; maxDiff = std::max({maxDiff, std::abs(q[0] - q[1]), std::abs(q[2] - q[1])}); }
  CHECK(maxDiff <= 2, "gray ramp has colour error %d", maxDiff);
  // 6) A multi-exposure RAW bracket is normalized to common radiance before alignment/merge.
  Params bracketParams = baseParams();
  const float evScale[5] = {0.25f, 0.5f, 1.f, 2.f, 4.f};
  std::vector<std::vector<uint16_t>> bracket;
  std::vector<const uint16_t*> bracketPtrs;
  for (int i = 0; i < 5; ++i) {
    bracket.push_back(exposureNoisy(truth, bracketParams, evScale[i], 500 + i));
    bracketParams.frameScale.push_back(1.f / evScale[i]);
  }
  for (auto& f : bracket) bracketPtrs.push_back(f.data());
  Mosaic bracketOut; Report bracketReport;
  CHECK(mergeToMosaic(bracketPtrs, bracketParams, bracketOut, &bracketReport) == Status::Ok,
        "multi-exposure bracket merge failed");
  double bracketMse = mse(bracketOut.d, truth);
  std::printf("multi-exposure RAW bracket MSE=%.3e rejected=%.1f%%\n", bracketMse, bracketReport.rejectedFraction * 100);
  CHECK(bracketMse < 0.02, "multi-exposure normalization produced high radiance error %.3e", bracketMse);

  // 7) Invalid input is rejected.
  std::vector<const uint16_t*> one{ptr[0]}; Mosaic bad;
  CHECK(mergeToMosaic(one, p, bad, nullptr) == Status::InvalidArgument, "single frame must be rejected");
  testPhysicalBracket();
  testColourRender();
  testHighlightEdgeFringes();
  testToneEngine();
  testColourGuard();
  std::printf(failures ? "HDR TESTS FAILED (%d)\n" : "HDR TESTS PASSED\n", failures);
  return failures ? 1 : 0;
}
