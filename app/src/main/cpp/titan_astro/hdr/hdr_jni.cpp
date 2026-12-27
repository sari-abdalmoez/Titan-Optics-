// JNI bridge for the RAW burst merge. Frames arrive as headerless little-endian uint16 files (w*h samples each);
// the result is written straight into an ARGB_8888 Android Bitmap so no second full-size buffer is needed.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <cstdio>
#include <cmath>
#include <new>
#include <string>
#include <vector>
#include <utility>
#include <sys/mman.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include "hdr_merge.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "TitanHdrNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "TitanHdrNative", __VA_ARGS__)

namespace {
struct ReadOnlyMap {
  int fd = -1;
  void* address = MAP_FAILED;
  size_t bytes = 0;
  ReadOnlyMap() = default;
  ReadOnlyMap(const ReadOnlyMap&) = delete;
  ReadOnlyMap& operator=(const ReadOnlyMap&) = delete;
  ReadOnlyMap(ReadOnlyMap&& other) noexcept : fd(other.fd), address(other.address), bytes(other.bytes) {
    other.fd = -1; other.address = MAP_FAILED; other.bytes = 0;
  }
  ReadOnlyMap& operator=(ReadOnlyMap&& other) noexcept {
    if (this != &other) {
      release(); fd = other.fd; address = other.address; bytes = other.bytes;
      other.fd = -1; other.address = MAP_FAILED; other.bytes = 0;
    }
    return *this;
  }
  ~ReadOnlyMap() { release(); }
  void release() {
    if (address != MAP_FAILED && address != nullptr) munmap(address, bytes);
    if (fd >= 0) close(fd);
    fd = -1; address = MAP_FAILED; bytes = 0;
  }
  bool openExact(const char* path, size_t expectedBytes) {
    fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < 0 || (size_t)st.st_size != expectedBytes) return false;
    bytes = expectedBytes;
    address = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
    return address != MAP_FAILED && address != nullptr;
  }
  const uint16_t* samples() const { return static_cast<const uint16_t*>(address); }
};

bool readFloats(JNIEnv* env, jfloatArray a, float* dst, int n) {
  if (!a || env->GetArrayLength(a) < n) return false;
  env->GetFloatArrayRegion(a, 0, n, dst);
  return true;
}
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_titan_optics_hdr_HdrRawNative_nativeMerge(JNIEnv* env, jclass, jobjectArray paths, jint w, jint h, jint cfa,
    jfloatArray black, jfloat white, jfloatArray wb, jfloatArray ccm, jfloatArray noiseS, jfloatArray noiseO,
    jfloatArray frameScales, jfloat shadowLift, jfloat sharpen, jint threads, jint upSide, jfloatArray faces,
    jint quality, jobject bitmap) {
  jint out[6] = {1, 0, 0, 0, 0, 0};
  auto result = [&]() { jintArray r = env->NewIntArray(6); if (r) env->SetIntArrayRegion(r, 0, 6, out); return r; };
  try {
    titanhdr::Params p;
    p.w = w; p.h = h; p.cfa = cfa; p.white = white; p.shadowLift = shadowLift;
    p.sharpen = sharpen; p.threads = threads;
    p.upSide = upSide < 0 || upSide > 3 ? 0 : upSide;
    p.quality = quality <= 0 ? 0 : 1;
    if (faces) {  // x0,y0,x1,y1 per face, normalised to the raster; at most 8 faces
      const jsize nf = std::min<jsize>(env->GetArrayLength(faces), 32);
      p.faces.resize((size_t)nf);
      if (nf > 0) env->GetFloatArrayRegion(faces, 0, nf, p.faces.data());
      for (float& v : p.faces) if (!(v >= 0.f && v <= 1.f)) v = 0.f;
    }
    if (!readFloats(env, black, p.black, 4) || !readFloats(env, wb, p.wb, 3) || !readFloats(env, ccm, p.ccm, 9) ||
        !readFloats(env, noiseS, p.noiseS, 4) || !readFloats(env, noiseO, p.noiseO, 4) || !paths || !frameScales) return result();
    const jsize n = env->GetArrayLength(paths);
    if (n < 3 || w < 64 || h < 64 || env->GetArrayLength(frameScales) != n) return result();
    p.frameScale.resize((size_t)n);
    env->GetFloatArrayRegion(frameScales, 0, n, p.frameScale.data());
    for (float scale : p.frameScale) if (!std::isfinite(scale) || scale <= 0.f) return result();
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || (int)info.width != (w & ~1) || (int)info.height != (h & ~1) ||
        info.stride != info.width * 4) {
      LOGE("bitmap mismatch: %ux%u stride=%u format=%d expected %dx%d", info.width, info.height, info.stride, info.format, w & ~1, h & ~1);
      return result();
    }
    // RAW frames are stored as tightly packed uint16 files. Memory-map them read-only instead of
    // copying every full frame into a second native vector. This materially lowers peak RAM for
    // multi-frame 12 MP bursts on mid-range phones and lets the OS reclaim cold pages.
    const size_t expectedBytes = (size_t)w * (size_t)h * sizeof(uint16_t);
    std::vector<ReadOnlyMap> maps;
    maps.reserve((size_t)n);
    std::vector<const uint16_t*> ptrs;
    ptrs.reserve((size_t)n);
    for (jsize i = 0; i < n; ++i) {
      jstring js = (jstring)env->GetObjectArrayElement(paths, i);
      if (!js) { out[0] = 3; return result(); }
      const char* path = env->GetStringUTFChars(js, nullptr);
      ReadOnlyMap map;
      const bool opened = path && map.openExact(path, expectedBytes);
      if (path) env->ReleaseStringUTFChars(js, path);
      env->DeleteLocalRef(js);
      if (!opened) {
        LOGE("cannot map RAW frame %d or file size does not match expected %zu bytes", (int)i, expectedBytes);
        out[0] = 4; return result();
      }
      ptrs.push_back(map.samples());
      maps.emplace_back(std::move(map));
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return result();
    titanhdr::Report rep;
    const titanhdr::Status st = titanhdr::mergeBurst(ptrs, p, (uint8_t*)pixels, &rep);
    AndroidBitmap_unlockPixels(env, bitmap);
    out[0] = (jint)st; out[1] = rep.referenceIndex; out[2] = (jint)rep.alignMs; out[3] = (jint)rep.mergeMs;
    out[4] = (jint)rep.renderMs; out[5] = (jint)(rep.rejectedFraction * 1000);
    LOGI("merge status=%d frames=%d ref=%d align=%dms merge=%dms render=%dms rejected=%d/1000", out[0], (int)n, out[1], out[2], out[3], out[4], out[5]);
  } catch (const std::bad_alloc&) {
    LOGE("out of native memory"); out[0] = 2;
  } catch (...) {
    LOGE("unexpected native exception"); out[0] = 5;
  }
  return result();
}
