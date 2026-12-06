#include <jni.h>
#include <phonon.h>
#include <algorithm>
#include <cmath>
#include <string>

namespace {
constexpr int kFrames = 512;
constexpr int kMaxTailBlocks = 128;

struct Probe {
    IPLContext context = nullptr;
    IPLHRTF hrtf = nullptr;
    IPLBinauralEffect direct = nullptr;
    IPLAmbisonicsDecodeEffect ambi = nullptr;
    IPLAudioBuffer mono{}, stereo{}, field{};
    ~Probe() {
        if (ambi) iplAmbisonicsDecodeEffectRelease(&ambi);
        if (direct) iplBinauralEffectRelease(&direct);
        if (context) {
            if (field.data) iplAudioBufferFree(context, &field);
            if (stereo.data) iplAudioBufferFree(context, &stereo);
            if (mono.data) iplAudioBufferFree(context, &mono);
        }
        if (hrtf) iplHRTFRelease(&hrtf);
        if (context) iplContextRelease(&context);
    }
    static void zero(IPLAudioBuffer& b) {
        for (int c = 0; c < b.numChannels; ++c)
            std::fill_n(b.data[c], b.numSamples, 0.f);
    }
    bool measure(double& left, double& right) {
        for (int c = 0; c < 2; ++c) {
            double& sum = c == 0 ? left : right;
            for (int i = 0; i < stereo.numSamples; ++i) {
                const float s = stereo.data[c][i];
                if (!std::isfinite(s) || std::fabs(s) > 1e6f) return false;
                sum += static_cast<double>(s) * s;
            }
        }
        return true;
    }

    const char* run(const char* path, int rate, bool checkAmbisonics) {
        IPLContextSettings cs{};
        cs.version = STEAMAUDIO_VERSION;
        cs.simdLevel = IPL_SIMDLEVEL_NEON;
        if (iplContextCreate(&cs, &context) != IPL_STATUS_SUCCESS || !context)
            return "Steam Audio context creation failed";
        IPLAudioSettings as{};
        as.samplingRate = rate;
        as.frameSize = kFrames;
        IPLHRTFSettings hs{};
        hs.type = path && *path ? IPL_HRTFTYPE_SOFA : IPL_HRTFTYPE_DEFAULT;
        hs.sofaFileName = hs.type == IPL_HRTFTYPE_SOFA ? path : nullptr;
        hs.volume = 1.f;
        hs.normType = hs.type == IPL_HRTFTYPE_SOFA ? IPL_HRTFNORMTYPE_RMS : IPL_HRTFNORMTYPE_NONE;
        if (iplHRTFCreate(context, &as, &hs, &hrtf) != IPL_STATUS_SUCCESS || !hrtf)
            return "SOFA rejected by Steam Audio (unsupported or invalid HRIR)";
        if (iplAudioBufferAllocate(context, 1, kFrames, &mono) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context, 2, kFrames, &stereo) != IPL_STATUS_SUCCESS)
            return "Could not allocate validation buffers";
        IPLBinauralEffectSettings ds{};
        ds.hrtf = hrtf;
        if (iplBinauralEffectCreate(context, &as, &ds, &direct) != IPL_STATUS_SUCCESS || !direct)
            return "Could not create binaural effect";
        // Front is -Z, right +X and up +Y. Exercise both interpolation and tail.
        const IPLVector3 dirs[] = {
            {0,0,-1},{0.70710678f,0,-0.70710678f},{1,0,0},
            {0.70710678f,0,0.70710678f},{0,0,1},{-0.70710678f,0,0.70710678f},
            {-1,0,0},{-0.70710678f,0,-0.70710678f},
            {0,0.70710678f,-0.70710678f},{0,-0.70710678f,-0.70710678f},
            {0,0.70710678f,0.70710678f},{0,-0.70710678f,0.70710678f},{0,1,0},{0,-1,0}
        };
        double allL = 0, allR = 0;
        for (const auto& dir : dirs) {
            iplBinauralEffectReset(direct);
            zero(mono); zero(stereo);
            mono.data[0][kFrames - 1] = .1f;
            IPLBinauralEffectParams dp{};
            dp.direction = dir;
            dp.hrtf = hrtf;
            dp.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
            dp.spatialBlend = 1.f;
            auto state = iplBinauralEffectApply(direct, &dp, &mono, &stereo);
            double l = 0, r = 0;
            if (!measure(l, r)) return "Non-finite binaural response";
            for (int n = 0; state == IPL_AUDIOEFFECTSTATE_TAILREMAINING && n < kMaxTailBlocks; ++n) {
                zero(stereo);
                state = iplBinauralEffectGetTail(direct, &stereo);
                if (!measure(l, r)) return "Non-finite binaural tail";
            }
            if (state != IPL_AUDIOEFFECTSTATE_TAILCOMPLETE) return "Binaural tail exceeds validation limit";
            if (l + r < 1e-14) return "Silent response in a tested direction";
            allL += l; allR += r;
        }
        if (allL < 1e-14 || allR < 1e-14) return "Missing left or right response";
        if (!checkAmbisonics) return nullptr;

        IPLAmbisonicsDecodeEffectSettings ads{};
        ads.hrtf = hrtf;
        ads.maxOrder = 3;
        ads.speakerLayout.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
        if (iplAmbisonicsDecodeEffectCreate(context, &as, &ads, &ambi) != IPL_STATUS_SUCCESS || !ambi)
            return "Could not create order-3 Ambisonics decoder";
        if (iplAudioBufferAllocate(context, 16, kFrames, &field) != IPL_STATUS_SUCCESS)
            return "Could not allocate Ambisonics validation buffer";
        // Mixed order-1/2 cases, then individually excite every degree-3
        // coefficient with no lower-order signal to mask a missing decoder.
        for (int trial = 0; trial < 9; ++trial) {
            const int order = trial < 2 ? trial + 1 : 3;
            iplAmbisonicsDecodeEffectReset(ambi);
            zero(field); zero(stereo);
            if (order < 3) {
                field.data[0][kFrames - 1] = .1f;
                field.data[1][kFrames - 1] = .035f;
                if (order == 2) field.data[4][kFrames - 1] = .02f;
            } else {
                field.data[9 + trial - 2][kFrames - 1] = .1f;
            }
            IPLAmbisonicsDecodeEffectParams ap{};
            ap.order = order;
            ap.hrtf = hrtf;
            ap.binaural = IPL_TRUE;
            ap.orientation.right = {1,0,0};
            ap.orientation.up = {0,1,0};
            ap.orientation.ahead = {0,0,-1};
            IPLAudioBuffer view = field;
            view.numChannels = (order + 1) * (order + 1);
            auto state = iplAmbisonicsDecodeEffectApply(ambi, &ap, &view, &stereo);
            double l = 0, r = 0;
            if (!measure(l, r)) return "Non-finite Ambisonics output";
            for (int n = 0; state == IPL_AUDIOEFFECTSTATE_TAILREMAINING && n < kMaxTailBlocks; ++n) {
                zero(stereo);
                state = iplAmbisonicsDecodeEffectGetTail(ambi, &stereo);
                if (!measure(l, r)) return "Non-finite Ambisonics tail";
            }
            if (state != IPL_AUDIOEFFECTSTATE_TAILCOMPLETE ||
                (order < 3 ? (l < 1e-14 || r < 1e-14) : l + r < 1e-16))
                return "Invalid Ambisonics response or tail";
        }
        return nullptr;
    }
};
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_aistudio_mediatool_core_spatial_SofaNativeProbe_nativeValidate(
    JNIEnv* env, jobject, jstring path, jint rate, jboolean ambisonics) {
    const char* chars = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    if (path && !chars) return nullptr; // JVM has a pending exception.
    const char* error = nullptr;
    {
        // The native target is compiled with -fno-exceptions. SDK status codes
        // are checked at each stage, and the stack owner releases all handles.
        Probe probe;
        error = probe.run(chars, rate, ambisonics == JNI_TRUE);
    }
    if (chars) env->ReleaseStringUTFChars(path, chars);
    return error ? env->NewStringUTF(error) : nullptr;
}
