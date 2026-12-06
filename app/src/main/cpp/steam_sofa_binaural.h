#pragma once

#include <phonon.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <string>
#include <vector>

namespace mediatool_openal {

/**
 * Lightweight Steam Audio SOFA HRTF direct-binaural processor bank shared by
 * Modes 1 (Full Mix), 3 (Multi-Layer), and 4 (Multi-Speaker).
 *
 * When a user loads a custom `.sofa` file, this bank renders per-speaker direct
 * binaural audio using Steam Audio's IPLBinauralEffect while OpenAL Soft renders
 * wet EFX EAX Reverb / Echo / Chorus in parallel. If no `.sofa` file is set or
 * loading fails, [isLoaded()] stays false and the caller seamlessly uses OpenAL
 * Soft's built-in HRTF.
 */
class SteamSofaBinauralBank {
public:
    SteamSofaBinauralBank() = default;
    ~SteamSofaBinauralBank() { clear(); }

    SteamSofaBinauralBank(const SteamSofaBinauralBank&) = delete;
    SteamSofaBinauralBank& operator=(const SteamSofaBinauralBank&) = delete;

    bool init(int sampleRate, int frameSize, int numSources, const std::string& sofaPath) {
        clear();
        if (sofaPath.empty() || sampleRate < 8000 || frameSize < 128 || numSources <= 0) {
            return false;
        }

        sampleRate_ = sampleRate;
        frameSize_ = frameSize;
        numSources_ = numSources;

        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        ctxSettings.simdLevel = IPL_SIMDLEVEL_NEON;
        if (iplContextCreate(&ctxSettings, &context_) != IPL_STATUS_SUCCESS || !context_) {
            clear();
            return false;
        }

        audioSettings_.samplingRate = sampleRate_;
        audioSettings_.frameSize = frameSize_;

        IPLHRTFSettings hrtfSettings{};
        // Explicit Steam default is a different choice from OpenAL's default.
        const bool steamDefault = sofaPath == "@steam-audio-default";
        hrtfSettings.type = steamDefault ? IPL_HRTFTYPE_DEFAULT : IPL_HRTFTYPE_SOFA;
        hrtfSettings.sofaFileName = steamDefault ? nullptr : sofaPath.c_str();
        hrtfSettings.volume = 1.0f;
        hrtfSettings.normType = steamDefault ? IPL_HRTFNORMTYPE_NONE : IPL_HRTFNORMTYPE_RMS;
        if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) != IPL_STATUS_SUCCESS || !hrtf_) {
            clear();
            return false;
        }

        if (iplAudioBufferAllocate(context_, 1, frameSize_, &monoInBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &binTempBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &binMixBuf_) != IPL_STATUS_SUCCESS) {
            clear();
            return false;
        }
        buffersAllocated_ = true;

        effects_.assign(static_cast<size_t>(numSources_), nullptr);
        rearLpState_.assign(static_cast<size_t>(numSources_), 0.0f);
        IPLBinauralEffectSettings binSettings{};
        binSettings.hrtf = hrtf_;
        for (int i = 0; i < numSources_; ++i) {
            if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &effects_[static_cast<size_t>(i)]) != IPL_STATUS_SUCCESS ||
                !effects_[static_cast<size_t>(i)]) {
                clear();
                return false;
            }
        }

        // Measure exact HRTF direct impulse peak delay so LR4 bass & dry crossfade stay phase-aligned.
        directDelaySamples_ = measureDirectDelaySamplesLocked();
        reset();
        loaded_ = true;
        return true;
    }

    void reset() {
        for (auto& eff : effects_) {
            if (eff) iplBinauralEffectReset(eff);
        }
        std::fill(rearLpState_.begin(), rearLpState_.end(), 0.0f);
    }

    void clear() {
        loaded_ = false;
        directDelaySamples_ = 0;
        for (auto& eff : effects_) {
            if (eff) iplBinauralEffectRelease(&eff);
        }
        effects_.clear();
        rearLpState_.clear();
        if (context_) {
            auto releaseBuffer = [this](IPLAudioBuffer& buffer) {
                if (buffer.data) iplAudioBufferFree(context_, &buffer);
                buffer = IPLAudioBuffer{};
            };
            releaseBuffer(monoInBuf_);
            releaseBuffer(binTempBuf_);
            releaseBuffer(binMixBuf_);
            buffersAllocated_ = false;
        }
        if (hrtf_) iplHRTFRelease(&hrtf_);
        if (context_) iplContextRelease(&context_);
        sampleRate_ = 48000;
        frameSize_ = 512;
        numSources_ = 0;
    }

    bool isLoaded() const { return loaded_; }
    int directDelaySamples() const { return directDelaySamples_; }

    int tailFrames() const {
        int frames = 0;
        for (auto effect : effects_) {
            if (effect) frames = std::max(frames, static_cast<int>(iplBinauralEffectGetTailSize(effect)));
        }
        return frames;
    }

    /**
     * Renders [numSources_] mono source buffers at `(azDegs[s], elDegs[s], distMs[s])`
     * into stereo interleaved [outStereoInterleaved] (`count <= frameSize_`).
     */
    void processSources(
        const float* const* monoInputs,
        const float* azDegs,
        const float* elDegs,
        const float* distMs,
        float nominalGain,
        float listenerYawDeg,
        float listenerPitchDeg,
        float* outStereoInterleaved,
        int count
    ) {
        if (!loaded_ || !monoInputs || !azDegs || !elDegs || !distMs || !outStereoInterleaved || count <= 0) {
            return;
        }
        const int n = std::min(count, frameSize_);
        std::memset(binMixBuf_.data[0], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        std::memset(binMixBuf_.data[1], 0, static_cast<size_t>(frameSize_) * sizeof(float));

        constexpr float kDegToRad = 3.14159265358979323846f / 180.0f;
        const float lYaw = std::max(-180.0f, std::min(180.0f, listenerYawDeg)) * kDegToRad;
        const float lPitch = std::max(-60.0f, std::min(60.0f, listenerPitchDeg)) * kDegToRad;
        const float cosP = std::cos(lPitch);
        const float sinP = std::sin(lPitch);
        const float sinY = std::sin(lYaw);
        const float cosY = std::cos(lYaw);
        const IPLVector3 origin{0.0f, 0.0f, 0.0f};
        const IPLVector3 ahead{cosP * sinY, sinP, -cosP * cosY};
        const IPLVector3 up{-sinP * sinY, cosP, sinP * cosY};

        // 1-pole rear-head lowpass (~4.2 kHz) matching OpenAL rear-head direct attenuation cue
        const float lpAlpha = 1.0f - std::exp(-2.0f * 3.14159265358979323846f * 4200.0f / static_cast<float>(sampleRate_));

        for (int s = 0; s < numSources_; ++s) {
            const float* src = monoInputs[s];
            if (!src) continue;

            const float az = azDegs[s] * kDegToRad;
            const float el = elDegs[s] * kDegToRad;
            const float dist = std::max(0.5f, std::min(12.0f, distMs[s]));
            const float cosE = std::cos(el);
            const IPLVector3 dirWorld{
                cosE * std::sin(az),
                std::sin(el),
                -cosE * std::cos(az)
            };
            const IPLVector3 srcPos{dirWorld.x * dist, dirWorld.y * dist, dirWorld.z * dist};

            // Inverse-distance attenuation matching OpenAL AL_INVERSE_DISTANCE_CLAMPED (ref=1.0, rolloff=0.85)
            const float distAtten = 1.0f / (1.0f + 0.85f * std::max(0.0f, dist - 1.0f));
            const float gain = nominalGain * distAtten;

            // Subtle rear-head HF attenuation when source is behind listener
            const float dotFwd = dirWorld.x * ahead.x + dirWorld.y * ahead.y + dirWorld.z * ahead.z;
            const float rearBlend = std::max(0.0f, std::min(1.0f, -dotFwd)) * 0.35f;

            float* dst = monoInBuf_.data[0];
            float lp = rearLpState_[static_cast<size_t>(s)];
            bool hasInput = false;
            for (int i = 0; i < n; ++i) {
                const float x = src[i] * gain;
                lp += (x - lp) * lpAlpha;
                dst[i] = x * (1.0f - rearBlend) + lp * rearBlend;
                hasInput = hasInput || dst[i] != 0.0f;
            }
            rearLpState_[static_cast<size_t>(s)] = std::fabs(lp) < 1e-12f ? 0.0f : lp;
            if (n < frameSize_) {
                std::memset(dst + n, 0, static_cast<size_t>(frameSize_ - n) * sizeof(float));
            }

            const IPLVector3 relDir = iplCalculateRelativeDirection(context_, srcPos, origin, ahead, up);
            IPLBinauralEffectParams binParams{};
            binParams.direction = relDir;
            binParams.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
            binParams.spatialBlend = 1.0f;
            binParams.hrtf = hrtf_;
            binParams.peakDelays = nullptr;

            auto effect = effects_[static_cast<size_t>(s)];
            if (hasInput) {
                iplBinauralEffectApply(effect, &binParams, &monoInBuf_, &binTempBuf_);
            } else if (iplBinauralEffectGetTailSize(effect) > 0) {
                iplBinauralEffectGetTail(effect, &binTempBuf_);
            } else {
                continue;
            }
            iplAudioBufferMix(context_, &binTempBuf_, &binMixBuf_);
        }

        const float* outL = binMixBuf_.data[0];
        const float* outR = binMixBuf_.data[1];
        for (int i = 0; i < n; ++i) {
            outStereoInterleaved[i * 2] = outL[i];
            outStereoInterleaved[i * 2 + 1] = outR[i];
        }
    }

private:
    int measureDirectDelaySamplesLocked() {
        if (effects_.empty() || !effects_[0]) return 0;
        std::memset(monoInBuf_.data[0], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        monoInBuf_.data[0][0] = 1.0f;

        IPLBinauralEffectParams binParams{};
        binParams.direction = IPLVector3{0.0f, 0.0f, -1.0f};
        binParams.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        binParams.spatialBlend = 1.0f;
        binParams.hrtf = hrtf_;
        binParams.peakDelays = nullptr;

        iplBinauralEffectApply(effects_[0], &binParams, &monoInBuf_, &binTempBuf_);
        int peakIdx = 0;
        float peakVal = 0.0f;
        for (int i = 0; i < frameSize_; ++i) {
            const float mag = 0.5f * (std::fabs(binTempBuf_.data[0][i]) + std::fabs(binTempBuf_.data[1][i]));
            if (mag > peakVal) {
                peakVal = mag;
                peakIdx = i;
            }
        }
        return (peakVal > 0.01f) ? peakIdx : 0;
    }

    bool loaded_ = false;
    int sampleRate_ = 48000;
    int frameSize_ = 512;
    int numSources_ = 0;
    int directDelaySamples_ = 0;

    IPLContext context_ = nullptr;
    IPLAudioSettings audioSettings_{};
    IPLHRTF hrtf_ = nullptr;
    bool buffersAllocated_ = false;
    IPLAudioBuffer monoInBuf_{};
    IPLAudioBuffer binTempBuf_{};
    IPLAudioBuffer binMixBuf_{};
    std::vector<IPLBinauralEffect> effects_;
    std::vector<float> rearLpState_;
};

} // namespace mediatool_openal
