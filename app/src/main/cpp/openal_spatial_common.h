#pragma once

#include "spatial_path_alignment.h"
#include <AL/al.h>
#include <AL/alc.h>
#include <AL/alext.h>
#include <AL/efx.h>
#include <AL/efx-presets.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace mediatool_openal {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kBassCrossoverHz = 120.0f;
constexpr float kSoftKneeThreshold = 0.82f;
constexpr float kTargetPeak = 0.841395f; // Shared -1.5 dBFS headroom for live and offline.
constexpr float kExportSoftKneeThreshold = 0.82f;
constexpr float kExportTargetPeak = kTargetPeak; // Sample peak, not a true-peak guarantee.
constexpr int kCallbackLookaheadFrames = 64;

inline float clampFinite(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return std::max(lo, std::min(hi, v));
}

inline float softLimitSample(float s, bool exportMode = false) {
    if (!std::isfinite(s)) return 0.0f;
    const float knee = exportMode ? kExportSoftKneeThreshold : kSoftKneeThreshold;
    const float target = exportMode ? kExportTargetPeak : kTargetPeak;
    const float absS = std::fabs(s);
    if (absS <= knee) return s;
    const float headroom = target - knee;
    const float excess = (absS - knee) / headroom;
    const float limited = knee + headroom * std::tanh(excess);
    return std::copysign(limited, s);
}

// Transparent stereo-linked Lookahead Peak Limiter (3.0 ms lookahead, 60 ms smooth release).
// Eliminates odd-order harmonic distortion produced by memoryless tanh soft-clipping.
class LookaheadLimiter {
public:
    void configure(int sampleRate, bool exportMode) {
        const int sr = std::max(8000, sampleRate);
        ceiling_ = exportMode ? kExportTargetPeak : kTargetPeak;
        lookahead_ = std::max(1, static_cast<int>(std::lround(0.003 * static_cast<double>(sr)))); // 3.0 ms
        delayCap_ = static_cast<size_t>(lookahead_ + 1);
        delayL_.assign(delayCap_, 0.0f);
        delayR_.assign(delayCap_, 0.0f);
        dequeCap_ = static_cast<size_t>(lookahead_ + 2);
        dequeVal_.assign(dequeCap_, 0.0f);
        dequeIdx_.assign(dequeCap_, 0);
        attackStep_ = 1.0f / static_cast<float>(lookahead_);
        releaseCoeff_ = 1.0f - std::exp(-1.0f / std::max(1.0f, 0.060f * static_cast<float>(sr)));
        reset();
    }

    void reset() {
        std::fill(delayL_.begin(), delayL_.end(), 0.0f);
        std::fill(delayR_.begin(), delayR_.end(), 0.0f);
        writePos_ = 0;
        sampleCounter_ = 0;
        dqHead_ = 0;
        dqTail_ = 0;
        gain_ = 1.0f;
    }

    int latencySamples() const { return lookahead_; }

    inline void processStereo(float& l, float& r) {
        const float inL = std::isfinite(l) ? l : 0.0f;
        const float inR = std::isfinite(r) ? r : 0.0f;
        if (delayCap_ <= 1u) {
            l = softLimitSample(inL, ceiling_ < 0.95f);
            r = softLimitSample(inR, ceiling_ < 0.95f);
            return;
        }

        // Push current stereo sample into lookahead delay ring and read delayed output sample.
        const size_t readPos = (writePos_ + 1u) % delayCap_;
        const float outL = delayL_[readPos];
        const float outR = delayR_[readPos];
        delayL_[writePos_] = inL;
        delayR_[writePos_] = inR;
        writePos_ = readPos;

        // Maintain O(1) sliding window maximum peak across the lookahead window.
        const float peak = std::max(std::fabs(inL), std::fabs(inR));
        const int64_t idx = sampleCounter_++;
        // Keep the peak at the index currently leaving the delay line in the window.
        const int64_t expireBefore = idx - static_cast<int64_t>(lookahead_);
        while (dqHead_ != dqTail_ && dequeIdx_[dqHead_] < expireBefore) {
            dqHead_ = (dqHead_ + 1u) % dequeCap_;
        }
        while (dqHead_ != dqTail_) {
            const size_t back = (dqTail_ + dequeCap_ - 1u) % dequeCap_;
            if (dequeVal_[back] <= peak) {
                dqTail_ = back;
            } else {
                break;
            }
        }
        dequeVal_[dqTail_] = peak;
        dequeIdx_[dqTail_] = idx;
        dqTail_ = (dqTail_ + 1u) % dequeCap_;

        const float windowMax = dequeVal_[dqHead_];
        const float targetGain = (windowMax > ceiling_) ? (ceiling_ / windowMax) : 1.0f;

        if (targetGain < gain_) {
            // Smooth linear attack spanning lookahead window, guaranteed to reach targetGain before peak exits.
            const float step = std::max(attackStep_ * (1.0f - targetGain), (gain_ - targetGain) * attackStep_);
            gain_ = std::max(targetGain, gain_ - std::max(step, (gain_ - targetGain) * 0.25f));
        } else {
            gain_ += releaseCoeff_ * (targetGain - gain_);
        }

        // A final linked safety gain preserves stereo balance, unlike per-channel clipping.
        const float delayedPeak = std::max(std::fabs(outL), std::fabs(outR));
        const float safeGain = delayedPeak > ceiling_ ? std::min(gain_, ceiling_ / delayedPeak) : gain_;
        const float yL = outL * safeGain;
        const float yR = outR * safeGain;
        l = yL;
        r = yR;
    }

private:
    float ceiling_ = kTargetPeak;
    int lookahead_ = 144;
    size_t delayCap_ = 0;
    size_t dequeCap_ = 0;
    size_t writePos_ = 0;
    int64_t sampleCounter_ = 0;
    size_t dqHead_ = 0;
    size_t dqTail_ = 0;
    float attackStep_ = 0.01f;
    float releaseCoeff_ = 0.0005f;
    float gain_ = 1.0f;
    std::vector<float> delayL_;
    std::vector<float> delayR_;
    std::vector<float> dequeVal_;
    std::vector<int64_t> dequeIdx_;
};

struct Vec3 {
    float x;
    float y;
    float z;
};

inline Vec3 directionFromAngles(float azimuthDeg, float elevationDeg) {
    const float az = azimuthDeg * kPi / 180.0f;
    const float el = elevationDeg * kPi / 180.0f;
    const float h = std::cos(el);
    const float x = h * std::sin(az);
    const float y = std::sin(el);
    const float z = -h * std::cos(az);
    const float len = std::sqrt(x * x + y * y + z * z);
    if (!std::isfinite(len) || len < 1e-6f) return Vec3{0.0f, 0.0f, -1.0f};
    return Vec3{x / len, y / len, z / len};
}

struct BiquadFilter {
    double b0 = 1.0f, b1 = 0.0f, b2 = 0.0f, a1 = 0.0f, a2 = 0.0f;
    double z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = 0.0f;
        z2 = 0.0f;
    }

    void configureLowpass(float sr, float fc) {
        const double w0 = 2.0 * 3.14159265358979323846 * static_cast<double>(fc) / sr;
        const double c = std::cos(w0);
        const double a = std::sin(w0) / std::sqrt(2.0f);
        const double a0 = 1.0f + a;
        b0 = ((1.0f - c) * 0.5f) / a0;
        b1 = (1.0f - c) / a0;
        b2 = ((1.0f - c) * 0.5f) / a0;
        a1 = (-2.0f * c) / a0;
        a2 = (1.0f - a) / a0;
    }

    void configureHighpass(float sr, float fc) {
        const double w0 = 2.0 * 3.14159265358979323846 * static_cast<double>(fc) / sr;
        const double c = std::cos(w0);
        const double a = std::sin(w0) / std::sqrt(2.0f);
        const double a0 = 1.0f + a;
        b0 = ((1.0f + c) * 0.5f) / a0;
        b1 = -(1.0f + c) / a0;
        b2 = ((1.0f + c) * 0.5f) / a0;
        a1 = (-2.0f * c) / a0;
        a2 = (1.0f - a) / a0;
    }

    inline float process(float x) {
        const double y = b0 * static_cast<double>(x) + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return static_cast<float>(y);
    }
};

struct LR4Crossover {
    BiquadFilter lp1, lp2, hp1, hp2;

    void configure(float sr, float fc) {
        lp1.configureLowpass(sr, fc);
        lp2.configureLowpass(sr, fc);
        hp1.configureHighpass(sr, fc);
        hp2.configureHighpass(sr, fc);
        reset();
    }

    void reset() {
        lp1.reset();
        lp2.reset();
        hp1.reset();
        hp2.reset();
    }

    inline void split(float x, float& lo, float& hi) {
        lo = lp2.process(lp1.process(x));
        hi = hp2.process(hp1.process(x));
    }
};

class FixedDelayLine {
public:
    void configure(int delaySamples) {
        // BRIR admission bounds the complete response before allocation. Do not
        // silently clamp the measured arrival to a different sample.
        delay_ = std::max(0, delaySamples);
        buf_.assign(static_cast<size_t>(delay_) + 1u, 0.0f);
        writePos_ = 0;
    }

    void reset() {
        std::fill(buf_.begin(), buf_.end(), 0.0f);
        writePos_ = 0;
    }

    int delaySamples() const { return delay_; }

    inline float process(float x) {
        if (delay_ <= 0 || buf_.empty()) return x;
        const size_t cap = buf_.size();
        const size_t readPos = (writePos_ + cap - static_cast<size_t>(delay_)) % cap;
        const float out = buf_[readPos];
        buf_[writePos_] = x;
        writePos_ = (writePos_ + 1) % cap;
        return out;
    }

private:
    int delay_ = 0;
    size_t writePos_ = 0;
    std::vector<float> buf_{1, 0.0f};
};

class MonoRingBuffer {
public:
    static constexpr size_t kMask = 16383u; // 16384 frames (~340 ms at 48 kHz)
    static constexpr size_t kCapacity = kMask + 1u;

    MonoRingBuffer() : data_(kCapacity, 0.0f) {
        resetWithLookahead();
    }

    void resetWithLookahead() {
        std::fill(data_.begin(), data_.end(), 0.0f);
        readPos_ = 0;
        writePos_ = static_cast<size_t>(kCallbackLookaheadFrames);
    }

    inline void pushSample(float sample) {
        const size_t next = (writePos_ + 1u) & kMask;
        if (next == readPos_) {
            readPos_ = (readPos_ + 1u) & kMask;
        }
        data_[writePos_] = sample;
        writePos_ = next;
    }

    inline size_t available() const {
        return (writePos_ - readPos_) & kMask;
    }

    ALsizei readCallbackBytes(void* dstBytes, ALsizei numBytes) {
        const size_t wantFrames = static_cast<size_t>(std::max<ALsizei>(0, numBytes)) / sizeof(float);
        auto* dst = static_cast<float*>(dstBytes);
        const size_t avail = available();
        const size_t giveFrames = std::min(wantFrames, avail);
        for (size_t i = 0; i < giveFrames; ++i) {
            dst[i] = data_[readPos_];
            readPos_ = (readPos_ + 1u) & kMask;
        }
        // Never return less than requested bytes during active streaming so OpenAL
        // never triggers VoiceFlag::CallbackStopped on resampler lookahead boundaries.
        for (size_t i = giveFrames; i < wantFrames; ++i) {
            dst[i] = 0.0f;
        }
        return static_cast<ALsizei>(wantFrames * sizeof(float));
    }

    static ALsizei AL_APIENTRY alCallback(ALvoid* userptr, ALvoid* sampledata, ALsizei numbytes) noexcept {
        auto* self = static_cast<MonoRingBuffer*>(userptr);
        if (!self || !sampledata || numbytes <= 0) return 0;
        return self->readCallbackBytes(sampledata, numbytes);
    }

private:
    std::vector<float> data_;
    size_t readPos_ = 0;
    size_t writePos_ = 0;
};

inline void applySourceRadius(ALuint source, float radiusM) {
#ifdef AL_SOURCE_RADIUS
    if (source && alIsExtensionPresent("AL_EXT_SOURCE_RADIUS") == AL_TRUE) {
        alSourcef(source, AL_SOURCE_RADIUS, clampFinite(radiusM, 0.0f, 2.0f, 0.0f));
    }
#else
    (void)source;
    (void)radiusM;
#endif
}

inline void applyListenerOrientation(float yawDeg, float pitchDeg) {
    const float yaw = clampFinite(yawDeg, -180.0f, 180.0f, 0.0f) * kPi / 180.0f;
    const float pitch = clampFinite(pitchDeg, -60.0f, 60.0f, 0.0f) * kPi / 180.0f;
    const float cosP = std::cos(pitch);
    const float sinP = std::sin(pitch);
    const float sinY = std::sin(yaw);
    const float cosY = std::cos(yaw);

    // OpenAL right-handed coordinates: forward = (0, 0, -1), up = (0, 1, 0)
    const ALfloat ori[6] = {
        cosP * sinY,
        sinP,
        -cosP * cosY,
        -sinP * sinY,
        cosP,
        sinP * cosY
    };
    alListenerfv(AL_ORIENTATION, ori);
}

inline float computeMotionAzimuthOffsetDeg(int motionMode, double phaseRad) {
    if (motionMode == 1) { // ORBIT_360
        const double deg = std::fmod(phaseRad * (180.0 / static_cast<double>(kPi)), 360.0);
        return static_cast<float>(deg);
    }
    if (motionMode == 2) { // SWAY_FRONT
        return static_cast<float>(55.0 * std::sin(phaseRad));
    }
    return 0.0f;
}

// Compute angular velocity (rad/s) for subtle physical Doppler during 3D orbit/sway.
inline float computeMotionAngularVelRadPerSec(int motionMode, double phaseRad, float speedHz) {
    const float omega = 2.0f * kPi * clampFinite(speedHz, 0.02f, 0.35f, 0.08f);
    if (motionMode == 1) return omega;
    if (motionMode == 2) {
        constexpr float kSwayAmpRad = 55.0f * kPi / 180.0f;
        return static_cast<float>(kSwayAmpRad * static_cast<double>(omega) * std::cos(phaseRad));
    }
    return 0.0f;
}

inline void applySourceVelocityForOrbit(
    ALuint source,
    float azimuthDeg,
    float elevationDeg,
    float distM,
    float angularVelRadPerSec
) {
    if (!source) return;
    if (std::fabs(angularVelRadPerSec) < 1e-4f) {
        alSource3f(source, AL_VELOCITY, 0.0f, 0.0f, 0.0f);
        return;
    }
    const float az = azimuthDeg * kPi / 180.0f;
    const float el = elevationDeg * kPi / 180.0f;
    const float horizRadius = distM * std::cos(el);
    // d/d(az) of (sin(az), 0, -cos(az)) = (cos(az), 0, sin(az))
    const float tangentialSpeed = clampFinite(horizRadius * angularVelRadPerSec, -6.0f, 6.0f, 0.0f);
    const float vx = tangentialSpeed * std::cos(az);
    const float vz = tangentialSpeed * std::sin(az);
    alSource3f(source, AL_VELOCITY, vx, 0.0f, vz);
}

// Automatically attenuate upper frequencies when a source moves behind the listener's head
// to strengthen front-back localization without adding UI complexity.
inline void applyRearHeadDirectFilter(
    ALuint source,
    ALuint filter,
    const Vec3& sourceDir,
    float listenerYawDeg,
    float listenerPitchDeg
) {
    if (!source || !filter) return;
    const float yaw = clampFinite(listenerYawDeg, -180.0f, 180.0f, 0.0f) * kPi / 180.0f;
    const float pitch = clampFinite(listenerPitchDeg, -60.0f, 60.0f, 0.0f) * kPi / 180.0f;
    const float cosP = std::cos(pitch);
    const float fwdX = cosP * std::sin(yaw);
    const float fwdY = std::sin(pitch);
    const float fwdZ = -cosP * std::cos(yaw);
    const float dotFwd = sourceDir.x * fwdX + sourceDir.y * fwdY + sourceDir.z * fwdZ;
    const float rearFactor = clampFinite(-dotFwd, 0.0f, 1.0f, 0.0f);
    const float gainHf = 1.0f - 0.42f * rearFactor;
    alFilterf(filter, AL_LOWPASS_GAIN, 1.0f);
    alFilterf(filter, AL_LOWPASS_GAINHF, gainHf);
    alSourcei(source, AL_DIRECT_FILTER, static_cast<ALint>(filter));
}

inline float airAbsorptionForRoom(int roomPreset) {
    switch (roomPreset) {
        case 1: return 1.2f;
        case 2: return 1.5f;
        case 3: return 2.1f;
        case 4: return 2.0f;
        case 5: return 2.4f;
        default: return 1.0f;
    }
}

inline void applySpatialAuxEffect(ALuint effect, int auxEffectType) {
    if (!effect) return;
    if (auxEffectType == 1) { // ECHO_3D
        alEffecti(effect, AL_EFFECT_TYPE, AL_EFFECT_ECHO);
        alEffectf(effect, AL_ECHO_DELAY, 0.18f);
        alEffectf(effect, AL_ECHO_LRDELAY, 0.24f);
        alEffectf(effect, AL_ECHO_DAMPING, 0.45f);
        alEffectf(effect, AL_ECHO_FEEDBACK, 0.30f);
        alEffectf(effect, AL_ECHO_SPREAD, -0.8f);
    } else if (auxEffectType == 2) { // CHORUS
        alEffecti(effect, AL_EFFECT_TYPE, AL_EFFECT_CHORUS);
        alEffecti(effect, AL_CHORUS_WAVEFORM, AL_CHORUS_WAVEFORM_SINUSOID);
        alEffectf(effect, AL_CHORUS_RATE, 0.85f);
        alEffectf(effect, AL_CHORUS_DEPTH, 0.14f);
        alEffectf(effect, AL_CHORUS_FEEDBACK, 0.15f);
        alEffectf(effect, AL_CHORUS_DELAY, 0.014f);
    } else {
        alEffecti(effect, AL_EFFECT_TYPE, AL_EFFECT_NULL);
    }
}

inline void applyEaxReverbPreset(
    ALuint effect,
    int roomPreset,
    float decayScale = 1.0f,
    float brightness = 1.0f,
    float externalization = 0.5f
) {
    EFXEAXREVERBPROPERTIES props = EFX_REVERB_PRESET_ROOM;
    switch (roomPreset) {
        case 1: // STUDIO
            props = EFX_REVERB_PRESET_ROOM;
            break;
        case 2: // LIVING_ROOM
            props = EFX_REVERB_PRESET_WOODEN_MEDIUMROOM;
            break;
        case 3: // CONCERT_HALL
            props = EFX_REVERB_PRESET_CONCERTHALL;
            break;
        case 4: // CLUB_STAGE
            props = EFX_REVERB_PRESET_AUDITORIUM;
            break;
        case 5: // ARENA
            props = EFX_REVERB_PRESET_ARENA;
            break;
        default:
            props = EFX_REVERB_PRESET_ROOM;
            break;
    }

    const float safeDecay = clampFinite(
        props.flDecayTime * clampFinite(decayScale, 0.4f, 2.0f, 1.0f),
        0.1f,
        20.0f,
        props.flDecayTime
    );
    const float safeGainHf = clampFinite(
        props.flGainHF * clampFinite(brightness, 0.2f, 1.5f, 1.0f),
        0.05f,
        1.0f,
        props.flGainHF
    );

    alEffecti(effect, AL_EFFECT_TYPE, AL_EFFECT_EAXREVERB);
    alEffectf(effect, AL_EAXREVERB_DENSITY, props.flDensity);
    alEffectf(effect, AL_EAXREVERB_DIFFUSION, props.flDiffusion);
    alEffectf(effect, AL_EAXREVERB_GAIN, props.flGain);
    alEffectf(effect, AL_EAXREVERB_GAINHF, safeGainHf);
    alEffectf(effect, AL_EAXREVERB_GAINLF, props.flGainLF);
    alEffectf(effect, AL_EAXREVERB_DECAY_TIME, safeDecay);
    alEffectf(effect, AL_EAXREVERB_DECAY_HFRATIO, props.flDecayHFRatio);
    alEffectf(effect, AL_EAXREVERB_DECAY_LFRATIO, props.flDecayLFRatio);
    const float ext = clampFinite(externalization, 0.0f, 1.0f, 0.5f);
    const float reflScale = 0.55f + 1.15f * ext;
    const float safeReflGain = clampFinite(props.flReflectionsGain * reflScale, 0.0f, 3.16f, props.flReflectionsGain);
    const float safeReflDelay = clampFinite(props.flReflectionsDelay * (0.85f + 0.35f * ext), 0.0f, 0.3f, props.flReflectionsDelay);
    alEffectf(effect, AL_EAXREVERB_REFLECTIONS_GAIN, safeReflGain);
    alEffectf(effect, AL_EAXREVERB_REFLECTIONS_DELAY, safeReflDelay);
    alEffectfv(effect, AL_EAXREVERB_REFLECTIONS_PAN, props.flReflectionsPan);
    alEffectf(effect, AL_EAXREVERB_LATE_REVERB_GAIN, props.flLateReverbGain);
    alEffectf(effect, AL_EAXREVERB_LATE_REVERB_DELAY, props.flLateReverbDelay);
    alEffectfv(effect, AL_EAXREVERB_LATE_REVERB_PAN, props.flLateReverbPan);
    alEffectf(effect, AL_EAXREVERB_ECHO_TIME, props.flEchoTime);
    alEffectf(effect, AL_EAXREVERB_ECHO_DEPTH, props.flEchoDepth);
    alEffectf(effect, AL_EAXREVERB_MODULATION_TIME, props.flModulationTime);
    alEffectf(effect, AL_EAXREVERB_MODULATION_DEPTH, props.flModulationDepth);
    alEffectf(effect, AL_EAXREVERB_AIR_ABSORPTION_GAINHF, props.flAirAbsorptionGainHF);
    alEffectf(effect, AL_EAXREVERB_HFREFERENCE, props.flHFReference);
    alEffectf(effect, AL_EAXREVERB_LFREFERENCE, props.flLFReference);
    alEffectf(effect, AL_EAXREVERB_ROOM_ROLLOFF_FACTOR, props.flRoomRolloffFactor);
    alEffecti(effect, AL_EAXREVERB_DECAY_HFLIMIT, props.iDecayHFLimit);
}

constexpr int kMaxAcousticTailSeconds = 30;

inline float estimateEfxTailSeconds(
    int roomPreset,
    float roomWet,
    float decayScale,
    int auxEffect,
    float auxEffectMix
) {
    float tailSec = 0.0f;
    if (roomPreset > 0 && roomWet > 0.001f) {
        EFXEAXREVERBPROPERTIES props = EFX_REVERB_PRESET_ROOM;
        switch (roomPreset) {
            case 1: props = EFX_REVERB_PRESET_ROOM; break;
            case 2: props = EFX_REVERB_PRESET_WOODEN_MEDIUMROOM; break;
            case 3: props = EFX_REVERB_PRESET_CONCERTHALL; break;
            case 4: props = EFX_REVERB_PRESET_AUDITORIUM; break;
            case 5: props = EFX_REVERB_PRESET_ARENA; break;
            default: props = EFX_REVERB_PRESET_ROOM; break;
        }
        const float safeDecay = clampFinite(
            props.flDecayTime * clampFinite(decayScale, 0.4f, 2.0f, 1.0f),
            0.1f,
            20.0f,
            props.flDecayTime
        );
        // Preserve the full modeled decay, including longer low/high-band decay
        // and propagation within the EFX response. 1.5 RT60 is a -90 dB decay estimate.
        const float longestBand = safeDecay * std::max({1.0f, props.flDecayHFRatio, props.flDecayLFRatio});
        tailSec = std::max(tailSec, 1.5f * longestBand + 0.3f + props.flLateReverbDelay);
    }
    if (auxEffect == 1 && auxEffectMix > 0.001f) {
        // Echo feedback 0.30, conservatively allow 12 longest repeat periods.
        tailSec = std::max(tailSec, 12.0f * (0.18f + 0.24f));
    } else if (auxEffect == 2 && auxEffectMix > 0.001f) {
        tailSec = std::max(tailSec, 0.35f);
    }
    return clampFinite(tailSec, 0.0f, static_cast<float>(kMaxAcousticTailSeconds), 0.0f);
}

class ScopedThreadContext {
public:
    explicit ScopedThreadContext(ALCcontext* target)
        : prev_(alcGetThreadContext()) {
        if (target && target != prev_) {
            alcSetThreadContext(target);
            changed_ = true;
        }
    }
    ~ScopedThreadContext() {
        if (changed_) {
            alcSetThreadContext(prev_);
        }
    }
    ScopedThreadContext(const ScopedThreadContext&) = delete;
    ScopedThreadContext& operator=(const ScopedThreadContext&) = delete;

private:
    ALCcontext* prev_ = nullptr;
    bool changed_ = false;
};


inline std::atomic<bool>& renderCancelFlag() {
    static std::atomic<bool> flag{false};
    return flag;
}

inline void setRenderCancelled(bool cancelled) {
    renderCancelFlag().store(cancelled, std::memory_order_release);
}

inline bool isRenderCancelled() {
    return renderCancelFlag().load(std::memory_order_acquire);
}

class ScopedRenderCancelReset {
public:
    ScopedRenderCancelReset() = default;
    ~ScopedRenderCancelReset() {
        setRenderCancelled(false);
    }
    ScopedRenderCancelReset(const ScopedRenderCancelReset&) = delete;
    ScopedRenderCancelReset& operator=(const ScopedRenderCancelReset&) = delete;
};

// Measure the actual direct-sound peak delay (in samples) through OpenAL Soft's
// loopback + resampler + HRTF FIR pipeline so preserved 120 Hz bass is phase-aligned.
inline int measureOpenAlDirectDelaySamples(
    ALCdevice* device,
    ALuint probeSource,
    MonoRingBuffer& probeRing,
    int probeFrames = 512
) {
    if (!device || !probeSource || probeFrames < 128) return kCallbackLookaheadFrames;
    alSourceStop(probeSource);
    alSource3i(probeSource, AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
    alSource3f(probeSource, AL_POSITION, 0.0f, 0.0f, -1.0f);
    alSourcef(probeSource, AL_GAIN, 1.0f);

    probeRing.resetWithLookahead();
    probeRing.pushSample(1.0f);
    for (int i = 1; i < probeFrames; ++i) {
        probeRing.pushSample(0.0f);
    }

    std::vector<float> probeOut(static_cast<size_t>(probeFrames) * 2u, 0.0f);
    alSourcePlay(probeSource);
    alcRenderSamplesSOFT(device, probeOut.data(), probeFrames);
    alSourceStop(probeSource);
    probeRing.resetWithLookahead();

    int peakIdx = kCallbackLookaheadFrames;
    float peakVal = 0.0f;
    for (int i = 0; i < probeFrames; ++i) {
        const float mag = 0.5f * (std::fabs(probeOut[static_cast<size_t>(i * 2)]) +
                                  std::fabs(probeOut[static_cast<size_t>(i * 2 + 1)]));
        if (mag > peakVal) {
            peakVal = mag;
            peakIdx = i;
        }
    }
    if (peakVal < 0.01f) return kCallbackLookaheadFrames;
    return std::max(0, std::min(probeFrames - 1, peakIdx));
}

} // namespace mediatool_openal
