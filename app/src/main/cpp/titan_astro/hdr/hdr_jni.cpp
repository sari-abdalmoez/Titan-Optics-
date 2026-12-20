// JNI bridge for the RAW burst merge. Frames arrive as headerless little-endian uint16 files (w*h samples each);
// the result is written straight into an ARGB_8888 Android Bitmap so no second full-size buffer is needed.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cstdio>
#include <cmath>
#include <new>
#include <string>
#include <vector>
#include "hdr_merge.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "TitanHdrNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "TitanHdrNative", __VA_ARGS__)

namespace {
bool readFloats(JNIEnv* env, jfloatArray a, float* dst, int n) {
  if (!a || env->GetArrayLength(a) < n) return false;
  env->GetFloatArrayRegion(a, 0, n, dst);
  return true;
}
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_titan_optics_hdr_HdrRawNative_nativeMerge(JNIEnv* env, jclass, jobjectArray paths, jint w, jint h, jint cfa,
    jfloatArray black, jfloat white, jfloatArray wb, jfloatArray ccm, jfloatArray noiseS, jfloatArray noiseO,
    jfloatArray frameScales, jfloat shadowLift, jfloat sharpen, jint threads, jobject bitmap) {
  jint out[6] = {1, 0, 0, 0, 0, 0};
  auto result = [&]() { jintArray r = env->NewIntArray(6); if (r) env->SetIntArrayRegion(r, 0, 6, out); return r; };
  try {
    titanhdr::Params p;
    p.w = w; p.h = h; p.cfa = cfa; p.white = white; p.shadowLift = shadowLift;
    p.sharpen = sharpen; p.threads = threads;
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
    std::vector<std::vector<uint16_t>> data;
    data.reserve(n);
    for (jsize i = 0; i < n; ++i) {
      jstring js = (jstring)env->GetObjectArrayElement(paths, i);
      const char* path = env->GetStringUTFChars(js, nullptr);
      FILE* f = path ? std::fopen(path, "rb") : nullptr;
      if (path) env->ReleaseStringUTFChars(js, path);
      env->DeleteLocalRef(js);
      if (!f) { LOGE("cannot open frame %d", (int)i); out[0] = 3; return result(); }
      data.emplace_back((size_t)w * h);
      const size_t got = std::fread(data.back().data(), sizeof(uint16_t), (size_t)w * h, f);
      std::fclose(f);
      if (got != (size_t)w * h) { LOGE("frame %d truncated (%zu of %d samples)", (int)i, got, w * h); out[0] = 4; return result(); }
    }
    std::vector<const uint16_t*> ptrs;
    for (auto& d : data) ptrs.push_back(d.data());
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
