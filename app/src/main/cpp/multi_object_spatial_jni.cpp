#include <jni.h>
#include <android/log.h>

#include "headphone_eq.h"
#include "openal_spatial_common.h"
#include "spatial_response.h"
#include "steam_sofa_binaural.h"
#include "spatial_loop_seam.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr const char* kTag = "MediaToolMultiSpatial";
constexpr int kMaxObjects = 6;

inline float clampF(float v, float lo, float hi, float fb) {
    return mediatool_openal::clampFinite(v, lo, hi, fb);
}

inline float softLimit(float s, bool exportMode = false) {
    return mediatool_openal::softLimitSample(s, exportMode);
}

std::string jstrToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* raw = env->GetStringUTFChars(s, nullptr);
    if (!raw) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(s, raw);
    return out;
}

struct ObjectPoseParams {
    float widthPercent = 100.0f;
    float elevationDeg = 0.0f;
    float azimuthDeg = 0.0f;
    float distanceM = 1.5f;
    float gainDb = 0.0f;
    bool muted = false;
    bool solo = false;
    float reverbSend = 1.0f;
};

struct MultiGlobalParams {
    bool enabled = true;
    int roomPreset = 1;
    float roomWet = 0.25f;
    bool preserveBass = true;
    float sourceRadiusM = 0.35f;
    float reverbDecayScale = 1.0f;
    float reverbBrightness = 1.0f;
    int motionMode = 0;
    float motionSpeedHz = 0.08f;
    float externalization = 0.5f;
    int auxEffect = 0;
    float auxEffectMix = 0.25f;
};

/**
 * Sample-accurate multi-object 3D spatial engine (2 or 4 stems) powered by OpenAL Soft 1.23.1
 * (embedded HRTF + EFX EAX Reverb + per-object stereo virtual speakers + 120 Hz bass management + AutoEQ).
 */
class MultiObjectSpatialSession {
public:
    MultiObjectSpatialSession(
        int sampleRate,
        int frameSize,
        int numObjects,
        const std::string& sofaPath,
        bool asyncSim
    )
        : sampleRate_(std::max(8000, sampleRate)),
          frameSize_(std::max(128, frameSize)),
          numObjects_(std::max(1, std::min(kMaxObjects, numObjects))),
          sofaPath_(sofaPath),
          exportMode_(!asyncSim) {}

    ~MultiObjectSpatialSession() { destroy(); }

    bool init(std::string& errorOut) {
        device_ = alcLoopbackOpenDeviceSOFT(nullptr);
        if (!device_) {
            errorOut = "Không mở được OpenAL Soft loopback device";
            return false;
        }

        const ALCint attrs[] = {
            ALC_FORMAT_CHANNELS_SOFT, ALC_STEREO_SOFT,
            ALC_FORMAT_TYPE_SOFT, ALC_FLOAT_SOFT,
            ALC_FREQUENCY, sampleRate_,
            ALC_HRTF_SOFT, ALC_TRUE,
            ALC_MAX_AUXILIARY_SENDS, 2,
            0
        };
        context_ = alcCreateContext(device_, attrs);
        if (!context_) {
            errorOut = "Không tạo được OpenAL Soft HRTF context";
            destroy();
            return false;
        }

        // A context handle alone does not prove that the requested sample rate
        // and binaural renderer were admitted. Reject silent native substitutions.
        ALCint actualRate = 0;
        alcGetIntegerv(device_, ALC_FREQUENCY, 1, &actualRate);
        if (alcGetError(device_) != ALC_NO_ERROR || actualRate != sampleRate_) {
            errorOut = "OpenAL loopback sample rate mismatch";
            return false;
        }
        {
            ALCint hrtfEnabled = ALC_FALSE;
            alcGetIntegerv(device_, ALC_HRTF_SOFT, 1, &hrtfEnabled);
            if (alcGetError(device_) != ALC_NO_ERROR || hrtfEnabled != ALC_TRUE) {
                errorOut = "OpenAL HRTF was not enabled";
                return false;
            }
        }

        mediatool_openal::ScopedThreadContext ctxGuard(context_);
        alDistanceModel(AL_INVERSE_DISTANCE_CLAMPED);
        alDopplerFactor(0.22f);

        alGenBuffers(numObjects_ * 2, buffers_);
        alGenSources(numObjects_ * 2, sources_);
        if (alGetError() != AL_NO_ERROR) {
            errorOut = "Không cấp phát được OpenAL sources cho đa lớp";
            destroy();
            return false;
        }

        for (int obj = 0; obj < numObjects_; ++obj) {
            const int idxL = obj * 2;
            const int idxR = obj * 2 + 1;
            ringsL_[obj].resetWithLookahead();
            ringsR_[obj].resetWithLookahead();
            alBufferCallbackSOFT(buffers_[idxL], AL_FORMAT_MONO_FLOAT32, sampleRate_, &mediatool_openal::MonoRingBuffer::alCallback, &ringsL_[obj]);
            alBufferCallbackSOFT(buffers_[idxR], AL_FORMAT_MONO_FLOAT32, sampleRate_, &mediatool_openal::MonoRingBuffer::alCallback, &ringsR_[obj]);
            for (int ch = 0; ch < 2; ++ch) {
                const ALuint src = sources_[obj * 2 + ch];
                alSourcei(src, AL_BUFFER, static_cast<ALint>(buffers_[obj * 2 + ch]));
                alSourcei(src, AL_SOURCE_RELATIVE, AL_FALSE);
                alSourcei(src, AL_DIRECT_CHANNELS_SOFT, AL_FALSE);
                alSourcei(src, AL_SOURCE_SPATIALIZE_SOFT, AL_TRUE);
                alSourcef(src, AL_GAIN, 0.72f);
                alSourcef(src, AL_REFERENCE_DISTANCE, 1.0f);
                alSourcef(src, AL_MAX_DISTANCE, 12.0f);
                alSourcef(src, AL_ROLLOFF_FACTOR, 0.85f);
                alSourcef(src, AL_AIR_ABSORPTION_FACTOR, 1.5f);
            }
            crossL_[obj].configure(static_cast<float>(sampleRate_), mediatool_openal::kBassCrossoverHz);
            crossR_[obj].configure(static_cast<float>(sampleRate_), mediatool_openal::kBassCrossoverHz);
        }

        if (alcIsExtensionPresent(device_, "ALC_EXT_EFX") == ALC_TRUE) {
            alGenAuxiliaryEffectSlots(1, &effectSlot_);
            alGenEffects(1, &reverbEffect_);
            alGenAuxiliaryEffectSlots(1, &auxEffectSlot_);
            alGenEffects(1, &auxEffect_);
            alGenFilters(numObjects_, sendFilters_);
            alGenFilters(numObjects_ * 2, directFilters_);
            if (alGetError() == AL_NO_ERROR && effectSlot_ && reverbEffect_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                }
                for (int obj = 0; obj < numObjects_; ++obj) {
                    if (sendFilters_[obj]) {
                        alFilteri(sendFilters_[obj], AL_FILTER_TYPE, AL_FILTER_LOWPASS);
                        alFilterf(sendFilters_[obj], AL_LOWPASS_GAIN, 1.0f);
                        alFilterf(sendFilters_[obj], AL_LOWPASS_GAINHF, 0.85f);
                    }
                }
                for (int i = 0; i < numObjects_ * 2; ++i) {
                    if (directFilters_[i]) {
                        alFilteri(directFilters_[i], AL_FILTER_TYPE, AL_FILTER_LOWPASS);
                        alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 1.0f);
                        alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 1.0f);
                    }
                }
                efxAvailable_ = true;
            }
        }

        bool sofaLoaded = false;
        if (!sofaPath_.empty()) {
            if (sofaBank_.init(sampleRate_, frameSize_, numObjects_ * 2, sofaPath_)) {
                for (int i = 0; i < numObjects_ * 2; ++i) {
                    sofaInputs_[i].assign(static_cast<size_t>(frameSize_), 0.0f);
                }
                sofaOut_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
                const int sofaDelay = sofaBank_.directDelaySamples();
                __android_log_print(ANDROID_LOG_INFO, kTag, "Loaded SOFA HRTF for multi-object mode (delay: %d samples)", sofaDelay);
                // Both paths share the same calibrated front-reference arrival.
                // Shift only the earlier stereo path; preserve ITD and room-relative delays.
                const int openAlDelay = mediatool_openal::measureOpenAlDirectDelaySamples(
                    device_, sources_[0], ringsL_[0], std::clamp(sampleRate_ / 50, 512, 4096));
                const auto alignment = mediatool_spatial::alignHybridPaths(sofaDelay, openAlDelay);
                alSourcef(sources_[0], AL_GAIN, 0.72f);
                sofaAlignL_.configure(alignment.directExtra);
                sofaAlignR_.configure(alignment.directExtra);
                openAlAlignL_.configure(alignment.wetExtra);
                openAlAlignR_.configure(alignment.wetExtra);
                bassDelayL_.configure(alignment.common);
                bassDelayR_.configure(alignment.common);
                dryDelayL_.configure(alignment.common);
                dryDelayR_.configure(alignment.common);
                __android_log_print(ANDROID_LOG_INFO, kTag, "Hybrid alignment direct=%d wet=%d common=%d",
                    sofaDelay, openAlDelay, alignment.common);
                if (efxAvailable_) {
                    for (int i = 0; i < numObjects_ * 2; ++i) {
                        if (directFilters_[i]) {
                            alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 0.0f);
                            alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 0.0f);
                            alSourcei(sources_[i], AL_DIRECT_FILTER, static_cast<ALint>(directFilters_[i]));
                        }
                    }
                }
                sofaLoaded = true;
            } else {
                errorOut = "Requested HRTF load failed";
                return false;
            }
        }
        if (!sofaLoaded) {
            const int calibratedDelay = mediatool_openal::measureOpenAlDirectDelaySamples(device_, sources_[0], ringsL_[0], std::clamp(sampleRate_ / 50, 512, 4096));
            __android_log_print(ANDROID_LOG_INFO, kTag, "Calibrated multi-object OpenAL Soft direct delay: %d samples", calibratedDelay);
            bassDelayL_.configure(calibratedDelay);
            bassDelayR_.configure(calibratedDelay);
            dryDelayL_.configure(calibratedDelay);
            dryDelayR_.configure(calibratedDelay);
            alSourcef(sources_[0], AL_GAIN, 0.72f);
            for (int obj = 0; obj < numObjects_; ++obj) {
                ringsL_[obj].resetWithLookahead();
                ringsR_[obj].resetWithLookahead();
            }
        }
        sumDryL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumDryR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumBassL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumBassR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        bassEnvBuf_.assign(static_cast<size_t>(frameSize_), 1.0f);
        renderOut_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
        limiter_.configure(sampleRate_, exportMode_);

        applyOpenAlParamsLocked();
        alSourcePlayv(numObjects_ * 2, sources_);

        initialized_ = true;
        updateHasTailCacheLocked();
        return true;
    }

    void updateGlobal(const MultiGlobalParams& next) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        const bool changed =
            next.roomPreset != global_.roomPreset ||
            std::fabs(next.roomWet - global_.roomWet) > 0.005f ||
            std::fabs(next.sourceRadiusM - global_.sourceRadiusM) > 0.01f ||
            std::fabs(next.reverbDecayScale - global_.reverbDecayScale) > 0.01f ||
            std::fabs(next.reverbBrightness - global_.reverbBrightness) > 0.01f ||
            std::fabs(next.externalization - global_.externalization) > 0.01f ||
            next.auxEffect != global_.auxEffect ||
            std::fabs(next.auxEffectMix - global_.auxEffectMix) > 0.005f ||
            next.motionMode != global_.motionMode;
        const bool motionReset = next.motionMode != global_.motionMode;
        global_ = next;
        if (motionReset) {
            motionPhaseRad_ = 0.0;
            if (global_.motionMode != 3) {
                listenerYawDeg_ = 0.0f;
                listenerPitchDeg_ = 0.0f;
            }
        }
        updateHasTailCacheLocked();
        if (initialized_ && changed) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            if (motionReset && global_.motionMode != 3) {
                mediatool_openal::applyListenerOrientation(0.0f, 0.0f);
            }
            applyOpenAlParamsLocked();
        }
    }

    void updateListenerOrientation(float yawDeg, float pitchDeg) {
        pendingYawDeg_.store(clampF(yawDeg, -180.0f, 180.0f, 0.0f), std::memory_order_relaxed);
        pendingPitchDeg_.store(clampF(pitchDeg, -60.0f, 60.0f, 0.0f), std::memory_order_relaxed);
        hasPendingOrientation_.store(true, std::memory_order_release);
    }

    void updateObject(int index, const ObjectPoseParams& next) {
        if (index < 0 || index >= numObjects_) return;
        std::lock_guard<std::mutex> lock(audioMutex_);
        const auto& prev = objects_[index];
        const bool poseChanged =
            std::fabs(next.widthPercent - prev.widthPercent) > 0.25f ||
            std::fabs(next.elevationDeg - prev.elevationDeg) > 0.25f ||
            std::fabs(next.azimuthDeg - prev.azimuthDeg) > 0.25f ||
            next.distanceM != prev.distanceM;
        const bool reverbSendChanged = std::fabs(next.reverbSend - prev.reverbSend) > 0.005f;
        objects_[index] = next;
        if (initialized_ && (poseChanged || reverbSendChanged)) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            if (poseChanged) {
                const float azOff = mediatool_openal::computeMotionAzimuthOffsetDeg(global_.motionMode, motionPhaseRad_);
                applyObjectPoseLocked(index, azOff);
            }
            if (reverbSendChanged) {
                applyObjectReverbSendLocked(index);
            }
        }
    }

    void setHeadphoneEq(float preampDb, const int* types, const float* freqs, const float* gains, const float* qs, int count) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        headphoneEq_.configure(static_cast<float>(sampleRate_), preampDb, types, freqs, gains, qs, count);
    }

    void reset() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        for (int obj = 0; obj < numObjects_; ++obj) {
            crossL_[obj].reset();
            crossR_[obj].reset();
        }
        bassDelayL_.reset();
        bassDelayR_.reset();
        sofaAlignL_.reset();
        sofaAlignR_.reset();
        openAlAlignL_.reset();
        openAlAlignR_.reset();
        dryDelayL_.reset();
        dryDelayR_.reset();
        sofaBank_.reset();
        headphoneEq_.reset();
        limiter_.reset();
        motionPhaseRad_ = 0.0;
        wetMixEnvelope_ = global_.enabled ? 1.0f : 0.0f;
        bassPreserveEnv_ = global_.preserveBass ? 1.0f : 0.0f;
        bool anySolo = false;
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (objects_[obj].solo && !objects_[obj].muted) { anySolo = true; break; }
        }
        for (int obj = 0; obj < numObjects_; ++obj) {
            const auto& op = objects_[obj];
            const bool audible = !op.muted && (!anySolo || op.solo);
            bassGain_[obj] = mediatool_spatial::bassDistance(op.distanceM);
            smoothedGain_[obj] = audible ? std::pow(10.0f, clampF(op.gainDb, -24.0f, 12.0f, 0.0f) / 20.0f) : 0.0f;
            const float width = clampF(op.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
            smoothedSideGain_[obj] = std::min(width, 1.0f);
        }
        if (initialized_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            alSourceStopv(numObjects_ * 2, sources_);
            for (int obj = 0; obj < numObjects_; ++obj) {
                ringsL_[obj].resetWithLookahead();
                ringsR_[obj].resetWithLookahead();
            }
            if (efxAvailable_ && effectSlot_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                lastAppliedRoomPreset_ = -1;
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                    lastAppliedAuxEffect_ = -1;
                }
                applyOpenAlParamsLocked();
            }
            alSourcePlayv(numObjects_ * 2, sources_);
        }
    }

    void processMultiInterleaved(const float* objectInputsFlat, float* outInterleaved, int numFrames) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || numFrames <= 0 || !objectInputsFlat || !outInterleaved) return;
        mediatool_openal::ScopedThreadContext ctxGuard(context_);
        consumePendingOrientationLocked();
        int offset = 0;
        while (offset < numFrames) {
            const int chunk = std::min(frameSize_, numFrames - offset);
            processBlockLocked(objectInputsFlat, numFrames, offset, outInterleaved + static_cast<size_t>(offset) * 2u, chunk);
            offset += chunk;
        }
    }

    int sampleRate() const { return sampleRate_; }
    int frameSize() const { return frameSize_; }
    int limiterLatencyFrames() const { return limiter_.latencySamples(); }
    int directLatencyFrames() const { return dryDelayL_.delaySamples(); }
    int hrtfTailFrames() const { return sofaBank_.tailFrames(); }
    int latencyFrames() const { return limiterLatencyFrames() + directLatencyFrames(); }
    int drainFrames() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        int acoustic = 0;
        if (global_.enabled && hasTail()) {
            const float sec = mediatool_openal::estimateEfxTailSeconds(
                global_.roomPreset, global_.roomWet, global_.reverbDecayScale, global_.auxEffect, global_.auxEffectMix);
            acoustic = static_cast<int>(std::ceil(sec * sampleRate_));
            
        }
        const int hrtfBudget = std::max(hrtfTailFrames(), sofaBank_.tailCapacityFrames());
        return latencyFrames() + frameSize_ + std::max(hrtfBudget, std::min(sampleRate_ * mediatool_openal::kMaxAcousticTailSeconds, acoustic));
    }
    int numObjects() const { return numObjects_; }
    bool hasTail() const {
        return hasTailCached_.load(std::memory_order_acquire);
    }
    bool isSofaLoaded() const {
        return sofaBank_.isLoaded();
    }

private:
    void updateHasTailCacheLocked() {
        const bool tail = efxAvailable_ &&
            ((global_.roomPreset > 0 && global_.roomWet > 0.001f) || (global_.auxEffect > 0 && global_.auxEffectMix > 0.001f));
        hasTailCached_.store(tail, std::memory_order_release);
    }

    void consumePendingOrientationLocked() {
        if (hasPendingOrientation_.exchange(false, std::memory_order_acquire)) {
            listenerYawDeg_ = pendingYawDeg_.load(std::memory_order_relaxed);
            listenerPitchDeg_ = pendingPitchDeg_.load(std::memory_order_relaxed);
            if (initialized_ && global_.motionMode == 3) {
                mediatool_openal::applyListenerOrientation(listenerYawDeg_, listenerPitchDeg_);
                for (int obj = 0; obj < numObjects_; ++obj) {
                    applyObjectPoseLocked(obj, 0.0f, 0.0f);
                }
            }
        }
    }

    void applyObjectPoseLocked(int obj, float azimuthOffsetDeg = 0.0f, float angularVelRadPerSec = 0.0f) {
        const auto& op = objects_[obj];
        const float widthNorm = clampF(op.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float halfAngle = std::min(85.0f, 48.0f * widthNorm);
        const float dist = clampF(op.distanceM, 0.5f, 5.0f, 1.5f);
        const float centerAz = op.azimuthDeg + azimuthOffsetDeg;
        const float azL = centerAz - halfAngle;
        const float azR = centerAz + halfAngle;
        const auto pL = mediatool_openal::directionFromAngles(azL, op.elevationDeg);
        const auto pR = mediatool_openal::directionFromAngles(azR, op.elevationDeg);
        alSource3f(sources_[obj * 2], AL_POSITION, pL.x * dist, pL.y * dist, pL.z * dist);
        alSource3f(sources_[obj * 2 + 1], AL_POSITION, pR.x * dist, pR.y * dist, pR.z * dist);
        mediatool_openal::applySourceVelocityForOrbit(sources_[obj * 2], azL, op.elevationDeg, dist, angularVelRadPerSec);
        mediatool_openal::applySourceVelocityForOrbit(sources_[obj * 2 + 1], azR, op.elevationDeg, dist, angularVelRadPerSec);
        mediatool_openal::applySourceRadius(sources_[obj * 2], global_.sourceRadiusM);
        mediatool_openal::applySourceRadius(sources_[obj * 2 + 1], global_.sourceRadiusM);
        if (efxAvailable_) {
            if (sofaBank_.isLoaded()) {
                for (int ch = 0; ch < 2; ++ch) {
                    const int idx = obj * 2 + ch;
                    if (directFilters_[idx]) {
                        alFilterf(directFilters_[idx], AL_LOWPASS_GAIN, 0.0f);
                        alFilterf(directFilters_[idx], AL_LOWPASS_GAINHF, 0.0f);
                        alSourcei(sources_[idx], AL_DIRECT_FILTER, static_cast<ALint>(directFilters_[idx]));
                    }
                }
            } else {
                mediatool_openal::applyRearHeadDirectFilter(sources_[obj * 2], directFilters_[obj * 2], pL, listenerYawDeg_, listenerPitchDeg_);
                mediatool_openal::applyRearHeadDirectFilter(sources_[obj * 2 + 1], directFilters_[obj * 2 + 1], pR, listenerYawDeg_, listenerPitchDeg_);
            }
        }
    }

    void applyObjectReverbSendLocked(int obj) {
        if (!efxAvailable_ || !effectSlot_) return;
        const bool wantRoom = global_.roomPreset > 0 && global_.roomWet > 0.001f;
        const float sendGain = clampF(objects_[obj].reverbSend, 0.0f, 1.0f, 1.0f);
        if (wantRoom && sendGain > 0.001f) {
            const ALuint flt = sendFilters_[obj];
            if (flt) {
                alFilterf(flt, AL_LOWPASS_GAIN, sendGain);
                alFilterf(flt, AL_LOWPASS_GAINHF, 0.85f);
            }
            const ALint filterId = flt ? static_cast<ALint>(flt) : AL_FILTER_NULL;
            alSource3i(sources_[obj * 2], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(effectSlot_), 0, filterId);
            alSource3i(sources_[obj * 2 + 1], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(effectSlot_), 0, filterId);
        } else {
            alSource3i(sources_[obj * 2], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
            alSource3i(sources_[obj * 2 + 1], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
        }
    }

    void applyOpenAlParamsLocked() {
        if (!context_) return;
        const float azOff = mediatool_openal::computeMotionAzimuthOffsetDeg(global_.motionMode, motionPhaseRad_);
        const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(global_.motionMode, motionPhaseRad_, global_.motionSpeedHz);
        const float airAbs = mediatool_openal::airAbsorptionForRoom(global_.roomPreset);
        for (int obj = 0; obj < numObjects_; ++obj) {
            applyObjectPoseLocked(obj, azOff, angVel);
            alSourcef(sources_[obj * 2], AL_AIR_ABSORPTION_FACTOR, airAbs);
            alSourcef(sources_[obj * 2 + 1], AL_AIR_ABSORPTION_FACTOR, airAbs);
        }
        if (efxAvailable_ && effectSlot_ && reverbEffect_) {
            const bool wantRoom = global_.roomPreset > 0 && global_.roomWet > 0.001f;
            if (wantRoom) {
                const bool reverbDirty =
                    lastAppliedRoomPreset_ != global_.roomPreset ||
                    std::fabs(lastAppliedDecayScale_ - global_.reverbDecayScale) > 0.01f ||
                    std::fabs(lastAppliedBrightness_ - global_.reverbBrightness) > 0.01f ||
                    std::fabs(lastAppliedExternalization_ - global_.externalization) > 0.01f;
                if (reverbDirty) {
                    mediatool_openal::applyEaxReverbPreset(
                        reverbEffect_,
                        global_.roomPreset,
                        global_.reverbDecayScale,
                        global_.reverbBrightness,
                        global_.externalization
                    );
                    alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, static_cast<ALint>(reverbEffect_));
                    lastAppliedRoomPreset_ = global_.roomPreset;
                    lastAppliedDecayScale_ = global_.reverbDecayScale;
                    lastAppliedBrightness_ = global_.reverbBrightness;
                    lastAppliedExternalization_ = global_.externalization;
                }
                const float wetGain = clampF(global_.roomWet, 0.0f, 1.0f, 0.25f);
                alAuxiliaryEffectSlotf(effectSlot_, AL_EFFECTSLOT_GAIN, wetGain);
            }
            for (int obj = 0; obj < numObjects_; ++obj) {
                applyObjectReverbSendLocked(obj);
            }
        }
        if (efxAvailable_ && auxEffectSlot_ && auxEffect_) {
            const bool wantAux = global_.auxEffect > 0 && global_.auxEffectMix > 0.001f;
            if (wantAux) {
                if (lastAppliedAuxEffect_ != global_.auxEffect) {
                    mediatool_openal::applySpatialAuxEffect(auxEffect_, global_.auxEffect);
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, static_cast<ALint>(auxEffect_));
                    lastAppliedAuxEffect_ = global_.auxEffect;
                }
                const float mixGain = clampF(global_.auxEffectMix, 0.0f, 0.8f, 0.25f);
                alAuxiliaryEffectSlotf(auxEffectSlot_, AL_EFFECTSLOT_GAIN, mixGain);
                for (int i = 0; i < numObjects_ * 2; ++i) {
                    alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(auxEffectSlot_), 1, AL_FILTER_NULL);
                }
            } else {
                for (int i = 0; i < numObjects_ * 2; ++i) {
                    alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                }
            }
        }
    }

    void processBlockLocked(
        const float* objectInputsFlat,
        int totalFramesPerObj,
        int frameOffset,
        float* outInterleaved,
        int count
    ) {
        std::fill(sumDryL_.begin(), sumDryL_.begin() + count, 0.0f);
        std::fill(sumDryR_.begin(), sumDryR_.begin() + count, 0.0f);
        std::fill(sumBassL_.begin(), sumBassL_.begin() + count, 0.0f);
        std::fill(sumBassR_.begin(), sumBassR_.begin() + count, 0.0f);

        bool anySolo = false;
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (objects_[obj].solo && !objects_[obj].muted) { anySolo = true; break; }
        }

        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        const float targetBassPreserve = global_.preserveBass ? 1.0f : 0.0f;
        for (int i = 0; i < count; ++i) {
            if (bassPreserveEnv_ < targetBassPreserve) bassPreserveEnv_ = std::min(targetBassPreserve, bassPreserveEnv_ + smoothStep);
            else if (bassPreserveEnv_ > targetBassPreserve) bassPreserveEnv_ = std::max(targetBassPreserve, bassPreserveEnv_ - smoothStep);
            bassEnvBuf_[static_cast<size_t>(i)] = bassPreserveEnv_;
        }

        for (int obj = 0; obj < numObjects_; ++obj) {
            const auto& op = objects_[obj];
            const bool audible = !op.muted && (!anySolo || op.solo);
            const float targetBassGain = mediatool_spatial::bassDistance(op.distanceM);
            const float targetGain = audible ? std::pow(10.0f, clampF(op.gainDb, -24.0f, 12.0f, 0.0f) / 20.0f) : 0.0f;
            const float widthNorm = clampF(op.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
            const float targetSideGain = std::min(widthNorm, 1.0f);
            const float* srcBase = objectInputsFlat +
                (static_cast<size_t>(obj) * static_cast<size_t>(totalFramesPerObj) + static_cast<size_t>(frameOffset)) * 2u;

            for (int i = 0; i < count; ++i) {
                float curGain = smoothedGain_[obj];
                if (curGain < targetGain) curGain = std::min(targetGain, curGain + smoothStep);
                else if (curGain > targetGain) curGain = std::max(targetGain, curGain - smoothStep);
                smoothedGain_[obj] = curGain;

                const float rawL = (std::isfinite(srcBase[i * 2]) ? srcBase[i * 2] : 0.0f) * curGain;
                const float rawR = (std::isfinite(srcBase[i * 2 + 1]) ? srcBase[i * 2 + 1] : 0.0f) * curGain;
                sumDryL_[static_cast<size_t>(i)] += rawL;
                sumDryR_[static_cast<size_t>(i)] += rawR;

                float procL = rawL, procR = rawR;
                { // Always advance crossover state, even when its mix is zero.
                    const float env = bassEnvBuf_[static_cast<size_t>(i)];
                    float bL = 0.0f, bR = 0.0f, hiL = rawL, hiR = rawR;
                    crossL_[obj].split(rawL, bL, hiL);
                    crossR_[obj].split(rawR, bR, hiR);
                    bassGain_[obj] = mediatool_spatial::moveGain(bassGain_[obj], targetBassGain, smoothStep);
                    sumBassL_[static_cast<size_t>(i)] += bL * env * bassGain_[obj];
                    sumBassR_[static_cast<size_t>(i)] += bR * env * bassGain_[obj];
                    procL = rawL * (1.0f - env) + hiL * env;
                    procR = rawR * (1.0f - env) + hiR * env;
                }
                const float mid = 0.5f * (procL + procR);
                smoothedSideGain_[obj] += (targetSideGain - smoothedSideGain_[obj]) * smoothStep;
                const float side = 0.5f * (procL - procR) * smoothedSideGain_[obj];
                const float sL = mid + side;
                const float sR = mid - side;
                ringsL_[obj].pushSample(sL);
                ringsR_[obj].pushSample(sR);
                if (sofaBank_.isLoaded()) {
                    sofaInputs_[obj * 2][static_cast<size_t>(i)] = sL;
                    sofaInputs_[obj * 2 + 1][static_cast<size_t>(i)] = sR;
                }
            }
        }

        float curAzOff = 0.0f;
        if (global_.motionMode == 1 || global_.motionMode == 2) {
            const double speed = static_cast<double>(clampF(global_.motionSpeedHz, 0.02f, 0.35f, 0.08f));
            motionPhaseRad_ += 2.0 * static_cast<double>(mediatool_openal::kPi) * speed *
                (static_cast<double>(count) / static_cast<double>(sampleRate_));
            if (motionPhaseRad_ > 2.0 * static_cast<double>(mediatool_openal::kPi) * 1000.0) {
                motionPhaseRad_ = std::fmod(motionPhaseRad_, 2.0 * static_cast<double>(mediatool_openal::kPi));
            }
            curAzOff = mediatool_openal::computeMotionAzimuthOffsetDeg(global_.motionMode, motionPhaseRad_);
            const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(global_.motionMode, motionPhaseRad_, global_.motionSpeedHz);
            for (int obj = 0; obj < numObjects_; ++obj) {
                applyObjectPoseLocked(obj, curAzOff, angVel);
            }
        }

        const bool useSofa = sofaBank_.isLoaded();
        const bool needOpenAlWet = !useSofa || (efxAvailable_ &&
            ((global_.roomPreset > 0 && global_.roomWet > 0.001f) || (global_.auxEffect > 0 && global_.auxEffectMix > 0.001f)));
        // The callback rings are fed every block. Advance OpenAL even with SOFA wet disabled
        // so re-enabling EFX cannot replay buffered samples from an earlier time.
        // Its output is still mixed only when needOpenAlWet is true.
        {
            for (int s = 0; s < numObjects_ * 2; ++s) {
                ALint state = AL_INITIAL;
                alGetSourcei(sources_[s], AL_SOURCE_STATE, &state);
                if (state != AL_PLAYING) {
                    alSourcePlay(sources_[s]);
                }
            }
            alcRenderSamplesSOFT(device_, renderOut_.data(), count);
        }

        if (useSofa) {
            const float* monoPtrs[kMaxObjects * 2]{};
            float azs[kMaxObjects * 2]{};
            float els[kMaxObjects * 2]{};
            float dists[kMaxObjects * 2]{};
            for (int obj = 0; obj < numObjects_; ++obj) {
                const auto& op = objects_[obj];
                const float wNorm = clampF(op.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
                const float halfAngle = std::min(85.0f, 48.0f * wNorm);
                const float dist = clampF(op.distanceM, 0.5f, 5.0f, 1.5f);
                const float centerAz = op.azimuthDeg + curAzOff;
                monoPtrs[obj * 2] = sofaInputs_[obj * 2].data();
                monoPtrs[obj * 2 + 1] = sofaInputs_[obj * 2 + 1].data();
                azs[obj * 2] = centerAz - halfAngle;
                azs[obj * 2 + 1] = centerAz + halfAngle;
                els[obj * 2] = op.elevationDeg;
                els[obj * 2 + 1] = op.elevationDeg;
                dists[obj * 2] = dist;
                dists[obj * 2 + 1] = dist;
            }
            sofaBank_.processSources(
                monoPtrs, azs, els, dists, 0.72f, listenerYawDeg_, listenerPitchDeg_, sofaOut_.data(), count
            );
        }

        const float targetWet = global_.enabled ? 1.0f : 0.0f;
        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);

            const float dryL = dryDelayL_.process(sumDryL_[static_cast<size_t>(i)]);
            const float dryR = dryDelayR_.process(sumDryR_[static_cast<size_t>(i)]);
            const float bassDelayedL = bassDelayL_.process(sumBassL_[static_cast<size_t>(i)]);
            const float bassDelayedR = bassDelayR_.process(sumBassR_[static_cast<size_t>(i)]);
            // Advance both delay lines even with reverb muted, so enabling
            // reverb does not change timing or replay old delayed samples.
            const float wetL = openAlAlignL_.process(renderOut_[static_cast<size_t>(i * 2)]);
            const float wetR = openAlAlignR_.process(renderOut_[static_cast<size_t>(i * 2 + 1)]);
            const float directWetL = useSofa
                ? (sofaAlignL_.process(sofaOut_[static_cast<size_t>(i * 2)]) + (needOpenAlWet ? wetL : 0.0f))
                : wetL;
            const float directWetR = useSofa
                ? (sofaAlignR_.process(sofaOut_[static_cast<size_t>(i * 2 + 1)]) + (needOpenAlWet ? wetR : 0.0f))
                : wetR;
            const float spL = directWetL + bassDelayedL;
            const float spR = directWetR + bassDelayedR;
            float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
            float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
            headphoneEq_.processStereo(outL, outR);
            limiter_.processStereo(outL, outR);
            outInterleaved[i * 2] = outL;
            outInterleaved[i * 2 + 1] = outR;
        }
    }

    void destroy() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        initialized_ = false;
        sofaBank_.clear();
        if (context_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            const int totalSources = numObjects_ * 2;
            bool hasSrc = false;
            for (int i = 0; i < totalSources; ++i) {
                if (sources_[i]) { hasSrc = true; break; }
            }
            if (hasSrc) {
                alSourceStopv(totalSources, sources_);
                for (int i = 0; i < totalSources; ++i) {
                    if (sources_[i]) {
                        alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
                        alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                        alSourcei(sources_[i], AL_DIRECT_FILTER, AL_FILTER_NULL);
                    }
                }
                alDeleteSources(totalSources, sources_);
                std::fill(std::begin(sources_), std::end(sources_), 0);
            }
            bool hasBuf = false;
            for (int i = 0; i < totalSources; ++i) {
                if (buffers_[i]) { hasBuf = true; break; }
            }
            if (hasBuf) {
                alDeleteBuffers(totalSources, buffers_);
                std::fill(std::begin(buffers_), std::end(buffers_), 0);
            }
            if (effectSlot_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                alDeleteAuxiliaryEffectSlots(1, &effectSlot_);
                effectSlot_ = 0;
            }
            if (reverbEffect_) {
                alDeleteEffects(1, &reverbEffect_);
                reverbEffect_ = 0;
            }
            bool hasFilter = false;
            for (int obj = 0; obj < numObjects_; ++obj) {
                if (sendFilters_[obj]) { hasFilter = true; break; }
            }
            if (hasFilter) {
                alDeleteFilters(numObjects_, sendFilters_);
                std::fill(std::begin(sendFilters_), std::end(sendFilters_), 0);
            }
            if (auxEffectSlot_) {
                alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                alDeleteAuxiliaryEffectSlots(1, &auxEffectSlot_);
                auxEffectSlot_ = 0;
            }
            if (auxEffect_) {
                alDeleteEffects(1, &auxEffect_);
                auxEffect_ = 0;
            }
            bool hasDirect = false;
            for (int i = 0; i < totalSources; ++i) {
                if (directFilters_[i]) { hasDirect = true; break; }
            }
            if (hasDirect) {
                alDeleteFilters(totalSources, directFilters_);
                std::fill(std::begin(directFilters_), std::end(directFilters_), 0);
            }
        }
        if (alcGetCurrentContext() == context_) {
            alcMakeContextCurrent(nullptr);
        }
        if (context_) {
            alcDestroyContext(context_);
            context_ = nullptr;
        }
        if (device_) {
            alcCloseDevice(device_);
            device_ = nullptr;
        }
    }

    int sampleRate_;
    int frameSize_;
    int numObjects_;
    std::string sofaPath_;
    bool exportMode_ = false;

    std::mutex audioMutex_;
    bool initialized_ = false;
    bool efxAvailable_ = false;
    int lastAppliedRoomPreset_ = -1;
    float lastAppliedDecayScale_ = -1.0f;
    float lastAppliedBrightness_ = -1.0f;
    float lastAppliedExternalization_ = -1.0f;
    int lastAppliedAuxEffect_ = -1;
    double motionPhaseRad_ = 0.0;
    float listenerYawDeg_ = 0.0f;
    float listenerPitchDeg_ = 0.0f;
    float wetMixEnvelope_ = 1.0f;
    float bassPreserveEnv_ = 1.0f;
    float bassGain_[kMaxObjects] = {};
    float smoothedGain_[kMaxObjects] = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f};
    float smoothedSideGain_[kMaxObjects] = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f};

    MultiGlobalParams global_{};
    ObjectPoseParams objects_[kMaxObjects]{};
    mediatool_openal::LR4Crossover crossL_[kMaxObjects]{};
    mediatool_openal::LR4Crossover crossR_[kMaxObjects]{};
    mediatool_openal::FixedDelayLine sofaAlignL_{}, sofaAlignR_{};
    mediatool_openal::FixedDelayLine openAlAlignL_{}, openAlAlignR_{};
    mediatool_openal::FixedDelayLine bassDelayL_{};
    mediatool_openal::FixedDelayLine bassDelayR_{};
    mediatool_openal::FixedDelayLine dryDelayL_{};
    mediatool_openal::FixedDelayLine dryDelayR_{};
    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};
    mediatool_openal::LookaheadLimiter limiter_{};

    std::vector<float> sumDryL_, sumDryR_, sumBassL_, sumBassR_, bassEnvBuf_, renderOut_;
    mediatool_openal::SteamSofaBinauralBank sofaBank_{};
    std::vector<float> sofaInputs_[kMaxObjects * 2];
    std::vector<float> sofaOut_;

    ALCdevice* device_ = nullptr;
    ALCcontext* context_ = nullptr;
    ALuint buffers_[kMaxObjects * 2]{};
    ALuint sources_[kMaxObjects * 2]{};
    ALuint effectSlot_ = 0;
    ALuint reverbEffect_ = 0;
    ALuint auxEffectSlot_ = 0;
    ALuint auxEffect_ = 0;
    ALuint sendFilters_[kMaxObjects]{};
    ALuint directFilters_[kMaxObjects * 2]{};
    mediatool_openal::MonoRingBuffer ringsL_[kMaxObjects]{};
    mediatool_openal::MonoRingBuffer ringsR_[kMaxObjects]{};
    std::atomic<bool> hasPendingOrientation_{false};
    std::atomic<float> pendingYawDeg_{0.0f};
    std::atomic<float> pendingPitchDeg_{0.0f};
    std::atomic<bool> hasTailCached_{false};
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeCreateMultiSession(
    JNIEnv* env,
    jobject,
    jint sampleRate,
    jint frameSize,
    jint numObjects,
    jstring sofaPathJ
) {
    const std::string sofaPath = jstrToStd(env, sofaPathJ);
    auto* session = new MultiObjectSpatialSession(sampleRate, frameSize, numObjects, sofaPath, true);
    std::string err;
    if (!session->init(err)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "multi init failed: %s", err.c_str());
        delete session;
        return 0L;
    }
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateMultiGlobalParams(
    JNIEnv*,
    jobject,
    jlong handle,
    jboolean enabled,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix
) {
    if (handle == 0L) return;
    MultiGlobalParams p{};
    p.enabled = (enabled == JNI_TRUE);
    p.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    p.roomWet = clampF(roomWet, 0.0f, 1.0f, 0.25f);
    p.preserveBass = (preserveBass == JNI_TRUE);
    p.sourceRadiusM = clampF(sourceRadiusM, 0.0f, 1.5f, 0.35f);
    p.reverbDecayScale = clampF(reverbDecayScale, 0.4f, 2.0f, 1.0f);
    p.reverbBrightness = clampF(reverbBrightness, 0.2f, 1.5f, 1.0f);
    p.motionMode = std::max(0, std::min(3, static_cast<int>(motionMode)));
    p.motionSpeedHz = clampF(motionSpeedHz, 0.02f, 0.35f, 0.08f);
    p.externalization = clampF(externalization, 0.0f, 1.0f, 0.5f);
    p.auxEffect = std::max(0, std::min(2, static_cast<int>(auxEffect)));
    p.auxEffectMix = clampF(auxEffectMix, 0.0f, 0.8f, 0.25f);
    reinterpret_cast<MultiObjectSpatialSession*>(handle)->updateGlobal(p);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateMultiListenerOrientation(
    JNIEnv*,
    jobject,
    jlong handle,
    jfloat yawDeg,
    jfloat pitchDeg
) {
    if (handle == 0L) return;
    reinterpret_cast<MultiObjectSpatialSession*>(handle)->updateListenerOrientation(yawDeg, pitchDeg);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateMultiObjectParams(
    JNIEnv*,
    jobject,
    jlong handle,
    jint objIndex,
    jfloat widthPercent,
    jfloat elevationDeg,
    jfloat azimuthDeg,
    jfloat distanceM,
    jfloat gainDb,
    jboolean muted,
    jboolean solo,
    jfloat reverbSend
) {
    if (handle == 0L) return;
    ObjectPoseParams op{};
    op.widthPercent = clampF(widthPercent, 0.0f, 150.0f, 100.0f);
    op.elevationDeg = clampF(elevationDeg, -60.0f, 90.0f, 0.0f);
    op.azimuthDeg = clampF(azimuthDeg, -180.0f, 180.0f, 0.0f);
    op.distanceM = clampF(distanceM, 0.8f, 5.0f, 1.5f);
    op.gainDb = clampF(gainDb, -24.0f, 12.0f, 0.0f);
    op.muted = (muted == JNI_TRUE);
    op.solo = (solo == JNI_TRUE);
    op.reverbSend = clampF(reverbSend, 0.0f, 1.0f, 1.0f);
    reinterpret_cast<MultiObjectSpatialSession*>(handle)->updateObject(objIndex, op);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeSetMultiHeadphoneEq(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloat preampDb,
    jintArray typesJ,
    jfloatArray freqsJ,
    jfloatArray gainsJ,
    jfloatArray qsJ
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<MultiObjectSpatialSession*>(handle);
    int count = 0;
    if (typesJ && freqsJ && gainsJ && qsJ) {
        count = std::min<int>(
            mediatool_spatial::kMaxEqBands,
            std::min<int>(
                std::min<int>(env->GetArrayLength(typesJ), env->GetArrayLength(freqsJ)),
                std::min<int>(env->GetArrayLength(gainsJ), env->GetArrayLength(qsJ))
            )
        );
    }
    if (count <= 0) {
        session->setHeadphoneEq(0.0f, nullptr, nullptr, nullptr, nullptr, 0);
        return;
    }
    jint* t = env->GetIntArrayElements(typesJ, nullptr);
    jfloat* f = env->GetFloatArrayElements(freqsJ, nullptr);
    jfloat* g = env->GetFloatArrayElements(gainsJ, nullptr);
    jfloat* q = env->GetFloatArrayElements(qsJ, nullptr);
    if (t && f && g && q) {
        int typesBuf[mediatool_spatial::kMaxEqBands];
        for (int i = 0; i < count; ++i) typesBuf[i] = static_cast<int>(t[i]);
        session->setHeadphoneEq(preampDb, typesBuf, f, g, q, count);
    }
    if (t) env->ReleaseIntArrayElements(typesJ, t, JNI_ABORT);
    if (f) env->ReleaseFloatArrayElements(freqsJ, f, JNI_ABORT);
    if (g) env->ReleaseFloatArrayElements(gainsJ, g, JNI_ABORT);
    if (q) env->ReleaseFloatArrayElements(qsJ, q, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeProcessMultiInterleaved(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloatArray objectInputsFlat,
    jfloatArray outputArray,
    jint numFrames
) {
    if (handle == 0L || !objectInputsFlat || !outputArray || numFrames <= 0) return;
    auto* session = reinterpret_cast<MultiObjectSpatialSession*>(handle);
    const jsize inLen = env->GetArrayLength(objectInputsFlat);
    const jsize outLen = env->GetArrayLength(outputArray);
    const int64_t needIn = static_cast<int64_t>(session->numObjects()) * static_cast<int64_t>(numFrames) * 2LL;
    const int64_t needOut = static_cast<int64_t>(numFrames) * 2LL;
    if (inLen < needIn || outLen < needOut) return;
    jfloat* inPtr = env->GetFloatArrayElements(objectInputsFlat, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outputArray, nullptr);
    if (inPtr && outPtr) {
        session->processMultiInterleaved(inPtr, outPtr, numFrames);
    }
    if (inPtr) env->ReleaseFloatArrayElements(objectInputsFlat, inPtr, JNI_ABORT);
    if (outPtr) env->ReleaseFloatArrayElements(outputArray, outPtr, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeResetMultiSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle != 0L) reinterpret_cast<MultiObjectSpatialSession*>(handle)->reset();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeIsMultiSofaLoaded(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    return reinterpret_cast<MultiObjectSpatialSession*>(handle)->isSofaLoaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeDestroyMultiSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle != 0L) delete reinterpret_cast<MultiObjectSpatialSession*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeRenderMultiFiles(
    JNIEnv* env,
    jobject,
    jobjectArray inputPathsJ,
    jstring outputPathJ,
    jstring sofaPathJ,
    jint sampleRate,
    jint frameSize,
    jboolean enabled,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix,
    jfloatArray widthsJ,
    jfloatArray elevationsJ,
    jfloatArray azimuthsJ,
    jfloatArray distancesJ,
    jfloatArray gainsJ,
    jbooleanArray mutesJ,
    jbooleanArray solosJ,
    jfloatArray reverbSendsJ,
    jbooleanArray loopsJ,
    jfloat eqPreampDb,
    jintArray eqTypesJ,
    jfloatArray eqFreqsJ,
    jfloatArray eqGainsJ,
    jfloatArray eqQsJ,
    jboolean flushTail
) {
    mediatool_openal::ScopedRenderCancelReset cancelGuard;
    if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
    if (!inputPathsJ) return JNI_FALSE;
    const int numObjects = std::min<int>(kMaxObjects, env->GetArrayLength(inputPathsJ));
    if (numObjects <= 0) return JNI_FALSE;

    std::vector<std::string> paths;
    paths.reserve(static_cast<size_t>(numObjects));
    for (int i = 0; i < numObjects; ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(inputPathsJ, i));
        paths.push_back(jstrToStd(env, s));
        env->DeleteLocalRef(s);
    }

    const std::string sofaPath = jstrToStd(env, sofaPathJ);
    MultiObjectSpatialSession session(sampleRate, frameSize, numObjects, sofaPath, false);
    std::string err;
    if (!session.init(err)) return JNI_FALSE;
    if (!sofaPath.empty() && !session.isSofaLoaded()) return JNI_FALSE;

    MultiGlobalParams gp{};
    gp.enabled = (enabled == JNI_TRUE);
    gp.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    gp.roomWet = clampF(roomWet, 0.0f, 1.0f, 0.25f);
    gp.preserveBass = (preserveBass == JNI_TRUE);
    gp.sourceRadiusM = clampF(sourceRadiusM, 0.0f, 1.5f, 0.35f);
    gp.reverbDecayScale = clampF(reverbDecayScale, 0.4f, 2.0f, 1.0f);
    gp.reverbBrightness = clampF(reverbBrightness, 0.2f, 1.5f, 1.0f);
    gp.motionMode = (motionMode == 1 || motionMode == 2) ? static_cast<int>(motionMode) : 0;
    gp.motionSpeedHz = clampF(motionSpeedHz, 0.02f, 0.35f, 0.08f);
    gp.externalization = clampF(externalization, 0.0f, 1.0f, 0.5f);
    gp.auxEffect = std::max(0, std::min(2, static_cast<int>(auxEffect)));
    gp.auxEffectMix = clampF(auxEffectMix, 0.0f, 0.8f, 0.25f);
    session.updateGlobal(gp);

    const int wLen = widthsJ ? env->GetArrayLength(widthsJ) : 0;
    const int elLen = elevationsJ ? env->GetArrayLength(elevationsJ) : 0;
    const int azLen = azimuthsJ ? env->GetArrayLength(azimuthsJ) : 0;
    const int dLen = distancesJ ? env->GetArrayLength(distancesJ) : 0;
    const int gLen = gainsJ ? env->GetArrayLength(gainsJ) : 0;
    const int mLen = mutesJ ? env->GetArrayLength(mutesJ) : 0;
    const int soLen = solosJ ? env->GetArrayLength(solosJ) : 0;
    const int rsLen = reverbSendsJ ? env->GetArrayLength(reverbSendsJ) : 0;
    jfloat* w = widthsJ ? env->GetFloatArrayElements(widthsJ, nullptr) : nullptr;
    jfloat* el = elevationsJ ? env->GetFloatArrayElements(elevationsJ, nullptr) : nullptr;
    jfloat* az = azimuthsJ ? env->GetFloatArrayElements(azimuthsJ, nullptr) : nullptr;
    jfloat* d = distancesJ ? env->GetFloatArrayElements(distancesJ, nullptr) : nullptr;
    jfloat* g = gainsJ ? env->GetFloatArrayElements(gainsJ, nullptr) : nullptr;
    jboolean* m = mutesJ ? env->GetBooleanArrayElements(mutesJ, nullptr) : nullptr;
    jboolean* so = solosJ ? env->GetBooleanArrayElements(solosJ, nullptr) : nullptr;
    jfloat* rs = reverbSendsJ ? env->GetFloatArrayElements(reverbSendsJ, nullptr) : nullptr;
    for (int i = 0; i < numObjects; ++i) {
        ObjectPoseParams op{};
        if (w && i < wLen) op.widthPercent = w[i];
        if (el && i < elLen) op.elevationDeg = el[i];
        if (az && i < azLen) op.azimuthDeg = az[i];
        if (d && i < dLen) op.distanceM = d[i];
        if (g && i < gLen) op.gainDb = g[i];
        if (m && i < mLen) op.muted = (m[i] == JNI_TRUE);
        if (so && i < soLen) op.solo = (so[i] == JNI_TRUE);
        if (rs && i < rsLen) op.reverbSend = clampF(rs[i], 0.0f, 1.0f, 1.0f);
        session.updateObject(i, op);
    }
    if (w) env->ReleaseFloatArrayElements(widthsJ, w, JNI_ABORT);
    if (el) env->ReleaseFloatArrayElements(elevationsJ, el, JNI_ABORT);
    if (az) env->ReleaseFloatArrayElements(azimuthsJ, az, JNI_ABORT);
    if (d) env->ReleaseFloatArrayElements(distancesJ, d, JNI_ABORT);
    if (g) env->ReleaseFloatArrayElements(gainsJ, g, JNI_ABORT);
    if (m) env->ReleaseBooleanArrayElements(mutesJ, m, JNI_ABORT);
    if (so) env->ReleaseBooleanArrayElements(solosJ, so, JNI_ABORT);
    if (rs) env->ReleaseFloatArrayElements(reverbSendsJ, rs, JNI_ABORT);

    int eqCount = 0;
    if (eqTypesJ && eqFreqsJ && eqGainsJ && eqQsJ) {
        eqCount = std::min<int>(
            mediatool_spatial::kMaxEqBands,
            std::min<int>(
                std::min<int>(env->GetArrayLength(eqTypesJ), env->GetArrayLength(eqFreqsJ)),
                std::min<int>(env->GetArrayLength(eqGainsJ), env->GetArrayLength(eqQsJ))
            )
        );
    }
    if (eqCount > 0) {
        jint* et = env->GetIntArrayElements(eqTypesJ, nullptr);
        jfloat* ef = env->GetFloatArrayElements(eqFreqsJ, nullptr);
        jfloat* eg = env->GetFloatArrayElements(eqGainsJ, nullptr);
        jfloat* eq = env->GetFloatArrayElements(eqQsJ, nullptr);
        if (et && ef && eg && eq) {
            int tb[mediatool_spatial::kMaxEqBands];
            for (int i = 0; i < eqCount; ++i) tb[i] = static_cast<int>(et[i]);
            session.setHeadphoneEq(eqPreampDb, tb, ef, eg, eq, eqCount);
        }
        if (et) env->ReleaseIntArrayElements(eqTypesJ, et, JNI_ABORT);
        if (ef) env->ReleaseFloatArrayElements(eqFreqsJ, ef, JNI_ABORT);
        if (eg) env->ReleaseFloatArrayElements(eqGainsJ, eg, JNI_ABORT);
        if (eq) env->ReleaseFloatArrayElements(eqQsJ, eq, JNI_ABORT);
    }

    session.reset();

    std::vector<bool> loops(static_cast<size_t>(numObjects), false);
    if (loopsJ) {
        jboolean* lp = env->GetBooleanArrayElements(loopsJ, nullptr);
        if (lp) {
            const int len = std::min<int>(numObjects, env->GetArrayLength(loopsJ));
            for (int i = 0; i < len; ++i) loops[static_cast<size_t>(i)] = (lp[i] == JNI_TRUE);
            env->ReleaseBooleanArrayElements(loopsJ, lp, JNI_ABORT);
        }
    }

    std::vector<std::ifstream> inputs(static_cast<size_t>(numObjects));
    std::vector<int64_t> objTotalFrames(static_cast<size_t>(numObjects), 0);
    std::vector<int64_t> objCursorFrames(static_cast<size_t>(numObjects), 0);
    std::vector<SpatialLoopSeam> loopSeams(static_cast<size_t>(numObjects));
    int64_t maxTotalFrames = 0;
    constexpr int64_t kBytesPerStereoFrame = static_cast<int64_t>(2 * sizeof(float));

    for (int i = 0; i < numObjects; ++i) {
        inputs[static_cast<size_t>(i)].open(paths[static_cast<size_t>(i)], std::ios::binary | std::ios::ate);
        if (!inputs[static_cast<size_t>(i)]) return JNI_FALSE;
        const std::streampos sz = inputs[static_cast<size_t>(i)].tellg();
        if (sz <= std::streampos(0) || static_cast<int64_t>(sz) % kBytesPerStereoFrame != 0) return JNI_FALSE;
        const int64_t frames = static_cast<int64_t>(sz) / kBytesPerStereoFrame;
        objTotalFrames[static_cast<size_t>(i)] = frames;
        if (frames > maxTotalFrames) maxTotalFrames = frames;
        if (loops[static_cast<size_t>(i)] && frames >= 2) {
            float head[4], tail[4];
            auto& input = inputs[static_cast<size_t>(i)];
            input.seekg(0, std::ios::beg);
            input.read(reinterpret_cast<char*>(head), sizeof(head));
            if (!input) return JNI_FALSE;
            input.seekg((frames - 2) * kBytesPerStereoFrame, std::ios::beg);
            input.read(reinterpret_cast<char*>(tail), sizeof(tail));
            if (!input) return JNI_FALSE;
            loopSeams[static_cast<size_t>(i)] = SpatialLoopSeam(frames, sampleRate, head, tail);
        }
        inputs[static_cast<size_t>(i)].seekg(0, std::ios::beg);
        if (!inputs[static_cast<size_t>(i)]) return JNI_FALSE;
    }
    if (maxTotalFrames <= 0) return JNI_FALSE;

    std::ofstream outFile(jstrToStd(env, outputPathJ), std::ios::binary | std::ios::trunc);
    if (!outFile) return JNI_FALSE;

    const int blockFrames = session.frameSize();
    std::vector<float> flatIn(static_cast<size_t>(numObjects) * static_cast<size_t>(blockFrames) * 2u, 0.0f);
    std::vector<float> outBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);

    // Skip limiter delay. For video, also align the measured direct arrival.
    int skipFrames = flushTail == JNI_TRUE ? session.limiterLatencyFrames() : session.latencyFrames();
    int64_t writtenFrames = 0;
    auto writeFrames = [&](const float* samples, int count, int64_t limit) -> bool {
        const int skip = std::min(skipFrames, count);
        skipFrames -= skip;
        samples += static_cast<size_t>(skip) * 2u;
        count -= skip;
        count = static_cast<int>(std::min<int64_t>(count, std::max<int64_t>(0, limit - writtenFrames)));
        if (count > 0) {
            for (int i = 0; i < count * 2; ++i) {
                if (!std::isfinite(samples[i]) || std::fabs(samples[i]) > 1.000001f) return false;
            }
            outFile.write(reinterpret_cast<const char*>(samples),
                static_cast<std::streamsize>(count) * 2 * sizeof(float));
            writtenFrames += count;
        }
        return outFile.good();
    };
    int64_t renderedFrames = 0;
    int lastBlockFrames = 0;
    while (renderedFrames < maxTotalFrames) {
        if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
        const int stepFrames = static_cast<int>(std::min<int64_t>(blockFrames, maxTotalFrames - renderedFrames));
        std::fill(flatIn.begin(), flatIn.end(), 0.0f);
        for (int obj = 0; obj < numObjects; ++obj) {
            const size_t uobj = static_cast<size_t>(obj);
            const int64_t totalObj = objTotalFrames[uobj];
            if (totalObj <= 0) continue;
            float* dst = flatIn.data() + uobj * static_cast<size_t>(blockFrames) * 2u;
            int filled = 0;
            while (filled < stepFrames) {
                int64_t cur = objCursorFrames[uobj];
                if (cur >= totalObj) {
                    if (!loops[uobj]) break;
                    inputs[uobj].clear();
                    inputs[uobj].seekg(0, std::ios::beg);
                    if (!inputs[uobj]) return JNI_FALSE;
                    cur = 0;
                    objCursorFrames[uobj] = 0;
                }
                const int want = static_cast<int>(std::min<int64_t>(stepFrames - filled, totalObj - cur));
                inputs[uobj].read(
                    reinterpret_cast<char*>(dst + static_cast<size_t>(filled) * 2u),
                    static_cast<std::streamsize>(want) * static_cast<std::streamsize>(kBytesPerStereoFrame)
                );
                const auto bytesRead = inputs[uobj].gcount();
                if (inputs[uobj].bad() || bytesRead != static_cast<std::streamsize>(want) * kBytesPerStereoFrame) return JNI_FALSE;
                const int got = want;
                for (int sample = 0; sample < got * 2; ++sample) {
                    if (!std::isfinite(dst[filled * 2 + sample])) return JNI_FALSE;
                }
                if (loops[uobj]) loopSeams[uobj].apply(dst + static_cast<size_t>(filled) * 2u, got, cur, renderedFrames + filled, maxTotalFrames);
                filled += got;
                objCursorFrames[uobj] = cur + got;
            }
        }
        session.processMultiInterleaved(flatIn.data(), outBuf.data(), blockFrames);
        renderedFrames += stepFrames;
        lastBlockFrames = stepFrames;
        if (!writeFrames(outBuf.data(), stepFrames, renderedFrames)) return JNI_FALSE;
    }

    int acousticTail = 0;
    if (flushTail == JNI_TRUE && gp.enabled && session.hasTail()) {
        const float tailSec = mediatool_openal::estimateEfxTailSeconds(
            gp.roomPreset, gp.roomWet, gp.reverbDecayScale, gp.auxEffect, gp.auxEffectMix);
        acousticTail = std::min(session.sampleRate() * mediatool_openal::kMaxAcousticTailSeconds, static_cast<int>(std::ceil(tailSec * session.sampleRate())));
    }
    const int hrtfTail = flushTail == JNI_TRUE ? session.hrtfTailFrames() : 0;
    const bool hrtfDominates = hrtfTail >= acousticTail;
    acousticTail = std::max(acousticTail, hrtfTail);
    // The padded end of the last DSP block is valid audio; consume it before advancing the engine.
    const int64_t targetFrames = renderedFrames + acousticTail +
        (flushTail == JNI_TRUE ? session.directLatencyFrames() + session.frameSize() : 0);
    const int fadeFrames = hrtfDominates ? 0 : std::min(acousticTail / 3, session.sampleRate() / 50);
    auto writeTail = [&](float* samples, int count) -> bool {
        const int skip = std::min(skipFrames, count);
        for (int i = skip; i < count; ++i) {
            const int64_t frame = writtenFrames + i - skip;
            if (fadeFrames > 0 && frame >= targetFrames - fadeFrames) {
                const float gain = std::max(0.0f, static_cast<float>(targetFrames - 1 - frame) / std::max(1, fadeFrames - 1));
                samples[2 * i] *= gain;
                samples[2 * i + 1] *= gain;
            }
        }
        return writeFrames(samples, count, targetFrames);
    };
    if (lastBlockFrames < blockFrames && !writeTail(outBuf.data() + 2 * lastBlockFrames, blockFrames - lastBlockFrames)) return JNI_FALSE;
    std::fill(flatIn.begin(), flatIn.end(), 0.0f);
    while (writtenFrames < targetFrames) {
        if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
        session.processMultiInterleaved(flatIn.data(), outBuf.data(), blockFrames);
        if (!writeTail(outBuf.data(), blockFrames)) return JNI_FALSE;
    }

    outFile.flush();
    return outFile.good() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeMultiLatencyFrames(JNIEnv*, jobject, jlong handle) {
    return handle ? reinterpret_cast<MultiObjectSpatialSession*>(handle)->latencyFrames() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeMultiDrainFrames(JNIEnv*, jobject, jlong handle) {
    return handle ? reinterpret_cast<MultiObjectSpatialSession*>(handle)->drainFrames() : 0;
}
