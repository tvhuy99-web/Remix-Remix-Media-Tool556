#include <jni.h>
#include <phonon.h>
#include <algorithm>
#include <cmath>
#include <new>

namespace {
constexpr int kRate = 48000;
constexpr int kBlock = 512;
constexpr int kMaxInput = 2 * kRate;
constexpr int kMaxTailBlocks = 128;
struct TrialRenderer {
    IPLContext context = nullptr;
    IPLHRTF hrtf = nullptr;
    IPLBinauralEffect effect = nullptr;
    IPLAudioBuffer mono{}, stereo{};
    float interleaved[kBlock * 2]{};
    ~TrialRenderer() {
        if (effect) iplBinauralEffectRelease(&effect);
        if (context) {
            if (mono.data) iplAudioBufferFree(context, &mono);
            if (stereo.data) iplAudioBufferFree(context, &stereo);
        }
        if (hrtf) iplHRTFRelease(&hrtf);
        if (context) iplContextRelease(&context);
    }
    bool init(const char* path) {
        IPLContextSettings cs{};
        cs.version = STEAMAUDIO_VERSION;
        cs.simdLevel = IPL_SIMDLEVEL_NEON;
        if (iplContextCreate(&cs, &context) != IPL_STATUS_SUCCESS || !context) return false;
        IPLAudioSettings as{};
        as.samplingRate = kRate;
        as.frameSize = kBlock;
        IPLHRTFSettings hs{};
        hs.type = path && *path ? IPL_HRTFTYPE_SOFA : IPL_HRTFTYPE_DEFAULT;
        hs.sofaFileName = hs.type == IPL_HRTFTYPE_SOFA ? path : nullptr;
        hs.volume = 1.f;
        hs.normType = hs.type == IPL_HRTFTYPE_SOFA ? IPL_HRTFNORMTYPE_RMS : IPL_HRTFNORMTYPE_NONE;
        if (iplHRTFCreate(context, &as, &hs, &hrtf) != IPL_STATUS_SUCCESS || !hrtf) return false;
        IPLBinauralEffectSettings bs{};
        bs.hrtf = hrtf;
        return iplBinauralEffectCreate(context, &as, &bs, &effect) == IPL_STATUS_SUCCESS && effect &&
            iplAudioBufferAllocate(context, 1, kBlock, &mono) == IPL_STATUS_SUCCESS &&
            iplAudioBufferAllocate(context, 2, kBlock, &stereo) == IPL_STATUS_SUCCESS;
    }
    bool writeBlock(JNIEnv* env, jfloatArray out, int& written) {
        if (written > env->GetArrayLength(out) - kBlock * 2) return false;
        for (int i = 0; i < kBlock; ++i) {
            for (int c = 0; c < 2; ++c) {
                const float s = stereo.data[c][i];
                if (!std::isfinite(s) || std::fabs(s) > 1e6f) return false;
                interleaved[2*i+c] = s;
            }
        }
        env->SetFloatArrayRegion(out, written, kBlock * 2, interleaved);
        if (env->ExceptionCheck()) return false;
        written += kBlock * 2;
        return true;
    }
    void clearOutput() {
        for (int c = 0; c < 2; ++c) std::fill_n(stereo.data[c], kBlock, 0.f);
    }
    int render(JNIEnv* env, jfloatArray in, jfloatArray out, float azimuth, float elevation) {
        if (!in || !out || !std::isfinite(azimuth) || !std::isfinite(elevation) ||
            azimuth < -180.f || azimuth > 180.f || elevation < -90.f || elevation > 90.f) return -1;
        const int frames = env->GetArrayLength(in);
        if (frames <= 0 || frames > kMaxInput) return -1;
        iplBinauralEffectReset(effect);
        constexpr float rad = 3.14159265358979323846f / 180.f;
        const float a = azimuth * rad, e = elevation * rad;
        IPLBinauralEffectParams bp{};
        // Steam coordinate space: front -Z, right +X, up +Y.
        bp.direction = {std::sin(a) * std::cos(e), std::sin(e), -std::cos(a) * std::cos(e)};
        bp.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        bp.spatialBlend = 1.f;
        bp.hrtf = hrtf;
        int written = 0;
        IPLAudioEffectState state = IPL_AUDIOEFFECTSTATE_TAILCOMPLETE;
        for (int pos = 0; pos < frames; pos += kBlock) {
            std::fill_n(mono.data[0], kBlock, 0.f);
            const int count = std::min(kBlock, frames - pos);
            env->GetFloatArrayRegion(in, pos, count, mono.data[0]);
            if (env->ExceptionCheck()) return -1;
            for (int i = 0; i < count; ++i)
                if (!std::isfinite(mono.data[0][i]) || std::fabs(mono.data[0][i]) > 1.f) return -1;
            clearOutput();
            state = iplBinauralEffectApply(effect, &bp, &mono, &stereo);
            if (!writeBlock(env, out, written)) return -1;
        }
        // Preserve the last padded block and drain the actual SDK tail; no fades,
        // per-ear normalization, or artificial delay compensation.
        for (int n = 0; state == IPL_AUDIOEFFECTSTATE_TAILREMAINING && n < kMaxTailBlocks; ++n) {
            clearOutput();
            state = iplBinauralEffectGetTail(effect, &stereo);
            if (!writeBlock(env, out, written)) return -1;
        }
        return state == IPL_AUDIOEFFECTSTATE_TAILCOMPLETE ? written : -1;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_HrtfTrialNative_nativeCreate(
    JNIEnv* env, jobject, jstring path) {
    const char* chars = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    if (path && !chars) return 0;
    auto* renderer = new (std::nothrow) TrialRenderer();
    const bool ok = renderer && renderer->init(chars);
    if (chars) env->ReleaseStringUTFChars(path, chars);
    if (!ok) { delete renderer; return 0; }
    return reinterpret_cast<jlong>(renderer);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_HrtfTrialNative_nativeRender(
    JNIEnv* env, jobject, jlong handle, jfloatArray input, jfloatArray output,
    jfloat azimuth, jfloat elevation) {
    auto* renderer = reinterpret_cast<TrialRenderer*>(handle);
    return renderer ? renderer->render(env, input, output, azimuth, elevation) : -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_HrtfTrialNative_nativeDestroy(
    JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<TrialRenderer*>(handle);
}
