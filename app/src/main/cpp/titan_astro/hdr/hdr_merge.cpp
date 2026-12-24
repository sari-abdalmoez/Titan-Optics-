#include "hdr_merge.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <new>
#include <thread>
#include <limits>

namespace titanhdr {
namespace {

using Clock = std::chrono::steady_clock;
double msSince(Clock::time_point t) { return std::chrono::duration<double, std::milli>(Clock::now() - t).count(); }

constexpr int kTile = 16;        // tile size in half-resolution (per colour plane) pixels = 32 sensor pixels
constexpr float kSat = 0.97f;    // samples at/above this normalised level are treated as clipped
// Near the clipping point a noisy sample is clipped on one side only, so averaging the survivors is biased low.
// Fade the weight out well before the hard limit, based on the expected (not the measured) level.
inline float satFade(float expected) {
  const float t = (0.92f - expected) / (0.92f - 0.75f);
  return t < 0.f ? 0.f : (t > 1.f ? 1.f : t);
}

// Colour at each 2x2 raster position for every Camera2 CFA arrangement. 0=R 1=G 2=B.
const int kCfaColor[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};

inline int colorAt(int cfa, int x, int y) { return kCfaColor[cfa][((y & 1) << 1) | (x & 1)]; }

template <class F>
void parallelFor(int n, int threads, F fn) {
  threads = std::max(1, std::min(threads, n));
  if (threads == 1) { for (int i = 0; i < n; ++i) fn(i); return; }
  std::vector<std::thread> pool;
  std::atomic_int counter{0};
  auto worker = [&]() { for (;;) { int i = counter.fetch_add(1); if (i >= n) break; fn(i); } };
  try { for (int t = 1; t < threads; ++t) pool.emplace_back(worker); } catch (...) {}
  worker();
  for (auto& t : pool) t.join();
}

struct Plane {
  int w = 0, h = 0;
  std::vector<float> d;
  float at(int x, int y) const {
    x = std::min(std::max(x, 0), w - 1);
    y = std::min(std::max(y, 0), h - 1);
    return d[(size_t)y * w + x];
  }
};

inline float normRaw(const Params& p, const uint16_t* f, int x, int y, int stride) {
  const int pos = ((y & 1) << 1) | (x & 1);
  const float range = std::max(1.f, p.white - p.black[pos]);
  return ((float)f[(size_t)y * stride + x] - p.black[pos]) / range;
}

inline float scaleAt(const Params& p, int frame) {
  return p.frameScale.size() > (size_t)frame ? std::clamp(p.frameScale[(size_t)frame], 0.015625f, 64.f) : 1.f;
}

inline float norm(const Params& p, const uint16_t* f, int x, int y, int stride, float scale = 1.f) {
  return normRaw(p, f, x, y, stride) * scale;
}

Plane makeProxy(const Params& p, const uint16_t* f, int W, int H, int stride, float scale) {
  Plane out; out.w = W / 2; out.h = H / 2; out.d.resize((size_t)out.w * out.h);
  for (int y = 0; y < out.h; ++y)
    for (int x = 0; x < out.w; ++x) {
      const int sx = 2 * x, sy = 2 * y;
      out.d[(size_t)y * out.w + x] = 0.25f * (norm(p, f, sx, sy, stride, scale) + norm(p, f, sx + 1, sy, stride, scale) +
                                               norm(p, f, sx, sy + 1, stride, scale) + norm(p, f, sx + 1, sy + 1, stride, scale));
    }
  return out;
}

Plane down2(const Plane& s) {
  Plane o; o.w = std::max(1, s.w / 2); o.h = std::max(1, s.h / 2); o.d.resize((size_t)o.w * o.h);
  for (int y = 0; y < o.h; ++y)
    for (int x = 0; x < o.w; ++x)
      o.d[(size_t)y * o.w + x] = 0.25f * (s.at(2 * x, 2 * y) + s.at(2 * x + 1, 2 * y) + s.at(2 * x, 2 * y + 1) + s.at(2 * x + 1, 2 * y + 1));
  return o;
}

double sharpness(const Plane& s) {
  double acc = 0;
  for (int y = 1; y + 1 < s.h; y += 2)
    for (int x = 1; x + 1 < s.w; x += 2)
      acc += std::fabs(s.d[(size_t)y * s.w + x + 1] - s.d[(size_t)y * s.w + x - 1]) +
             std::fabs(s.d[(size_t)(y + 1) * s.w + x] - s.d[(size_t)(y - 1) * s.w + x]);
  return acc;
}

float sad(const Plane& ref, const Plane& alt, int x0, int y0, int x1, int y1, int dx, int dy,
          float cutoff = std::numeric_limits<float>::infinity(), int sampleStep = 1) {
  float acc = 0;
  sampleStep = std::max(1, sampleStep);
  for (int y = y0; y < y1; y += sampleStep) {
    for (int x = x0; x < x1; x += sampleStep) {
      acc += std::fabs(ref.at(x, y) - alt.at(x + dx, y + dy));
      // Branch-and-bound: a partial SAD already above the best complete score cannot win.
      if (acc >= cutoff) return acc;
    }
  }
  return acc;
}

struct Vec { int dx = 0, dy = 0; };

// One global displacement at the coarsest proxy level prevents every local tile from repeating
// a wide search. Normalised correlation is insensitive to small residual exposure differences.
Vec globalShift(const Plane& ref, const Plane& alt) {
  if (ref.w != alt.w || ref.h != alt.h || ref.w < 24 || ref.h < 24) return {};
  const int search = std::min(12, std::max(1, std::min(ref.w, ref.h) / 4 - 2));
  const int step = std::max(2, std::min(ref.w, ref.h) / 96);
  double best = -2.0;
  Vec bestVec{};
  for (int dy = -search; dy <= search; ++dy) {
    for (int dx = -search; dx <= search; ++dx) {
      double sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
      int count = 0;
      for (int y = search + 2; y < ref.h - search - 2; y += step) {
        const int ay = y + dy;
        for (int x = search + 2; x < ref.w - search - 2; x += step) {
          const double a = ref.d[(size_t)y * ref.w + x];
          const double b = alt.d[(size_t)ay * alt.w + (x + dx)];
          sa += a; sb += b; saa += a * a; sbb += b * b; sab += a * b; ++count;
        }
      }
      if (count < 24) continue;
      const double cov = sab - sa * sb / count;
      const double va = saa - sa * sa / count;
      const double vb = sbb - sb * sb / count;
      const double den = std::sqrt(std::max(0.0, va * vb));
      const double score = den > 1e-12 ? cov / den : -2.0;
      if (score > best) { best = score; bestVec = {dx, dy}; }
    }
  }
  // A flat or textureless scene has no reliable registration vector; do not invent one.
  return best > 0.05 ? bestVec : Vec{};
}

// Coarse global + narrow local tile refinement. The previous implementation evaluated up to
// 112 candidate SADs per tile, at every level, for every non-reference RAW frame. The new search
// evaluates a single global proxy displacement, then 24/8/8 local candidates. The final full-size
// merge and per-tile motion rejection are unchanged.
// 3x3 component-wise median of the tile motion field. In clipped or flat areas block matching is ambiguous and
// neighbouring tiles pick different vectors; the resulting patchwork shows up as blocks and colour fringes.
void smoothVectors(std::vector<Vec>& v, int tx, int ty) {
  if (tx < 3 || ty < 3) return;
  std::vector<Vec> out(v);
  for (int j = 0; j < ty; ++j)
    for (int i = 0; i < tx; ++i) {
      int xs[9], ys[9], n = 0;
      for (int dj = -1; dj <= 1; ++dj)
        for (int di = -1; di <= 1; ++di) {
          const int jj = std::min(std::max(j + dj, 0), ty - 1), ii = std::min(std::max(i + di, 0), tx - 1);
          xs[n] = v[(size_t)jj * tx + ii].dx; ys[n] = v[(size_t)jj * tx + ii].dy; ++n;
        }
      std::nth_element(xs, xs + 4, xs + 9);
      std::nth_element(ys, ys + 4, ys + 9);
      out[(size_t)j * tx + i] = {xs[4], ys[4]};
    }
  v.swap(out);
}

std::vector<Vec> alignTiles(const Plane* const* pr, const Plane* const* pa, int tx, int ty, int threads) {
  std::vector<Vec> v((size_t)tx * ty);
  const int localRadius[3] = {1, 1, 2};
  const int margin = 2;
  const Vec global = globalShift(*pr[2], *pa[2]);
  parallelFor(ty, threads, [&](int j) {
    for (int i = 0; i < tx; ++i) {
      Vec cur = global;
      for (int lvl = 2; lvl >= 0; --lvl) {
        if (lvl < 2) { cur.dx *= 2; cur.dy *= 2; }
        const int s = kTile >> lvl;
        const int ox = (i * kTile) >> lvl, oy = (j * kTile) >> lvl;
        const int x0 = ox - margin, y0 = oy - margin, x1 = ox + s + margin, y1 = oy + s + margin;
        const int radius = localRadius[lvl];
        const int sampleStep = (lvl == 0) ? 2 : 1;
        float best = sad(*pr[lvl], *pa[lvl], x0, y0, x1, y1, cur.dx, cur.dy,
                         std::numeric_limits<float>::infinity(), sampleStep);
        Vec bv = cur;
        for (int dy = -radius; dy <= radius; ++dy)
          for (int dx = -radius; dx <= radius; ++dx) {
            if (!dx && !dy) continue;
            const float c = sad(*pr[lvl], *pa[lvl], x0, y0, x1, y1,
                                cur.dx + dx, cur.dy + dy, best * 0.995f, sampleStep);
            if (c < best * 0.995f) { best = c; bv = {cur.dx + dx, cur.dy + dy}; }
          }
        cur = bv;
      }
      v[(size_t)j * tx + i] = cur;
    }
  });
  return v;
}

}  // namespace

Status mergeToMosaic(const std::vector<const uint16_t*>& frames, const Params& p, Mosaic& out, Report* rep) {
  if (frames.size() < 2 || p.w < 64 || p.h < 64 || p.white <= 1.f) return Status::InvalidArgument;
  for (auto* f : frames) if (!f) return Status::InvalidArgument;
  if (!p.frameScale.empty() && p.frameScale.size() != frames.size()) return Status::InvalidArgument;
  const int W = p.w & ~1, H = p.h & ~1, stride = p.w;
  const int hw = W / 2, hh = H / 2;
  const int n = (int)frames.size();
  const int threads = std::max(1, p.threads);

  auto t0 = Clock::now();
  // Build the pyramids frame by frame, moving the half-resolution proxy into level 0 (no duplicate copies).
  std::vector<Plane> pyr[3];
  int ref = 0; double bestSharp = -1;
  try {
    for (int i = 0; i < n; ++i) {
      Plane pr0 = makeProxy(p, frames[i], W, H, stride, scaleAt(p, i));
      const double sh = sharpness(pr0);
      if (sh > bestSharp) { bestSharp = sh; ref = i; }
      Plane l1 = down2(pr0), l2 = down2(l1);
      pyr[0].push_back(std::move(pr0)); pyr[1].push_back(std::move(l1)); pyr[2].push_back(std::move(l2));
    }
  } catch (const std::bad_alloc&) { return Status::OutOfMemory; }
  {
    // In an exposure bracket the "sharpest" proxy is the darkest frame, because radiance normalisation
    // multiplies its noise. Aligning to and weighting against that frame gave shadows worse than a single
    // mid frame. Use the frame closest to the anchor exposure (scale 1) as the geometric reference instead.
    bool uniform = true;
    for (int i = 1; i < n; ++i) if (std::fabs(scaleAt(p, i) - scaleAt(p, 0)) > 1e-3f) uniform = false;
    if (!uniform) {
      double bestDist = 1e30;
      for (int i = 0; i < n; ++i) {
        const double dist = std::fabs(std::log((double)scaleAt(p, i)));
        if (dist < bestDist) { bestDist = dist; ref = i; }
      }
    }
  }
  const int tx = (hw + kTile - 1) / kTile, ty = (hh + kTile - 1) / kTile;
  std::vector<std::vector<Vec>> vec(n);
  const Plane* const pr[3] = {&pyr[0][ref], &pyr[1][ref], &pyr[2][ref]};
  for (int i = 0; i < n; ++i) {
    if (i == ref) { vec[i].assign((size_t)tx * ty, Vec()); continue; }
    const Plane* const pa[3] = {&pyr[0][i], &pyr[1][i], &pyr[2][i]};
    vec[i] = alignTiles(pr, pa, tx, ty, threads);
    smoothVectors(vec[i], tx, ty);
  }
  if (rep) {
    rep->referenceIndex = ref;
    rep->alignMs = msSince(t0);
    rep->frameShift.assign(n, {0, 0});
    for (int i = 0; i < n; ++i) {
      std::vector<int> xs, ys;
      for (auto& v : vec[i]) { xs.push_back(v.dx); ys.push_back(v.dy); }
      std::nth_element(xs.begin(), xs.begin() + xs.size() / 2, xs.end());
      std::nth_element(ys.begin(), ys.begin() + ys.size() / 2, ys.end());
      rep->frameShift[i] = {xs[xs.size() / 2] * 2, ys[ys.size() / 2] * 2};  // sensor pixels
    }
  }

  auto t1 = Clock::now();
  try { out.d.assign((size_t)W * H, 0.f); } catch (const std::bad_alloc&) { return Status::OutOfMemory; }
  out.w = W; out.h = H;
  std::vector<double> rejected(ty, 0.0), total(ty, 0.0);
  parallelFor(ty, threads, [&](int j) {
    constexpr int B = kTile + 2;  // tile plus a one-pixel border for the 3x3 disagreement average
    std::vector<float> dd((size_t)B * B);
    std::vector<float> sumV((size_t)4 * kTile * kTile), sumW((size_t)4 * kTile * kTile);
    std::vector<float> fbV((size_t)4 * kTile * kTile), fbS((size_t)4 * kTile * kTile);
    for (int i = 0; i < tx; ++i) {
      const int px0 = i * kTile, py0 = j * kTile;
      const int tw = std::min(kTile, hw - px0), th = std::min(kTile, hh - py0);
      const float refScale = scaleAt(p, ref);
      // fbV/fbS: the sample from the darkest (largest scale) frame, used where every frame clips.
      for (int y = 0; y < th; ++y)
        for (int x = 0; x < tw; ++x) {
          // The four samples of a Bayer cell share one clipping decision: if any colour clips, the cell is
          // excluded from this frame for all colours. Mixed R/G/B inclusion is what produced coloured edges.
          float cellFade = 1.f; bool clipped = false;
          float raws[4];
          for (int pos = 0; pos < 4; ++pos) {
            raws[pos] = normRaw(p, frames[ref], 2 * (px0 + x) + (pos & 1), 2 * (py0 + y) + (pos >> 1), stride);
            if (raws[pos] >= kSat) clipped = true;
            cellFade = std::min(cellFade, satFade(raws[pos]));
          }
          const float cellW = clipped ? 0.f : cellFade;
          for (int pos = 0; pos < 4; ++pos) {
            const size_t k = (size_t)pos * kTile * kTile + y * kTile + x;
            const float raw = raws[pos];
            const float r = raw * refScale;
            // Inverse-variance weights (variance of the radiance-normalised sample) give the best linear
            // unbiased estimate when frames have different exposures; equal exposures reduce to a plain mean.
            const float refVar0 = (p.noiseS[pos] * std::max(raw, 0.f) + p.noiseO[pos]) * refScale * refScale + 1e-8f;
            const float refW = cellW / refVar0;
            sumV[k] = r * refW;
            sumW[k] = refW;
            fbV[k] = r;
            fbS[k] = refScale;
          }
        }
      for (int f = 0; f < n; ++f) {
        if (f == ref) continue;
        const Vec v = vec[f][(size_t)j * tx + i];
        const float altScale = scaleAt(p, f);
        // Motion confidence is decided once per 2x2 Bayer cell from all four colour samples together and then
        // applied to R, G1, G2 and B alike. Deciding it per channel let one channel keep an alternate frame that
        // another channel rejected at a high-contrast edge, which is exactly what colour fringes are.
        for (int y = -1; y <= th; ++y)
          for (int x = -1; x <= tw; ++x) {
            const int rx = std::min(std::max(px0 + x, 0), hw - 1), ry = std::min(std::max(py0 + y, 0), hh - 1);
            const int qx = px0 + x + v.dx, qy = py0 + y + v.dy;
            float acc = 0.f; int cnt = 0;
            if (qx >= 0 && qy >= 0 && qx < hw && qy < hh) {
              for (int pos = 0; pos < 4; ++pos) {
                const int cx = pos & 1, cy = pos >> 1;
                const float rRaw = normRaw(p, frames[ref], 2 * rx + cx, 2 * ry + cy, stride);
                const float aRaw = normRaw(p, frames[f], 2 * qx + cx, 2 * qy + cy, stride);
                if (rRaw >= kSat || aRaw >= kSat) continue;  // clipped samples carry no motion information
                const float d = aRaw * altScale - rRaw * refScale;
                const float refVar = (p.noiseS[pos] * std::max(rRaw, 0.f) + p.noiseO[pos]) * refScale * refScale;
                const float altVar = (p.noiseS[pos] * std::max(aRaw, 0.f) + p.noiseO[pos]) * altScale * altScale;
                acc += d * d / (2.f * (refVar + altVar) + 1e-7f);
                ++cnt;
              }
            }
            dd[(size_t)(y + 1) * B + (x + 1)] = cnt ? acc / cnt : -1.f;  // mean chi-square per sample, -1 = no data
          }
        for (int y = 0; y < th; ++y)
          for (int x = 0; x < tw; ++x) {
            float acc = 0.f; int cnt = 0;
            for (int yy = 0; yy < 3; ++yy) for (int xx = 0; xx < 3; ++xx) {
              const float r = dd[(size_t)(y + yy) * B + (x + xx)];
              if (r >= 0.f) { acc += r; ++cnt; }
            }
            // No usable data at all (clipped everywhere): nothing contradicts the alternate frame.
            const float ratio = cnt ? acc / cnt : 0.f;
            const float confidence = std::exp(-0.5f * ratio / (p.rejectK * p.rejectK));
            const int qx = px0 + x + v.dx, qy = py0 + y + v.dy;
            const bool inside = qx >= 0 && qy >= 0 && qx < hw && qy < hh;
            if (!inside) { total[j] += 4; rejected[j] += 4; continue; }
            float aRaws[4], rRaws[4];
            bool anyClipped = false, refClipped = false;
            for (int pos = 0; pos < 4; ++pos) {
              aRaws[pos] = normRaw(p, frames[f], 2 * qx + (pos & 1), 2 * qy + (pos >> 1), stride);
              rRaws[pos] = normRaw(p, frames[ref], 2 * (px0 + x) + (pos & 1), 2 * (py0 + y) + (pos >> 1), stride);
              if (aRaws[pos] >= kSat) anyClipped = true;
              if (rRaws[pos] >= kSat) refClipped = true;
            }
            float cellFade = 1.f;
            for (int pos = 0; pos < 4; ++pos) {
              const float a = aRaws[pos] * altScale;
              const float lHat = refClipped ? a : rRaws[pos] * refScale;
              const float expectedAlt = std::min(1.f, std::max(lHat / altScale, 0.f));
              cellFade = std::min(cellFade, satFade(refClipped ? aRaws[pos] : expectedAlt));
            }
            for (int pos = 0; pos < 4; ++pos) {
              const size_t k = (size_t)pos * kTile * kTile + y * kTile + x;
              total[j] += 1;
              // The darkest frame is the last resort where every frame clips; remember its sample.
              if (altScale > fbS[k]) { fbV[k] = aRaws[pos] * altScale; fbS[k] = altScale; }
              if (anyClipped) { rejected[j] += 1; continue; }
              const float a = aRaws[pos] * altScale;
              const float lHat = refClipped ? a : rRaws[pos] * refScale;
              const float expectedAlt = std::min(1.f, std::max(lHat / altScale, 0.f));
              const float altVar = (p.noiseS[pos] * expectedAlt + p.noiseO[pos]) * altScale * altScale;
              if (confidence < 0.1f) rejected[j] += 1;
              const float wv = confidence * cellFade / (altVar + 1e-8f);
              sumV[k] += wv * a;
              sumW[k] += wv;
            }
          }
      }
      for (int pos = 0; pos < 4; ++pos)
        for (int y = 0; y < th; ++y)
          for (int x = 0; x < tw; ++x) {
            const size_t k = (size_t)pos * kTile * kTile + y * kTile + x;
            const int sx = 2 * (px0 + x) + (pos & 1), sy = 2 * (py0 + y) + (pos >> 1);
            // Clipped in every frame: use the darkest frame's sample (valid colours stay valid, clipped ones sit at
            // that frame's clip level). The renderer then clips all channels together, so such areas turn white
            // instead of purple.
            if (sumW[k] > 1e-8f) out.d[(size_t)sy * W + sx] = sumV[k] / sumW[k];
            else out.d[(size_t)sy * W + sx] = fbV[k];
          }
    }
  });
  if (rep) {
    rep->mergeMs = msSince(t1);
    double r = 0, t = 0; for (int j = 0; j < ty; ++j) { r += rejected[j]; t += total[j]; }
    rep->rejectedFraction = t > 0 ? r / t : 0;
  }
  return Status::Ok;
}

namespace {

// Malvar-He-Cutler demosaic of one pixel. Reads reflect at the borders with parity preserved.
struct Mos {
  const float* d; int w, h, cfa;
  float wb0, wb1, wb2, clipWb;
  float m(int x, int y) const {
    if (x < 0) x = -x;
    if (x >= w) x = 2 * (w - 1) - x;
    if (y < 0) y = -y;
    if (y >= h) y = 2 * (h - 1) - y;
    x = std::min(std::max(x, 0), w - 1); y = std::min(std::max(y, 0), h - 1);
    // White balance BEFORE demosaicing and clip all channels at the same level: a neutral edge then has equal
    // R, G and B on both sides, so interpolating across it cannot create colour. (Interpolating raw, unbalanced
    // channels turned a neutral window frame against clipped sky into purple and orange fringes.)
    const int col = colorAt(cfa, x, y);
    const float g = col == 0 ? wb0 : (col == 1 ? wb1 : wb2);
    return std::min(d[(size_t)y * w + x] * g, clipWb);
  }
};

void demosaicPixel(const Mos& s, int x, int y, float rgb[3]) {
  auto M = [&](int dx, int dy) { return s.m(x + dx, y + dy); };
  const int c = colorAt(s.cfa, x, y);
  const float c0 = M(0, 0);
  auto gAtRB = [&]() {
    return (-M(0, -2) + 2 * M(0, -1) - M(-2, 0) + 2 * M(-1, 0) + 4 * c0 + 2 * M(1, 0) - M(2, 0) + 2 * M(0, 1) - M(0, 2)) / 8.f;
  };
  auto otherAtRB = [&]() {  // R at B or B at R
    return (-1.5f * M(0, -2) + 2 * M(-1, -1) + 2 * M(1, -1) - 1.5f * M(-2, 0) + 6 * c0 - 1.5f * M(2, 0) + 2 * M(-1, 1) + 2 * M(1, 1) - 1.5f * M(0, 2)) / 8.f;
  };
  auto horizAtG = [&]() {  // colour that sits left/right of this green
    return (0.5f * M(0, -2) - M(-1, -1) - M(1, -1) - M(-2, 0) + 4 * M(-1, 0) + 5 * c0 + 4 * M(1, 0) - M(2, 0) - M(-1, 1) - M(1, 1) + 0.5f * M(0, 2)) / 8.f;
  };
  auto vertAtG = [&]() {   // colour that sits above/below this green
    return (0.5f * M(-2, 0) - M(-1, -1) - M(-1, 1) - M(0, -2) + 4 * M(0, -1) + 5 * c0 + 4 * M(0, 1) - M(0, 2) - M(1, -1) - M(1, 1) + 0.5f * M(2, 0)) / 8.f;
  };
  // The gradient correction of Malvar-He-Cutler overshoots on steps of 30x or more (a window frame against clipped
  // sky) and the overshoot is different in each channel, i.e. a coloured fringe. Every interpolated value is
  // therefore bounded by the nearest samples of its own colour (the bilinear neighbourhood).
  auto bound = [](float v, float a, float b2, float c2, float d) {
    const float lo = std::min(std::min(a, b2), std::min(c2, d)), hi = std::max(std::max(a, b2), std::max(c2, d));
    return std::min(std::max(v, lo), hi);
  };
  auto bound2 = [](float v, float a, float b2) { return std::min(std::max(v, std::min(a, b2)), std::max(a, b2)); };
  if (c == 0 || c == 2) {
    const int other = c == 0 ? 2 : 0;
    rgb[c] = c0;
    rgb[1] = bound(gAtRB(), M(-1, 0), M(1, 0), M(0, -1), M(0, 1));
    rgb[other] = bound(otherAtRB(), M(-1, -1), M(1, -1), M(-1, 1), M(1, 1));
  } else {
    rgb[1] = c0;
    if (colorAt(s.cfa, x + 1, y) == 0) {  // red left/right, blue above/below
      rgb[0] = bound2(horizAtG(), M(-1, 0), M(1, 0));
      rgb[2] = bound2(vertAtG(), M(0, -1), M(0, 1));
    } else {                               // blue left/right, red above/below
      rgb[2] = bound2(horizAtG(), M(-1, 0), M(1, 0));
      rgb[0] = bound2(vertAtG(), M(0, -1), M(0, 1));
    }
  }
}

inline float oetf(float v) {
  v = std::min(std::max(v, 0.f), 1.f);
  return v <= 0.0031308f ? 12.92f * v : 1.055f * std::pow(v, 1.f / 2.4f) - 0.055f;
}

}  // namespace

Status renderMosaic(const Mosaic& m, const Params& p, uint8_t* rgba, Report* rep) {
  if (!rgba || m.w < 64 || m.h < 64 || m.d.size() != (size_t)m.w * m.h) return Status::InvalidArgument;
  auto t0 = Clock::now();
  const int W = m.w, H = m.h;
  // Radiance above which the merge can no longer tell colours apart: the darkest bracket frame clips there.
  float maxScaleR = 1.f;
  for (size_t i = 0; i < p.frameScale.size(); ++i) maxScaleR = std::max(maxScaleR, std::clamp(p.frameScale[i], 0.015625f, 64.f));
  const float clipLevel = kSat * maxScaleR;
  const float clipWb = clipLevel * std::min(p.wb[0], std::min(p.wb[1], p.wb[2]));
  const Mos s{m.d.data(), W, H, p.cfa, p.wb[0], p.wb[1], p.wb[2], clipWb};
  // Low-resolution luminance of the merged mosaic drives a smooth shadow-lift gain map (cells of 16x16 sensor pixels).
  const int cell = 16, gx = (W + cell - 1) / cell, gy = (H + cell - 1) / cell;
  std::vector<float> base((size_t)gx * gy, 0.f), tmp((size_t)gx * gy, 0.f);
  for (int j = 0; j < gy; ++j)
    for (int i = 0; i < gx; ++i) {
      double acc = 0; int cnt = 0;
      for (int y = j * cell; y < std::min(H, (j + 1) * cell); ++y)
        for (int x = i * cell; x < std::min(W, (i + 1) * cell); ++x) {
          const int c = colorAt(p.cfa, x, y);
          acc += m.d[(size_t)y * W + x] * p.wb[c] * (c == 1 ? 0.5 : 0.25) * (c == 1 ? 1.0 : 1.0);
          ++cnt;
        }
      // Weights above give G 0.5 per sample but there are two G per four samples: normalise to mean luma.
      base[(size_t)j * gx + i] = (float)(acc / std::max(1, cnt) * 2.0);
    }
  for (int pass = 0; pass < 3; ++pass) {  // wide blur keeps the gain smooth so local contrast is untouched
    for (int j = 0; j < gy; ++j)
      for (int i = 0; i < gx; ++i) {
        float a = 0; int c = 0;
        for (int dj = -1; dj <= 1; ++dj) for (int di = -1; di <= 1; ++di) {
          int jj = std::min(std::max(j + dj, 0), gy - 1), ii = std::min(std::max(i + di, 0), gx - 1);
          a += base[(size_t)jj * gx + ii]; ++c;
        }
        tmp[(size_t)j * gx + i] = a / c;
      }
    base.swap(tmp);
  }
  const float target = 0.22f, expo = std::max(0.05f, p.exposureGain);
  const float expn = 0.5f * std::min(std::max(p.shadowLift, 0.f), 1.f);
  std::vector<float> gain((size_t)gx * gy);
  for (size_t k = 0; k < gain.size(); ++k) {
    const float lum = std::max(base[k] * expo, 0.01f);
    gain[k] = lum < target ? std::min(4.f, std::pow(target / lum, expn)) : 1.f;
  }
  auto gainAt = [&](int x, int y) {
    const float fx = (x + 0.5f) / cell - 0.5f, fy = (y + 0.5f) / cell - 0.5f;
    int i0 = (int)std::floor(fx), j0 = (int)std::floor(fy);
    const float ax = fx - i0, ay = fy - j0;
    auto g = [&](int i, int j) { i = std::min(std::max(i, 0), gx - 1); j = std::min(std::max(j, 0), gy - 1); return gain[(size_t)j * gx + i]; };
    return (1 - ay) * ((1 - ax) * g(i0, j0) + ax * g(i0 + 1, j0)) + ay * ((1 - ax) * g(i0, j0 + 1) + ax * g(i0 + 1, j0 + 1));
  };

  // Black point from the darkest 0.5% of the smoothed cell luminance: lifts a haze or residual pedestal so shadows
  // reach black, but never more than 1% linear (about 11% encoded) so real shadow detail is kept.
  float blackLin = 0.f;
  {
    std::vector<float> sorted(base);
    std::sort(sorted.begin(), sorted.end());
    const float p05 = sorted[std::min(sorted.size() - 1, sorted.size() / 200)] * expo;
    blackLin = std::min(0.010f, std::max(0.f, p05 * 0.6f));
  }
  constexpr int kMargin = 3;  // rows needed by the 5x5 chroma filter and the 3x3 sharpen
  const int strip = 64, nstrips = (H + strip - 1) / strip;
  const float sh = std::min(std::max(p.sharpen, 0.f), 1.f) * 0.8f;
  parallelFor(nstrips, std::max(1, p.threads), [&](int sIdx) {
    const int y0 = sIdx * strip, y1 = std::min(H, y0 + strip);
    const int r0 = std::max(0, y0 - kMargin), r1 = std::min(H, y1 + kMargin);
    const int rows = r1 - r0;
    static thread_local std::vector<float> buf;
    static thread_local std::vector<float> dn;
    buf.resize((size_t)rows * W * 3);
    dn.resize((size_t)rows * W * 3);
    for (int y = r0; y < r1; ++y)
      for (int x = 0; x < W; ++x) {
        float c[3]; demosaicPixel(s, x, y, c);
        // Signed arithmetic until after the colour matrix: clamping negative noise before white balance turns the
        // zero-mean noise of the amplified red and blue channels into a positive bias, i.e. a purple cast in shadows.
        // c is already white balanced and clipped at one common level (see Mos::m), so pixels above the clip
        // level are neutral, never purple.
        const float cam[3] = {c[0], c[1], c[2]};
        float lin[3];
        for (int k = 0; k < 3; ++k) lin[k] = p.ccm[k * 3] * cam[0] + p.ccm[k * 3 + 1] * cam[1] + p.ccm[k * 3 + 2] * cam[2];
        // Highlights: a clipped green channel makes bright areas magenta. Where any raw channel is near full scale,
        // blend towards the brightest channel (a neutral highlight) instead of trusting the colour.
        const float rawMax = std::max(c[0], std::max(c[1], c[2]));
        if (rawMax > 0.85f * clipWb) {
          const float t = std::min(1.f, (rawMax - 0.85f * clipWb) / (0.12f * clipWb));
          const float top = std::max(lin[0], std::max(lin[1], lin[2]));
          for (int k = 0; k < 3; ++k) lin[k] += t * (top - lin[k]);
        }
        const float g = expo * gainAt(x, y);
        float* o = &buf[((size_t)(y - r0) * W + x) * 3];
        for (int k = 0; k < 3; ++k) {
          const float adj = std::max(0.f, (lin[k] - blackLin) / (1.f - blackLin));
          const float v = oetf(adj * g);
          // S-curve in the display domain: more mid contrast, black and white untouched.
          const float sm = v * v * (3.f - 2.f * v);
          o[k] = v + 0.32f * (sm - v);
        }
      }
    // Edge-aware chroma denoise (5x5, weights from luma difference): removes coloured speckle without smearing
    // colour across edges. Stronger in shadows where chroma noise is worst. Luma and chroma planes are computed
    // once per strip so the 25-tap loop only reads arrays.
    static thread_local std::vector<float> lumaP, cbP, crP;
    lumaP.resize((size_t)rows * W); cbP.resize((size_t)rows * W); crP.resize((size_t)rows * W);
    for (int y = r0; y < r1; ++y)
      for (int x = 0; x < W; ++x) {
        const float* q = &buf[((size_t)(y - r0) * W + x) * 3];
        const size_t i = (size_t)(y - r0) * W + x;
        lumaP[i] = 0.2126f * q[0] + 0.7152f * q[1] + 0.0722f * q[2];
        cbP[i] = q[2] - lumaP[i];
        crP[i] = q[0] - lumaP[i];
      }
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < W; ++x) {
        const size_t ic = (size_t)(y - r0) * W + x;
        const float y0l = lumaP[ic];
        float sumCb = 0.f, sumCr = 0.f, sumW = 0.f;
        float lo = y0l, hi = y0l;
        for (int dy = -2; dy <= 2; ++dy) {
          const int yy = std::min(std::max(y + dy, r0), r1 - 1);
          const float* ly = &lumaP[(size_t)(yy - r0) * W];
          const float* cby = &cbP[(size_t)(yy - r0) * W];
          const float* cry = &crP[(size_t)(yy - r0) * W];
          for (int dx = -2; dx <= 2; ++dx) {
            const int xx = std::min(std::max(x + dx, 0), W - 1);
            const float dY = ly[xx] - y0l;
            lo = std::min(lo, ly[xx]); hi = std::max(hi, ly[xx]);
            const float w = 1.f / (1.f + dY * dY * 140.f);  // Cauchy weight, about 0.06 luma tolerance
            sumCb += w * cby[xx]; sumCr += w * cry[xx]; sumW += w;
          }
        }
        // Strong luminance edges (a window frame against the sky) are where Bayer sampling leaves false colour,
        // so chroma there is smoothed fully, in addition to the darkness-driven strength used for shadow noise.
        const float edgeStrength = std::min(1.f, (hi - lo) * 3.f);
        const float strength = std::max(edgeStrength, std::min(1.f, std::max(0.35f, 1.15f - 1.2f * y0l)));
        // False-colour suppression: a luminance step of more than ~30% inside the 5x5 window cannot be resolved
        // into colour by a Bayer sensor, so chroma fades out there (to 15%) instead of showing purple/orange rims.
        const float keep = std::min(1.f, std::max(0.15f, 1.65f - 2.1f * (hi - lo)));
        const float cb = (cbP[ic] + strength * (sumCb / sumW - cbP[ic])) * keep;
        const float cr = (crP[ic] + strength * (sumCr / sumW - crP[ic])) * keep;
        float* o = &dn[ic * 3];
        o[0] = y0l + cr;
        o[2] = y0l + cb;
        o[1] = (y0l - 0.2126f * o[0] - 0.0722f * o[2]) / 0.7152f;
      }
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < W; ++x) {
        const float* c = &dn[((size_t)(y - r0) * W + x) * 3];
        float out[3] = {c[0], c[1], c[2]};
        if (sh > 0.f) {
          auto lumaAt = [&](int xx, int yy) {
            xx = std::min(std::max(xx, 0), W - 1); yy = std::min(std::max(yy, y0), y1 - 1);
            const float* q = &dn[((size_t)(yy - r0) * W + xx) * 3];
            return 0.2126f * q[0] + 0.7152f * q[1] + 0.0722f * q[2];
          };
          const float centre = lumaAt(x, y);
          const float blur = (4 * centre + 2 * (lumaAt(x - 1, y) + lumaAt(x + 1, y) + lumaAt(x, y - 1) + lumaAt(x, y + 1)) +
                              lumaAt(x - 1, y - 1) + lumaAt(x + 1, y - 1) + lumaAt(x - 1, y + 1) + lumaAt(x + 1, y + 1)) / 16.f;
          const float delta = std::min(0.06f, std::max(-0.06f, (centre - blur) * sh));
          for (int k = 0; k < 3; ++k) out[k] += delta;
        }
        uint8_t* q = &rgba[((size_t)y * W + x) * 4];
        for (int k = 0; k < 3; ++k) q[k] = (uint8_t)std::lround(std::min(std::max(out[k], 0.f), 1.f) * 255.f);
        q[3] = 255;
      }
  });
  if (rep) rep->renderMs = msSince(t0);
  return Status::Ok;
}

}  // namespace titanhdr
