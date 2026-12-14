#pragma once

#include <phonon.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <limits>
#include <string>
#include <thread>
#include <vector>

#include "headphone_eq.h"
#include "openal_spatial_common.h"
#include "spatial_response.h"
#include "propagation_delay.h"
#include "environment_ambisonics.h"
#include "environment_dsp_lane_pool.h"

namespace mediatool_env {

constexpr int kMaxEnvironmentSources = 8;
constexpr int kMaxWallObstacles = 32;

struct RoomDimensions {
    float widthX = 6.0f;   // Left (-X) to Right (+X), meters
    float lengthY = 8.0f;  // Back (-Y) to Front (+Y), meters
    float heightZ = 3.2f;  // Floor (0) to Ceiling (+Z), meters
};

struct ListenerPose {
    float x = 0.0f;        // Architectural X (right), meters
    float y = 0.0f;        // Architectural Y (forward), meters
    float z = 1.65f;       // Architectural Z (height above floor), meters
    float yawDeg = 0.0f;   // 0 = facing +Y (front wall), +90 = facing +X (right wall)
    float pitchDeg = 0.0f; // +pitch = looking up (+Z)
    float rollDeg = 0.0f;  // +roll = tilting head right
};

struct WallObstacle {
    float centerX = 0.0f;
    float centerY = 0.0f;
    float centerZ = 1.5f;
    float width = 2.0f;      // Wall span in local X, meters
    float height = 3.0f;     // Wall height in Z, meters
    float thickness = 0.2f;  // Wall thickness in local Y, meters
    float yawDeg = 0.0f;     // Rotation around vertical Z axis
    IPLMaterial material{};
};

struct SourceSpec {
    float x = 0.0f;
    float y = 2.0f;
    float z = 1.5f;
    float radiusM = 0.25f;
    float gain = 1.0f;
    float directivityWeight = 0.0f; // 0 = omnidirectional, 0.5 = cardioid
    float directivityPower = 1.0f;
    float yawDeg = 180.0f;          // Default facing back toward listener (-Y)
    float pitchDeg = 0.0f;
    bool active = true;
};

struct QualitySettings {
    int numRays = 2048;
    int numBounces = 6;
    float durationSec = 1.8f;
    int ambisonicsOrder = 1;       // 1/2/3: 4/9/16 ACN channels
    int occlusionSamples = 32;
    int numTransmissionRays = 2;
    float hybridTransitionSec = 0.6f;
    float hybridOverlap = 0.25f;
    float directMix = 1.0f;
    float reflectionsMix = 1.0f;
    bool enableOcclusion = true;
    bool enableTransmission = true;
    bool enableAirAbsorption = true;
    bool enableReflections = true;
    bool enableDoppler = false;
};

struct SourceTelemetry {
    float distanceM = 0.0f;
    float distanceAttenuation = 1.0f;
    float occlusion = 1.0f;
    float transmissionLow = 1.0f;
    float transmissionMid = 1.0f;
    float transmissionHigh = 1.0f;
    float airAbsorptionLow = 1.0f;
    float airAbsorptionMid = 1.0f;
    float airAbsorptionHigh = 1.0f;
    float reverbTimeLow = 0.0f;
    float reverbTimeMid = 0.0f;
    float reverbTimeHigh = 0.0f;
};

inline float clampF(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return std::max(lo, std::min(hi, v));
}

inline float wrapAngleDeg(float deg) {
    if (!std::isfinite(deg)) return 0.0f;
    float w = std::fmod(deg + 180.0f, 360.0f);
    if (w < 0.0f) w += 360.0f;
    return w - 180.0f;
}

inline IPLMaterial sanitizeMaterial(const IPLMaterial& m) {
    IPLMaterial out{};
    for (int i = 0; i < IPL_NUM_BANDS; ++i) {
        out.absorption[i] = clampF(m.absorption[i], 0.005f, 0.995f, 0.15f);
        out.transmission[i] = clampF(m.transmission[i], 0.0f, 1.0f, 0.05f);
    }
    out.scattering = clampF(m.scattering, 0.0f, 1.0f, 0.1f);
    return out;
}

// Coordinate conversion:
// Architectural space: +X = right, +Y = forward, +Z = up (floor at Z=0)
// Steam Audio right-handed space: +X = right, +Y = up, -Z = forward
inline IPLVector3 archToSteam(float ax, float ay, float az) {
    return IPLVector3{ax, az, -ay};
}

inline IPLVector3 normalizeVec(const IPLVector3& v, const IPLVector3& fallback) {
    const float len = std::sqrt(v.x * v.x + v.y * v.y + v.z * v.z);
    if (len < 1e-6f || !std::isfinite(len)) return fallback;
    const float inv = 1.0f / len;
    return IPLVector3{v.x * inv, v.y * inv, v.z * inv};
}

inline IPLVector3 crossVec(const IPLVector3& a, const IPLVector3& b) {
    return IPLVector3{
        a.y * b.z - a.z * b.y,
        a.z * b.x - a.x * b.z,
        a.x * b.y - a.y * b.x
    };
}

inline IPLCoordinateSpace3 poseToSteamSpace(
    float ax, float ay, float az,
    float yawDeg, float pitchDeg, float rollDeg
) {
    constexpr float kDegToRad = 3.14159265358979323846f / 180.0f;
    const float yaw = clampF(yawDeg, -180.0f, 180.0f, 0.0f) * kDegToRad;
    const float pitch = clampF(pitchDeg, -85.0f, 85.0f, 0.0f) * kDegToRad;
    const float roll = clampF(rollDeg, -60.0f, 60.0f, 0.0f) * kDegToRad;

    const float cosP = std::cos(pitch);
    const float sinP = std::sin(pitch);
    const float sinY = std::sin(yaw);
    const float cosY = std::cos(yaw);

    // Architectural yaw=0 faces +Y -> Steam Audio -Z; yaw=+90 faces +X -> Steam Audio +X.
    const IPLVector3 ahead = normalizeVec(
        IPLVector3{cosP * sinY, sinP, -cosP * cosY},
        IPLVector3{0.0f, 0.0f, -1.0f}
    );
    const IPLVector3 worldUp{0.0f, 1.0f, 0.0f};
    IPLVector3 right = normalizeVec(crossVec(ahead, worldUp), IPLVector3{1.0f, 0.0f, 0.0f});
    IPLVector3 up = normalizeVec(crossVec(right, ahead), worldUp);

    if (std::fabs(roll) > 1e-5f) {
        const float cosR = std::cos(roll);
        const float sinR = std::sin(roll);
        const IPLVector3 rRolled{
            right.x * cosR - up.x * sinR,
            right.y * cosR - up.y * sinR,
            right.z * cosR - up.z * sinR
        };
        const IPLVector3 uRolled{
            right.x * sinR + up.x * cosR,
            right.y * sinR + up.y * cosR,
            right.z * sinR + up.z * cosR
        };
        right = normalizeVec(rRolled, right);
        up = normalizeVec(uRolled, up);
    }

    IPLCoordinateSpace3 space{};
    space.right = right;
    space.up = up;
    space.ahead = ahead;
    space.origin = archToSteam(ax, ay, az);
    return space;
}

class SteamAudioEnvironmentEngine {
public:
    SteamAudioEnvironmentEngine() = default;
    ~SteamAudioEnvironmentEngine() { shutdown(); }

    SteamAudioEnvironmentEngine(const SteamAudioEnvironmentEngine&) = delete;
    SteamAudioEnvironmentEngine& operator=(const SteamAudioEnvironmentEngine&) = delete;

    bool init(
        int sampleRate,
        int frameSize,
        int maxSources,
        int maxOrder,
        float maxDurationSec,
        const char* sofaFilePath,
        std::string& errorOut,
        int lazyMusicSlots = 0,
        bool fullConvolution = false,
        int simulationThreads = 2,
        int dspThreads = 1
    ) {
        shutdown();
        if (dspThreads < 1 || dspThreads > DspLanePool::kMaxLanes) {
            errorOut = "Invalid DSP worker count";
            return false;
        }
        dspThreads_ = std::max(1, std::min(dspThreads, maxSources));
        parallelDspEnabled_ = true;
        useReflectionMixer_ = true;
        for (auto& value : dspStats_) value.store(0, std::memory_order_relaxed);

        sampleRate_ = std::max(16000, std::min(96000, sampleRate));
        frameSize_ = std::max(128, std::min(2048, frameSize));
        numSources_ = std::max(1, std::min(kMaxEnvironmentSources, maxSources));
        if (!supportsAmbisonics(maxOrder)) {
            errorOut = "Ambisonics order exceeds supported binaural decoder";
            return false;
        }
        maxOrder_ = maxOrder; // requested room capability, not allocated capacity
        allocatedOrder_ = reflectionCapacityOrder(maxOrder_, fullConvolution ? maxOrder_ : 1);
        if (!validIrDuration(maxDurationSec)) {
            errorOut = "IR duration exceeds representable capacity";
            return false;
        }
        maxDurationSec_ = maxDurationSec;
        maxAmbisonicChannels_ = ambisonicChannels(allocatedOrder_);
        maxIrSamples_ = irSamples(maxDurationSec_);
        quality_.durationSec = std::min(quality_.durationSec, maxDurationSec_);

        // ~10 ms 1-pole smoothing coefficient for click-free gain & mix transitions
        gainSmoothCoeff_ = 1.0f - std::exp(-1.0f / std::max(1.0f, 0.010f * static_cast<float>(sampleRate_)));
        const float frameSec = static_cast<float>(frameSize_) / static_cast<float>(sampleRate_);
        // Smooth walking glide (~85 ms time constant) & adaptive head-turn smoothing (15–35 ms)
        posSmoothAlpha_ = 1.0f - std::exp(-frameSec / 0.085f);
        oriSmoothAlpha_ = 1.0f - std::exp(-frameSec / 0.035f);
        turnSmoothAlpha_ = 1.0f - std::exp(-frameSec / 0.015f);
        // 220 Hz 1-pole lowpass coefficient for near-field (< 1 m) bass proximity warmth
        nearBassCoeff_ = 1.0f - std::exp(-2.0f * 3.14159265358979323846f * 220.0f / static_cast<float>(sampleRate_));
        hasRenderedListener_ = false;

        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        ctxSettings.simdLevel = IPL_SIMDLEVEL_NEON;
        IPLerror err = iplContextCreate(&ctxSettings, &context_);
        if (err != IPL_STATUS_SUCCESS || !context_) {
            errorOut = "Không khởi tạo được Steam Audio IPLContext";
            return false;
        }

        audioSettings_.samplingRate = sampleRate_;
        audioSettings_.frameSize = frameSize_;

        if (!createHrtfLocked(sofaFilePath, errorOut)) {
            shutdown();
            return false;
        }

        IPLSimulationSettings simSettings{};
        simSettings.flags = static_cast<IPLSimulationFlags>(
            IPL_SIMULATIONFLAGS_DIRECT | IPL_SIMULATIONFLAGS_REFLECTIONS
        );
        simSettings.sceneType = IPL_SCENETYPE_DEFAULT;
        reflectionType_ = fullConvolution ? IPL_REFLECTIONEFFECTTYPE_CONVOLUTION : IPL_REFLECTIONEFFECTTYPE_HYBRID;
        simSettings.reflectionType = reflectionType_;
        simSettings.maxNumOcclusionSamples = 64;
        simSettings.maxNumRays = 4096;
        simSettings.numDiffuseSamples = 32;
        simSettings.maxDuration = maxDurationSec_;
        simSettings.maxOrder = allocatedOrder_;
        simSettings.maxNumSources = numSources_;
        if (simulationThreads < 2 || simulationThreads > 4) {
            errorOut = "Unsupported simulation worker count";
            shutdown();
            return false;
        }
        simSettings.numThreads = simulationThreads;
        simSettings.samplingRate = sampleRate_;
        simSettings.frameSize = frameSize_;

        simulationSettings_ = simSettings;
        err = iplSimulatorCreate(context_, &simSettings, &simulator_);
        if (err != IPL_STATUS_SUCCESS || !simulator_) {
            errorOut = "Không khởi tạo được Steam Audio IPLSimulator";
            shutdown();
            return false;
        }

        // Default calibrated materials: wood floor, plaster walls/ceiling.
        const IPLMaterial woodMat{{0.11f, 0.07f, 0.06f}, 0.15f, {0.070f, 0.014f, 0.005f}};
        const IPLMaterial plasterMat{{0.12f, 0.06f, 0.04f}, 0.10f, {0.056f, 0.056f, 0.004f}};
        roomMaterials_[0] = woodMat;    // Floor
        roomMaterials_[1] = plasterMat; // Ceiling
        roomMaterials_[2] = plasterMat; // Front (+Y)
        roomMaterials_[3] = plasterMat; // Back (-Y)
        roomMaterials_[4] = plasterMat; // Left (-X)
        roomMaterials_[5] = plasterMat; // Right (+X)

        if (iplAudioBufferAllocate(context_, 1, frameSize_, &directOutBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &binauralTempBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &directMixBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxAmbisonicChannels_, frameSize_, &ambiTempBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxAmbisonicChannels_, frameSize_, &ambiMixBuf_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &reflStereoBuf_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không cấp phát được bộ đệm âm thanh Steam Audio";
            shutdown();
            return false;
        }
        buffersAllocated_ = true;

        IPLAmbisonicsDecodeEffectSettings ambiDecSettings{};
        ambiDecSettings.speakerLayout.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
        ambiDecSettings.hrtf = hrtf_;
        ambiDecSettings.maxOrder = allocatedOrder_;
        err = iplAmbisonicsDecodeEffectCreate(context_, &audioSettings_, &ambiDecSettings, &ambiDecodeEffect_);
        if (err != IPL_STATUS_SUCCESS || !ambiDecodeEffect_) {
            errorOut = "Không khởi tạo được IPLAmbisonicsDecodeEffect";
            shutdown();
            return false;
        }

        // Convolution may share the inverse FFT across all reflected sources.
        // HYBRID must retain per-source PCM summation (SDK restriction).
        if (isFullConvolution() && (!createReflectionMixer(reflectionMixer_, maxAmbisonicChannels_, maxIrSamples_) ||
            !createExtraReflectionLanes(extraLanes_, maxAmbisonicChannels_, maxIrSamples_))) {
            errorOut = "Không tạo được IPLReflectionMixer cho Ultra";
            shutdown();
            return false;
        }

        sources_.resize(static_cast<size_t>(numSources_));
        sourceSpecs_.resize(static_cast<size_t>(numSources_));
        renderSpecs_.resize(static_cast<size_t>(numSources_));
        renderOutputs_.resize(static_cast<size_t>(numSources_));
        telemetry_.resize(static_cast<size_t>(numSources_));
        inputFifo_.resize(static_cast<size_t>(numSources_));
        for (int i = 0; i < numSources_; ++i) {
            inputFifo_[static_cast<size_t>(i)].assign(static_cast<size_t>(frameSize_), 0.0f);

            SourceSpec spec{};
            if (lazyMusicSlots > 0) {
                spec.active = false;
                spec.gain = 0.0f;
            }
            if (numSources_ == 2) {
                spec.x = (i == 0) ? -1.25f : 1.25f;
                spec.y = 2.0f;
                spec.z = 1.4f;
            } else {
                const float angle = 2.0f * 3.14159265f * static_cast<float>(i) / static_cast<float>(numSources_);
                spec.x = 1.8f * std::sin(angle);
                spec.y = 1.8f * std::cos(angle);
                spec.z = 1.4f;
            }
            sourceSpecs_[static_cast<size_t>(i)] = spec;

            SourceSlot& slot = sources_[static_cast<size_t>(i)];
            if (iplAudioBufferAllocate(context_, 1, frameSize_, &slot.mono) != IPL_STATUS_SUCCESS) {
                errorOut = "Không cấp phát được PCM riêng cho nguồn";
                shutdown();
                return false;
            }
            slot.propagation.configure(sampleRate_);
            slot.smoothedGain = spec.active ? spec.gain : 0.0f;

            IPLSourceSettings srcSettings{};
            srcSettings.flags = static_cast<IPLSimulationFlags>(
                IPL_SIMULATIONFLAGS_DIRECT | IPL_SIMULATIONFLAGS_REFLECTIONS
            );
            if (iplSourceCreate(simulator_, &srcSettings, &slot.simSource) != IPL_STATUS_SUCCESS) {
                errorOut = "Không tạo được IPLSource";
                shutdown();
                return false;
            }
            if (spec.active) {
                iplSourceAdd(slot.simSource, simulator_);
                slot.simRegistered = true;
            }

            IPLDirectEffectSettings directSettings{};
            directSettings.numChannels = 1;
            if (iplDirectEffectCreate(context_, &audioSettings_, &directSettings, &slot.directEffect) != IPL_STATUS_SUCCESS) {
                errorOut = "Không tạo được IPLDirectEffect";
                shutdown();
                return false;
            }

            IPLBinauralEffectSettings binSettings{};
            binSettings.hrtf = hrtf_;
            if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &slot.binauralEffect) != IPL_STATUS_SUCCESS) {
                errorOut = "Không tạo được IPLBinauralEffect";
                shutdown();
                return false;
            }

            // Reserve SFX effects immediately; music slots are prepared on an import worker
            // before publication. The exact same full-size effect is used in either case.
            if (i >= lazyMusicSlots && !createReflectionEffect(slot.reflectionEffect)) {
                errorOut = "Không tạo được IPLReflectionEffect";
                shutdown();
                return false;
            }
        }

        // Pre-allocate stereo output FIFO for arbitrary caller block sizes (click-free framing).
        inputFifoFill_ = 0;
        outputFifo_.clear();
        outputFifo_.reserve(static_cast<size_t>(frameSize_ * 8));
        outputFifoReadPos_ = 0;
        blockStereoScratch_.assign(static_cast<size_t>(frameSize_ * 2), 0.0f);
        smoothedDirectMix_ = quality_.directMix;
        smoothedReflMix_ = quality_.enableReflections ? quality_.reflectionsMix : 0.0f;

        limiter_.configure(sampleRate_, false);
        headphoneEq_.reset();

        rebuildSceneAndSimulateLocked(true, true);
        lastReflRunTime_ = std::chrono::steady_clock::now();

        if (!dspPool_.start(dspThreads_)) {
            errorOut = "Không khởi tạo được luồng DSP";
            shutdown();
            return false;
        }
        stopWorker_.store(false, std::memory_order_release);
        workerThread_ = std::thread(&SteamAudioEnvironmentEngine::simulationWorkerLoop, this);

        initialized_ = true;
        return true;
    }

    void shutdown() {
        // Publish the stop predicate under the condition-variable mutex to prevent
        // a lost wakeup while the simulation worker enters its indefinite wait.
        {
            std::lock_guard<std::mutex> stateLock(stateMutex_);
            stopWorker_.store(true, std::memory_order_release);
        }
        workerCv_.notify_all();
        if (workerThread_.joinable()) {
            workerThread_.join();
        }

        std::lock_guard<std::mutex> audioLock(audioMutex_);
        dspPool_.stop();
        std::lock_guard<std::mutex> stateLock(stateMutex_);

        for (auto& slot : sources_) {
            if (slot.simSource && simulator_ && slot.simRegistered) {
                iplSourceRemove(slot.simSource, simulator_);
                slot.simRegistered = false;
            }
            if (slot.reflectionEffect) iplReflectionEffectRelease(&slot.reflectionEffect);
            if (slot.binauralEffect) iplBinauralEffectRelease(&slot.binauralEffect);
            if (slot.directEffect) iplDirectEffectRelease(&slot.directEffect);
            if (slot.simSource) iplSourceRelease(&slot.simSource);
            if (slot.mono.data) iplAudioBufferFree(context_, &slot.mono);
        }
        if (reflectionMixer_) iplReflectionMixerRelease(&reflectionMixer_);
        releaseExtraReflectionLanes(extraLanes_);
        reflectionMixerTail_ = false;
        sources_.clear();
        sourceSpecs_.clear();
        renderSpecs_.clear();
        renderOutputs_.clear();
        geometryConfigured_ = false;
        telemetry_.clear();
        inputFifo_.clear();
        outputFifo_.clear();
        blockStereoScratch_.clear();

        if (ambiDecodeEffect_) iplAmbisonicsDecodeEffectRelease(&ambiDecodeEffect_);
        if (context_) {
            // Some earlier allocations may have succeeded even if a later one failed.
            auto freeBuffer = [this](IPLAudioBuffer& buffer) {
                if (buffer.data) iplAudioBufferFree(context_, &buffer);
                buffer = IPLAudioBuffer{};
            };
            freeBuffer(directOutBuf_);
            freeBuffer(binauralTempBuf_);
            freeBuffer(directMixBuf_);
            freeBuffer(ambiTempBuf_);
            freeBuffer(ambiMixBuf_);
            freeBuffer(reflStereoBuf_);
            buffersAllocated_ = false;
        }

        if (simulator_) iplSimulatorRelease(&simulator_);
        if (staticMesh_) iplStaticMeshRelease(&staticMesh_);
        if (scene_) iplSceneRelease(&scene_);
        if (hrtf_) iplHRTFRelease(&hrtf_);
        if (context_) iplContextRelease(&context_);

        initialized_ = false;
    }

    bool setRoomGeometry(
        const RoomDimensions& dims,
        const IPLMaterial surfaces[6],
        const std::vector<WallObstacle>& walls
    ) {
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            const RoomDimensions nextRoom{clampF(dims.widthX, 1.5f, 80.0f, 6.0f),
                clampF(dims.lengthY, 1.5f, 80.0f, 8.0f), clampF(dims.heightZ, 2.0f, 30.0f, 3.2f)};
            IPLMaterial nextMaterials[6]{};
            const size_t count = std::min(walls.size(), static_cast<size_t>(kMaxWallObstacles));
            std::vector<WallObstacle> nextWalls;
            nextWalls.reserve(count);
            for (int i = 0; i < 6; ++i) nextMaterials[i] = sanitizeMaterial(surfaces[i]);
            for (size_t i = 0; i < count; ++i) {
                WallObstacle w = walls[i];
                w.width = clampF(w.width, 0.2f, std::max(nextRoom.widthX, nextRoom.lengthY), 2.0f);
                w.height = clampF(w.height, 0.2f, nextRoom.heightZ, 2.5f);
                w.thickness = clampF(w.thickness, 0.05f, 2.0f, 0.2f);
                w.material = sanitizeMaterial(w.material);
                nextWalls.push_back(w);
            }
            auto sameMaterial = [](const IPLMaterial& a, const IPLMaterial& b) {
                if (a.scattering != b.scattering) return false;
                for (int band = 0; band < 3; ++band)
                    if (a.absorption[band] != b.absorption[band] || a.transmission[band] != b.transmission[band]) return false;
                return true;
            };
            bool identical = geometryConfigured_ && room_.widthX == nextRoom.widthX &&
                room_.lengthY == nextRoom.lengthY && room_.heightZ == nextRoom.heightZ &&
                walls_.size() == nextWalls.size();
            for (int i = 0; identical && i < 6; ++i)
                identical = sameMaterial(roomMaterials_[i], nextMaterials[i]);
            for (size_t i = 0; identical && i < nextWalls.size(); ++i) {
                const auto& a = walls_[i]; const auto& b = nextWalls[i];
                identical = a.centerX == b.centerX && a.centerY == b.centerY && a.centerZ == b.centerZ &&
                    a.width == b.width && a.height == b.height && a.thickness == b.thickness &&
                    a.yawDeg == b.yawDeg && sameMaterial(a.material, b.material);
            }
            // Preserve dirty work; only exact normalized duplicates are skipped.
            if (identical) return true;
            geometryConfigured_ = true;
            room_ = nextRoom;
            std::copy_n(nextMaterials, 6, roomMaterials_);
            walls_ = std::move(nextWalls);
            listener_.x = clampF(listener_.x, -room_.widthX * 0.49f, room_.widthX * 0.49f, 0.0f);
            listener_.y = clampF(listener_.y, -room_.lengthY * 0.49f, room_.lengthY * 0.49f, 0.0f);
            listener_.z = clampF(listener_.z, 0.2f, room_.heightZ - 0.15f, 1.65f);
            for (auto& spec : sourceSpecs_) {
                spec.x = clampF(spec.x, -room_.widthX * 0.49f, room_.widthX * 0.49f, 0.0f);
                spec.y = clampF(spec.y, -room_.lengthY * 0.49f, room_.lengthY * 0.49f, 1.5f);
                spec.z = clampF(spec.z, 0.15f, room_.heightZ - 0.15f, 1.4f);
            }
            sceneDirty_ = true;
            directDirty_ = true;
            reflectionsDirty_ = true;
        }
        workerCv_.notify_one();
        return true;
    }

    void setListenerPose(const ListenerPose& pose) {
        bool shouldNotify = false;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            const float nx = clampF(pose.x, -room_.widthX * 0.49f, room_.widthX * 0.49f, 0.0f);
            const float ny = clampF(pose.y, -room_.lengthY * 0.49f, room_.lengthY * 0.49f, 0.0f);
            const float nz = clampF(pose.z, 0.2f, room_.heightZ - 0.15f, 1.65f);
            const float pdx = nx - listener_.x;
            const float pdy = ny - listener_.y;
            const float pdz = nz - listener_.z;
            const float posDeltaSq = pdx * pdx + pdy * pdy + pdz * pdz;

            const float dx = nx - lastReflListener_.x;
            const float dy = ny - lastReflListener_.y;
            const float dz = nz - lastReflListener_.z;
            const float movedSq = dx * dx + dy * dy + dz * dz;

            listener_.x = nx;
            listener_.y = ny;
            listener_.z = nz;
            listener_.yawDeg = clampF(pose.yawDeg, -180.0f, 180.0f, 0.0f);
            listener_.pitchDeg = clampF(pose.pitchDeg, -85.0f, 85.0f, 0.0f);
            listener_.rollDeg = clampF(pose.rollDeg, -60.0f, 60.0f, 0.0f);

            // Both direct simulation (distance, occlusion, air absorption, source directivity)
            // and ray-traced reflections depend only on listener position (x, y, z).
            // Live head rotation (yaw/pitch/roll) is applied per-frame in binaural & Ambisonics decode.
            if (posDeltaSq >= 1e-6f) { // >= 1 mm position change
                directDirty_ = true;
                shouldNotify = true;
            }
            if (posDeltaSq > 0.0f && movedSq >= 0.0025f) { // >= 5 cm movement
                reflectionsDirty_ = true;
                shouldNotify = true;
            }
        }
        if (shouldNotify) {
            workerCv_.notify_one();
        }
    }

    void setSourceSpec(int index, const SourceSpec& spec) {
        if (index < 0 || index >= numSources_) return;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            SourceSpec clamped = spec;
            clamped.x = clampF(spec.x, -room_.widthX * 0.49f, room_.widthX * 0.49f, 0.0f);
            clamped.y = clampF(spec.y, -room_.lengthY * 0.49f, room_.lengthY * 0.49f, 1.5f);
            clamped.z = clampF(spec.z, 0.15f, room_.heightZ - 0.15f, 1.4f);
            clamped.radiusM = clampF(spec.radiusM, 0.05f, 2.0f, 0.25f);
            clamped.gain = clampF(spec.gain, 0.0f, 2.0f, 1.0f);
            clamped.directivityWeight = clampF(spec.directivityWeight, 0.0f, 1.0f, 0.0f);
            clamped.directivityPower = clampF(spec.directivityPower, 0.5f, 8.0f, 1.0f);

            const SourceSpec& prev = sourceSpecs_[static_cast<size_t>(index)];
            if (clamped.x == prev.x && clamped.y == prev.y && clamped.z == prev.z &&
                clamped.radiusM == prev.radiusM && clamped.gain == prev.gain &&
                clamped.directivityWeight == prev.directivityWeight &&
                clamped.directivityPower == prev.directivityPower &&
                clamped.yawDeg == prev.yawDeg && clamped.pitchDeg == prev.pitchDeg &&
                clamped.active == prev.active) return;
            const bool acousticChanged = clamped.x != prev.x || clamped.y != prev.y || clamped.z != prev.z ||
                clamped.radiusM != prev.radiusM || clamped.directivityWeight != prev.directivityWeight ||
                clamped.directivityPower != prev.directivityPower || clamped.yawDeg != prev.yawDeg ||
                clamped.pitchDeg != prev.pitchDeg || clamped.active != prev.active;
            const bool needsSimulation = acousticChanged && (clamped.active || prev.active);
            sourceSpecs_[static_cast<size_t>(index)] = clamped;
            // Gain is applied by the audio mixer, not the propagation simulator.
            // Accumulate even small source motion/orientation edits until the next existing
            // 50 ms reflection deadline rather than silently ignoring incremental movement.
            if (!needsSimulation) return;
            directDirty_ = true;
            reflectionsDirty_ = true;
        }
        workerCv_.notify_one();
    }

    bool setQualitySettings(const QualitySettings& q, bool fullConvolution, bool allowIrResize = false) {
        const auto requested = fullConvolution ? IPL_REFLECTIONEFFECTTYPE_CONVOLUTION : IPL_REFLECTIONEFFECTTYPE_HYBRID;
        // Capacity checks are explicit: do not label a clamped configuration Ultra.
        if (!initialized_ || !supportsAmbisonics(q.ambisonicsOrder) ||
            q.ambisonicsOrder > maxOrder_ || !validIrDuration(q.durationSec) || q.numBounces < 1 ||
            (!allowIrResize && q.durationSec > maxDurationSec_)) return false;
        const int nextCapacity = reflectionCapacityOrder(maxOrder_, q.ambisonicsOrder);
        const float nextDuration = allowIrResize ? std::max(2.5f, q.durationSec) : maxDurationSec_;
        if (requested != reflectionType_ || nextCapacity != allocatedOrder_ || nextDuration != maxDurationSec_)
            return switchReflectionType(requested, q, nextCapacity, nextDuration);
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        {
            std::lock_guard<std::mutex> stateLock(stateMutex_);
            const bool tierChange = q.ambisonicsOrder != quality_.ambisonicsOrder ||
                q.numRays != quality_.numRays || q.numBounces != quality_.numBounces ||
                q.durationSec != quality_.durationSec || q.occlusionSamples != quality_.occlusionSamples ||
                q.numTransmissionRays != quality_.numTransmissionRays;
            if (tierChange && (tailPending_ || inputFifoFill_ > 0 || outputFifoReadPos_ < outputFifo_.size())) return false;
        }
        updateQualitySettings(q);
        return true;
    }

    bool isFullConvolution() const { return reflectionType_ == IPL_REFLECTIONEFFECTTYPE_CONVOLUTION; }

    void updateQualitySettings(const QualitySettings& q) {
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            const QualitySettings previous = quality_;
            // All callers validated capacity before changing any resources.
            const int nextOrder = q.ambisonicsOrder;
            if (nextOrder != quality_.ambisonicsOrder) {
                reflectionResetPending_.store(true, std::memory_order_release);
            }
            quality_.numRays = std::max(256, std::min(4096, q.numRays));
            quality_.numBounces = q.numBounces; // requested ray depth, no legacy 16-bounce clamp
            quality_.durationSec = q.durationSec; // validated before publication
            quality_.ambisonicsOrder = nextOrder;
            quality_.occlusionSamples = std::max(4, std::min(64, q.occlusionSamples));
            quality_.numTransmissionRays = std::max(1, std::min(8, q.numTransmissionRays));
            quality_.hybridTransitionSec = clampF(q.hybridTransitionSec, 0.1f, quality_.durationSec, 0.6f);
            quality_.hybridOverlap = clampF(q.hybridOverlap, 0.05f, 0.5f, 0.25f);
            quality_.directMix = clampF(q.directMix, 0.0f, 2.0f, 1.0f);
            quality_.reflectionsMix = clampF(q.reflectionsMix, 0.0f, 2.0f, 1.0f);
            quality_.enableOcclusion = q.enableOcclusion;
            quality_.enableTransmission = q.enableTransmission;
            quality_.enableAirAbsorption = q.enableAirAbsorption;
            quality_.enableReflections = q.enableReflections;
            quality_.enableDoppler = q.enableDoppler;
            const bool directChanged = quality_.occlusionSamples != previous.occlusionSamples ||
                quality_.numTransmissionRays != previous.numTransmissionRays ||
                quality_.enableOcclusion != previous.enableOcclusion ||
                quality_.enableTransmission != previous.enableTransmission ||
                quality_.enableAirAbsorption != previous.enableAirAbsorption;
            const bool reflectionChanged = quality_.numRays != previous.numRays ||
                quality_.numBounces != previous.numBounces || quality_.durationSec != previous.durationSec ||
                quality_.ambisonicsOrder != previous.ambisonicsOrder ||
                quality_.hybridTransitionSec != previous.hybridTransitionSec ||
                quality_.hybridOverlap != previous.hybridOverlap ||
                quality_.enableReflections != previous.enableReflections;
            // Changing wet/dry mix alone leaves the same complete acoustic response.
            if (!directChanged && !reflectionChanged) return;
            directDirty_ = directDirty_ || directChanged;
            reflectionsDirty_ = reflectionsDirty_ || reflectionChanged;
        }
        workerCv_.notify_one();
    }

    bool setSofaHrtf(const char* sofaFilePath, std::string& errorOut) {
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        // This is an idle-only operation. Never cut a pending DSP/FIFO tail.
        if (!initialized_ || tailPending_ || inputFifoFill_ > 0 || outputFifoReadPos_ < outputFifo_.size()) {
            errorOut = "HRTF switch requires a drained idle room";
            return false;
        }
        IPLHRTF nextHrtf = nullptr;
        if (!buildHrtfLocked(sofaFilePath, nextHrtf, errorOut)) return false;
        std::vector<IPLBinauralEffect> nextEffects(sources_.size(), nullptr);
        IPLAmbisonicsDecodeEffect nextAmbi = nullptr;
        auto discard = [&]() {
            for (auto& effect : nextEffects) {
                if (effect) iplBinauralEffectRelease(&effect);
            }
            if (nextAmbi) iplAmbisonicsDecodeEffectRelease(&nextAmbi);
            if (nextHrtf) iplHRTFRelease(&nextHrtf);
        };
        IPLBinauralEffectSettings binSettings{};
        binSettings.hrtf = nextHrtf;
        for (auto& effect : nextEffects) {
            if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &effect) != IPL_STATUS_SUCCESS || !effect) {
                errorOut = "Cannot allocate requested binaural effects; existing HRTF retained";
                discard();
                return false;
            }
        }
        IPLAmbisonicsDecodeEffectSettings ambiDecSettings{};
        ambiDecSettings.speakerLayout.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
        ambiDecSettings.hrtf = nextHrtf;
        ambiDecSettings.maxOrder = allocatedOrder_;
        if (iplAmbisonicsDecodeEffectCreate(context_, &audioSettings_, &ambiDecSettings, &nextAmbi) != IPL_STATUS_SUCCESS || !nextAmbi) {
            errorOut = "Cannot allocate requested Ambisonics decoder; existing HRTF retained";
            discard();
            return false;
        }
        // Commit only after every candidate effect has been allocated.
        for (size_t i = 0; i < sources_.size(); ++i) {
            auto& slot = sources_[i];
            if (slot.binauralEffect) iplBinauralEffectRelease(&slot.binauralEffect);
            slot.binauralEffect = nextEffects[i];
            nextEffects[i] = nullptr;
            slot.binauralTail = false;
        }
        if (ambiDecodeEffect_) iplAmbisonicsDecodeEffectRelease(&ambiDecodeEffect_);
        ambiDecodeEffect_ = nextAmbi;
        decodeTail_ = false;
        if (hrtf_) iplHRTFRelease(&hrtf_);
        hrtf_ = nextHrtf;
        return true;
    }

    void setHeadphoneEq(float preampDb, const int* types, const float* freqs, const float* gains, const float* qs, int count) {
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        if (!types || !freqs || !gains || !qs || count <= 0) {
            headphoneEq_.configure(static_cast<float>(sampleRate_), 0.0f, nullptr, nullptr, nullptr, nullptr, 0);
        } else {
            headphoneEq_.configure(static_cast<float>(sampleRate_), preampDb, types, freqs, gains, qs, count);
        }
    }

    void runSimulationSync() {
        std::lock_guard<std::mutex> simLock(simRunMutex_);
        bool needScene = false;
        bool needDirect = false;
        bool needRefl = false;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            needScene = sceneDirty_;
            needDirect = directDirty_ || sceneDirty_;
            needRefl = reflectionsDirty_ || sceneDirty_;
            sceneDirty_ = false;
            directDirty_ = false;
            reflectionsDirty_ = false;
        }
        if (needScene || needDirect || needRefl) {
            rebuildSceneAndSimulateLocked(needScene, needRefl, needDirect);
        }
        // Snap rendered listener pose so offline export / sync startup has zero glide lag.
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        std::lock_guard<std::mutex> lock(stateMutex_);
        renderedListener_ = listener_;
        hasRenderedListener_ = true;
    }

    void runDirectSimulationSync() {
        if (!initialized_) return;
        std::lock_guard<std::mutex> simLock(simRunMutex_);
        ListenerPose listenerSnap{};
        QualitySettings qSnap{};
        std::vector<SourceSpec> specsSnap;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            // The worker may already have calculated these direct inputs.
            if (!directDirty_ && !sceneDirty_) return;
            listenerSnap = listener_;
            qSnap = quality_;
            specsSnap = sourceSpecs_;
            directDirty_ = false;
        }
        const IPLCoordinateSpace3 listenerSpace = poseToSteamSpace(
            listenerSnap.x, listenerSnap.y, listenerSnap.z,
            listenerSnap.yawDeg, listenerSnap.pitchDeg, listenerSnap.rollDeg
        );
        IPLSimulationSharedInputs shared{};
        shared.listener = listenerSpace;
        shared.numRays = qSnap.numRays;
        shared.numBounces = qSnap.numBounces;
        shared.duration = qSnap.durationSec;
        shared.order = qSnap.ambisonicsOrder;
        shared.irradianceMinDistance = 1.0f;
        iplSimulatorSetSharedInputs(simulator_, IPL_SIMULATIONFLAGS_DIRECT, &shared);

        bool anyRegistered = false;
        for (int s = 0; s < numSources_; ++s) {
            const SourceSpec& spec = specsSnap[static_cast<size_t>(s)];
            SourceSlot& slot = sources_[static_cast<size_t>(s)];
            if (spec.active && !slot.simRegistered) {
                iplSourceAdd(slot.simSource, simulator_);
                slot.simRegistered = true;
            } else if (!spec.active && slot.simRegistered) {
                iplSourceRemove(slot.simSource, simulator_);
                slot.simRegistered = false;
            }
            if (!slot.simRegistered) continue;
            anyRegistered = true;
            IPLSimulationInputs inputs{};
            inputs.flags = IPL_SIMULATIONFLAGS_DIRECT;
            int dFlags = IPL_DIRECTSIMULATIONFLAGS_DISTANCEATTENUATION;
            if (qSnap.enableAirAbsorption) dFlags |= IPL_DIRECTSIMULATIONFLAGS_AIRABSORPTION;
            if (spec.directivityWeight > 0.001f) dFlags |= IPL_DIRECTSIMULATIONFLAGS_DIRECTIVITY;
            if (qSnap.enableOcclusion) dFlags |= IPL_DIRECTSIMULATIONFLAGS_OCCLUSION;
            if (qSnap.enableOcclusion && qSnap.enableTransmission) {
                dFlags |= IPL_DIRECTSIMULATIONFLAGS_TRANSMISSION;
            }
            inputs.directFlags = static_cast<IPLDirectSimulationFlags>(dFlags);
            inputs.source = poseToSteamSpace(spec.x, spec.y, spec.z, spec.yawDeg, spec.pitchDeg, 0.0f);
            inputs.distanceAttenuationModel.type = IPL_DISTANCEATTENUATIONTYPE_DEFAULT;
            inputs.airAbsorptionModel.type = IPL_AIRABSORPTIONTYPE_DEFAULT;
            inputs.directivity.dipoleWeight = spec.directivityWeight;
            inputs.directivity.dipolePower = spec.directivityPower;
            inputs.occlusionType = IPL_OCCLUSIONTYPE_VOLUMETRIC;
            inputs.occlusionRadius = spec.radiusM;
            inputs.numOcclusionSamples = qSnap.occlusionSamples;
            inputs.numTransmissionRays = qSnap.numTransmissionRays;
            iplSourceSetInputs(slot.simSource, IPL_SIMULATIONFLAGS_DIRECT, &inputs);
        }

        iplSimulatorCommit(simulator_);
        if (!anyRegistered) return;
        runTimedDirectSimulation();

        std::lock_guard<std::mutex> outLock(outputsMutex_);
        for (int s = 0; s < numSources_; ++s) {
            if (!sources_[static_cast<size_t>(s)].simRegistered) continue;
            IPLSimulationOutputs out{};
            iplSourceGetOutputs(sources_[static_cast<size_t>(s)].simSource, IPL_SIMULATIONFLAGS_DIRECT, &out);
            sources_[static_cast<size_t>(s)].latestOutputs.direct = out.direct;
            const SourceSpec& spec = specsSnap[static_cast<size_t>(s)];
            const float dx = spec.x - listenerSnap.x;
            const float dy = spec.y - listenerSnap.y;
            const float dz = spec.z - listenerSnap.z;
            SourceTelemetry& t = telemetry_[static_cast<size_t>(s)];
            t.distanceM = std::sqrt(dx * dx + dy * dy + dz * dz);
            t.distanceAttenuation = out.direct.distanceAttenuation;
            t.occlusion = out.direct.occlusion;
            t.transmissionLow = out.direct.transmission[0];
            t.transmissionMid = out.direct.transmission[1];
            t.transmissionHigh = out.direct.transmission[2];
            t.airAbsorptionLow = out.direct.airAbsorption[0];
            t.airAbsorptionMid = out.direct.airAbsorption[1];
            t.airAbsorptionHigh = out.direct.airAbsorption[2];
        }
    }

    void resetAudioState() {
        bool refreshIr = false;
        {
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        for (auto& slot : sources_) {
            if (slot.directEffect) iplDirectEffectReset(slot.directEffect);
            if (slot.binauralEffect) iplBinauralEffectReset(slot.binauralEffect);
            if (slot.reflectionEffect) {
                // Steam Audio 4.8.1 Reset clears the effect-owned previous
                // FFT IR. Its simulator handoff is consumable, not a reusable
                // PCM pointer. Re-publish fresh IR before resuming after reset.
                refreshIr = refreshIr || slot.reflectionIrConsumed;
                iplReflectionEffectReset(slot.reflectionEffect);
                slot.reflectionIrConsumed = false;
            }
            slot.propagation.reset();
            slot.directTail = false;
            slot.binauralTail = false;
            slot.reflectionTail = false;
            slot.smoothedNearL = 1.0f;
            slot.smoothedNearR = 1.0f;
            slot.smoothedNearBass = 0.0f;
            slot.nearBassStateL = 0.0f;
            slot.nearBassStateR = 0.0f;
        }
        hasRenderedListener_ = false;
        resetReflectionMixers();
        if (ambiDecodeEffect_) iplAmbisonicsDecodeEffectReset(ambiDecodeEffect_);
        for (auto& buf : inputFifo_) {
            std::fill(buf.begin(), buf.end(), 0.0f);
        }
        inputFifoFill_ = 0;
        outputFifo_.clear();
        outputFifoReadPos_ = 0;
        headphoneEq_.reset();
        limiter_.reset();
        decodeTail_ = false;
        lastDecodedOrder_ = 0;
        lastThirdOrderPeak_ = 0.0f;
        postQuietBlocks_ = kPostQuietBlocks;
        tailPending_ = false;
        if (refreshIr) {
            std::lock_guard<std::mutex> stateLock(stateMutex_);
            reflectionsDirty_ = true;
        }
        } // Release audioMutex_ before the simulator lock (lock order).
        // A hard stop has closed the output. Re-simulate only if an IR was
        // consumed, and finish before the next PCM block can be submitted.
        if (refreshIr) runSimulationSync();
    }

    // Accepts ANY arbitrary `numFrames` (even non-multiples of `frameSize_`) via internal FIFO framing
    // so ExoPlayer / Media3 / offline renderers never experience zero-padding clicks or dropped samples.
    bool processBlock(
        const float* const* sourceInputs,
        int inputSourceCount,
        int numFrames,
        float* outStereoInterleaved
    ) {
        if (!initialized_ || !sourceInputs || !outStereoInterleaved || numFrames <= 0) return false;

        std::lock_guard<std::mutex> audioLock(audioMutex_);

        ListenerPose listenerSnap{};
        QualitySettings qSnap{};
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            listenerSnap = listener_;
            qSnap = quality_;
            std::copy(sourceSpecs_.begin(), sourceSpecs_.end(), renderSpecs_.begin());
        }
        const auto& specsSnap = renderSpecs_;
        for (int s = 0; s < numSources_; ++s) {
            const auto& spec = specsSnap[static_cast<size_t>(s)];
            if (spec.active && !sources_[static_cast<size_t>(s)].reflectionEffect) return false;
        }
        const int activeCount = std::min(numSources_, inputSourceCount);
        // Normal 512-frame calls do not need an intermediate output FIFO. Preserve the
        // generic framing path whenever there is pending partial input or queued output.
        if (numFrames == frameSize_ && inputFifoFill_ == 0 &&
            outputFifoReadPos_ == outputFifo_.size()) {
            for (int i = 0; i < numSources_; ++i) {
                float* dst = inputFifo_[static_cast<size_t>(i)].data();
                if (i < activeCount && sourceInputs[i]) {
                    std::memcpy(dst, sourceInputs[i], static_cast<size_t>(frameSize_) * sizeof(float));
                } else {
                    std::memset(dst, 0, static_cast<size_t>(frameSize_) * sizeof(float));
                }
            }
            processExactFrameLocked(listenerSnap, qSnap, specsSnap, outStereoInterleaved);
            outputFifo_.clear();
            outputFifoReadPos_ = 0;
            return true;
        }
        int inOffset = 0;
        while (inOffset < numFrames) {
            const int space = frameSize_ - inputFifoFill_;
            const int take = std::min(space, numFrames - inOffset);
            for (int s = 0; s < numSources_; ++s) {
                float* dst = inputFifo_[static_cast<size_t>(s)].data() + inputFifoFill_;
                if (s < activeCount && sourceInputs[s] != nullptr) {
                    std::memcpy(dst, sourceInputs[s] + inOffset, static_cast<size_t>(take) * sizeof(float));
                } else {
                    std::memset(dst, 0, static_cast<size_t>(take) * sizeof(float));
                }
            }
            inputFifoFill_ += take;
            inOffset += take;

            if (inputFifoFill_ == frameSize_) {
                processExactFrameLocked(listenerSnap, qSnap, specsSnap, blockStereoScratch_.data());
                outputFifo_.insert(outputFifo_.end(), blockStereoScratch_.begin(), blockStereoScratch_.end());
                inputFifoFill_ = 0;
            }
        }

        const size_t wantedSamples = static_cast<size_t>(numFrames) * 2u;
        const size_t availableSamples = outputFifo_.size() - outputFifoReadPos_;
        if (availableSamples >= wantedSamples) {
            std::memcpy(outStereoInterleaved, outputFifo_.data() + outputFifoReadPos_, wantedSamples * sizeof(float));
            outputFifoReadPos_ += wantedSamples;
        } else {
            // Initial framing latency (< 1 frameSize, ~10.6 ms at 48kHz/512): pad leading zeros once.
            const size_t pad = wantedSamples - availableSamples;
            std::memset(outStereoInterleaved, 0, pad * sizeof(float));
            if (availableSamples > 0) {
                std::memcpy(outStereoInterleaved + pad, outputFifo_.data() + outputFifoReadPos_, availableSamples * sizeof(float));
                outputFifoReadPos_ += availableSamples;
            }
        }

        // Compact outputFifo_ periodically without reallocating.
        if (outputFifoReadPos_ == outputFifo_.size()) {
            outputFifo_.clear();
            outputFifoReadPos_ = 0;
        } else if (outputFifoReadPos_ >= static_cast<size_t>(frameSize_ * 4)) {
            outputFifo_.erase(outputFifo_.begin(), outputFifo_.begin() + static_cast<ptrdiff_t>(outputFifoReadPos_));
            outputFifoReadPos_ = 0;
        }

        return true;
    }

    // Feeds silence through the engine to capture the natural room reverb tail (for offline export).
    bool processTail(int numFrames, float* outStereoInterleaved) {
        if (!initialized_ || !outStereoInterleaved || numFrames <= 0) return false;
        // processBlock already treats a missing source pointer as silence.
        const float* ptrs[kMaxEnvironmentSources]{};
        return processBlock(ptrs, numSources_, numFrames, outStereoInterleaved);
    }

    bool hasPendingTail() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        return tailPending_ || inputFifoFill_ > 0 || outputFifoReadPos_ < outputFifo_.size();
    }

    bool hasSourceTail(int index) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (index < 0 || index >= numSources_) return false;
        const auto& slot = sources_[static_cast<size_t>(index)];
        return slot.propagation.pending() || slot.directTail || slot.binauralTail || slot.reflectionTail ||
            std::fabs(slot.nearBassStateL) > kTailSilence || std::fabs(slot.nearBassStateR) > kTailSilence;
    }

    bool resetSourcePropagation(int index) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || index < 0 || index >= numSources_) return false;
        sources_[static_cast<size_t>(index)].propagation.reset();
        return true;
    }

    // Regression-only switch: compare the same simulator-owned IR and the same
    // DSP state on the legacy and shared-IFFT paths. Never switch mid-tail.
    bool setReflectionMixerForTest(bool enabled) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || !reflectionMixer_ || tailPending_ || inputFifoFill_ > 0 ||
            outputFifoReadPos_ < outputFifo_.size()) return false;
        resetReflectionMixers();
        useReflectionMixer_ = enabled;
        return true;
    }

    // Test-only idle A/B: reuse the exact same source IRs and effects.
    bool setParallelDspForTest(bool enabled) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || !isFullConvolution() || tailPending_ || inputFifoFill_ > 0 ||
            outputFifoReadPos_ < outputFifo_.size() || (enabled && dspThreads_ < 2)) return false;
        resetReflectionMixers();
        parallelDspEnabled_ = enabled;
        return true;
    }

    int readDspWorkerIds(int* out) const {
        return dspPool_.readWorkerIds(out);
    }

    // Cumulative, lock-free telemetry; no audio lock needed by diagnostics.
    // Values: blocks, parallel blocks, preparation, direct/HRTF, reflection
    // stage wall time, largest lane work, join wait, HOA decode, EQ/limiter,
    // sum of lane work, total lanes used, rendered source reflection jobs.
    void readDspStats(int64_t* out) const {
        for (size_t i = 0; i < dspStats_.size(); ++i)
            out[i] = dspStats_[i].load(std::memory_order_relaxed);
    }

    // Expose actual capacity and simulator output, not just a Kotlin preset.
    // Only when explicitly enabled by the test harness scan degree-3 PCM.
    void setAmbisonicsDiagnosticCapture(bool enabled) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        captureAmbisonicsDiagnostics_ = enabled;
        lastThirdOrderPeak_ = 0.0f;
    }

    bool readAmbisonicsDiagnostics(int sourceIndex, float* out) {
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        if (!initialized_ || sourceIndex < 0 || sourceIndex >= numSources_) return false;
        {
            std::lock_guard<std::mutex> stateLock(stateMutex_);
            out[0] = static_cast<float>(quality_.ambisonicsOrder);
        }
        out[1] = static_cast<float>(allocatedOrder_);
        out[2] = static_cast<float>(maxAmbisonicChannels_);
        {
            std::lock_guard<std::mutex> outLock(outputsMutex_);
            const auto& r = sources_[static_cast<size_t>(sourceIndex)].latestOutputs.reflections;
            out[3] = r.ir ? static_cast<float>(r.numChannels) : 0.0f;
            out[4] = r.ir ? static_cast<float>(r.irSize) : 0.0f;
        }
        out[5] = static_cast<float>(lastDecodedOrder_);
        out[6] = lastThirdOrderPeak_;
        return true;
    }

    int limiterLatencyFrames() const { return limiter_.latencySamples(); }
    int processingLatencyFrames() const { return limiter_.latencySamples() + kPropagationKernelLatency; }

    // Called only from a preparation/import worker. Keep prepared effects for the
    // lifetime of the room: never free or truncate an in-flight convolution tail.
    bool prepareSourceReflection(int index) {
        if (!initialized_ || index < 0 || index >= numSources_) return false;
        std::lock_guard<std::mutex> preparationLock(reflectionPreparationMutex_);
        {
            std::lock_guard<std::mutex> audioLock(audioMutex_);
            if (sources_[static_cast<size_t>(index)].reflectionEffect) return true;
        }
        IPLReflectionEffect next = nullptr;
        if (!createReflectionEffect(next)) return false;
        {
            std::lock_guard<std::mutex> audioLock(audioMutex_);
            sources_[static_cast<size_t>(index)].reflectionEffect = next;
        }
        return true;
    }

    bool getSourceTelemetry(int index, SourceTelemetry& out) const {
        if (index < 0 || index >= numSources_) return false;
        std::lock_guard<std::mutex> lock(outputsMutex_);
        out = telemetry_[static_cast<size_t>(index)];
        return true;
    }

    // Read-only cumulative worker telemetry; no simulator lock on the audio path.
    void readSimulationStats(int64_t* out) const {
        out[0] = directRuns_.load(std::memory_order_relaxed);
        out[1] = directNanos_.load(std::memory_order_relaxed);
        out[2] = reflectionRuns_.load(std::memory_order_relaxed);
        out[3] = reflectionNanos_.load(std::memory_order_relaxed);
    }

    int sampleRate() const { return sampleRate_; }
    int frameSize() const { return frameSize_; }
    int numSources() const { return numSources_; }

private:
    // Switch only after the old engine's DSP and PCM FIFOs have drained.
    // Keep the old simulator and effects until all candidate allocations AND
    // the first reflection simulation succeed. Existing source slots, direct
    // effects, HRTF, EQ and room geometry are retained.
    bool validIrDuration(float duration) const {
        // SDK sample counts are signed ints; reserve room for multi-channel FFT
        // indexing, not an acoustic/user-facing duration ceiling.
        return std::isfinite(duration) && duration >= 0.3f &&
            std::ceil(static_cast<double>(duration) * sampleRate_) <= std::numeric_limits<int>::max() / 32.0;
    }
    int irSamples(float duration) const {
        return static_cast<int>(std::ceil(static_cast<double>(duration) * sampleRate_));
    }

    bool switchReflectionType(IPLReflectionEffectType requested, const QualitySettings& q, int nextOrder, float nextDuration) {
        std::lock_guard<std::mutex> preparationLock(reflectionPreparationMutex_);
        std::lock_guard<std::mutex> simLock(simRunMutex_);
        std::lock_guard<std::mutex> audioLock(audioMutex_);
        if (!initialized_ || !scene_ || tailPending_ || inputFifoFill_ > 0 ||
            outputFifoReadPos_ < outputFifo_.size()) return false;

        auto settings = simulationSettings_;
        settings.reflectionType = requested;
        settings.maxOrder = nextOrder;
        settings.maxDuration = nextDuration;
        const int nextIrSamples = irSamples(nextDuration);
        const int nextChannels = ambisonicChannels(nextOrder);
        IPLSimulator next = nullptr;
        if (iplSimulatorCreate(context_, &settings, &next) != IPL_STATUS_SUCCESS || !next) {
            if (next) iplSimulatorRelease(&next);
            return false;
        }
        std::vector<IPLSource> stagedSources(sources_.size(), nullptr);
        std::vector<IPLReflectionEffect> stagedEffects(sources_.size(), nullptr);
        std::vector<bool> stagedRegistered(sources_.size(), false);
        IPLAudioBuffer stagedTemp{}, stagedMix{};
        IPLAmbisonicsDecodeEffect stagedDecode = nullptr;
        IPLReflectionMixer stagedMixer = nullptr;
        std::array<ReflectionLane, DspLanePool::kMaxLanes - 1> stagedLanes{};
        const bool capacityChanges = nextOrder != allocatedOrder_;
        auto dispose = [this, &stagedTemp, &stagedMix, &stagedDecode, &stagedMixer, &stagedLanes](
                          IPLSimulator& sim, std::vector<IPLSource>& src,
                          std::vector<IPLReflectionEffect>& effects, const std::vector<bool>& registered) {
            if (stagedMixer) iplReflectionMixerRelease(&stagedMixer);
            releaseExtraReflectionLanes(stagedLanes);
            if (stagedDecode) iplAmbisonicsDecodeEffectRelease(&stagedDecode);
            if (stagedTemp.data) iplAudioBufferFree(context_, &stagedTemp);
            if (stagedMix.data) iplAudioBufferFree(context_, &stagedMix);
            for (size_t i = 0; i < src.size(); ++i) {
                if (src[i] && registered[i]) iplSourceRemove(src[i], sim);
                if (src[i]) iplSourceRelease(&src[i]);
                if (effects[i]) iplReflectionEffectRelease(&effects[i]);
            }
            if (sim) iplSimulatorRelease(&sim);
        };
        if (requested == IPL_REFLECTIONEFFECTTYPE_CONVOLUTION &&
            (!createReflectionMixer(stagedMixer, nextChannels, nextIrSamples) ||
             !createExtraReflectionLanes(stagedLanes, nextChannels, nextIrSamples))) {
            dispose(next, stagedSources, stagedEffects, stagedRegistered);
            return false;
        }
        if (capacityChanges) {
            IPLAmbisonicsDecodeEffectSettings decoderSettings{};
            decoderSettings.speakerLayout.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
            decoderSettings.hrtf = hrtf_;
            decoderSettings.maxOrder = nextOrder;
            if (iplAudioBufferAllocate(context_, nextChannels, frameSize_, &stagedTemp) != IPL_STATUS_SUCCESS ||
                iplAudioBufferAllocate(context_, nextChannels, frameSize_, &stagedMix) != IPL_STATUS_SUCCESS ||
                iplAmbisonicsDecodeEffectCreate(context_, &audioSettings_, &decoderSettings, &stagedDecode) != IPL_STATUS_SUCCESS ||
                !stagedDecode) {
                dispose(next, stagedSources, stagedEffects, stagedRegistered);
                return false;
            }
        }
        IPLSourceSettings sourceSettings{};
        sourceSettings.flags = static_cast<IPLSimulationFlags>(
            IPL_SIMULATIONFLAGS_DIRECT | IPL_SIMULATIONFLAGS_REFLECTIONS);
        for (size_t i = 0; i < sources_.size(); ++i) {
            if (iplSourceCreate(next, &sourceSettings, &stagedSources[i]) != IPL_STATUS_SUCCESS ||
                !stagedSources[i] || (sources_[i].reflectionEffect &&
                    !createReflectionEffect(stagedEffects[i], requested, nextChannels, nextIrSamples))) {
                dispose(next, stagedSources, stagedEffects, stagedRegistered);
                return false;
            }
        }
        iplSimulatorSetScene(next, scene_);
        iplSimulatorCommit(next);

        QualitySettings previous{};
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            previous = quality_;
        }
        const auto previousType = reflectionType_;
        const float previousDuration = maxDurationSec_;
        const int previousIrSamples = maxIrSamples_;
        const bool previousReset = reflectionResetPending_.load(std::memory_order_acquire);
        std::vector<IPLSimulationOutputs> oldOutputs(sources_.size());
        std::vector<SourceTelemetry> oldTelemetry;
        {
            std::lock_guard<std::mutex> outLock(outputsMutex_);
            oldTelemetry = telemetry_;
            for (size_t i = 0; i < sources_.size(); ++i) {
                oldOutputs[i] = sources_[i].latestOutputs;
                sources_[i].latestOutputs = IPLSimulationOutputs{};
            }
        }
        // Swap handles; staged vectors now own the OLD resources.
        std::swap(simulator_, next);
        for (size_t i = 0; i < sources_.size(); ++i) {
            auto& slot = sources_[i];
            std::swap(slot.simSource, stagedSources[i]);
            std::swap(slot.reflectionEffect, stagedEffects[i]);
            stagedRegistered[i] = slot.simRegistered;
            slot.simRegistered = false;
        }
        reflectionType_ = requested;
        maxDurationSec_ = nextDuration;
        maxIrSamples_ = nextIrSamples;
        updateQualitySettings(q);
        rebuildSceneAndSimulateLocked(false, true);

        bool valid = true;
        if (q.enableReflections) {
            std::lock_guard<std::mutex> outLock(outputsMutex_);
            for (const auto& slot : sources_) {
                const auto& reflection = slot.latestOutputs.reflections;
                if (slot.simRegistered && (!slot.reflectionEffect || !reflection.ir ||
                    reflection.numChannels != ambisonicChannels(q.ambisonicsOrder) ||
                    reflection.irSize < static_cast<int>(std::ceil(q.durationSec * sampleRate_)))) {
                    valid = false;
                    break;
                }
            }
        }
        if (!valid) {
            // Restore all old handles and the old simulator-owned IR references.
            std::swap(simulator_, next);
            for (size_t i = 0; i < sources_.size(); ++i) {
                auto& slot = sources_[i];
                std::swap(slot.simSource, stagedSources[i]);
                std::swap(slot.reflectionEffect, stagedEffects[i]);
                const bool currentRegistered = slot.simRegistered;
                slot.simRegistered = stagedRegistered[i];
                stagedRegistered[i] = currentRegistered;
            }
            reflectionType_ = previousType;
            maxDurationSec_ = previousDuration;
            maxIrSamples_ = previousIrSamples;
            updateQualitySettings(previous);
            reflectionResetPending_.store(previousReset, std::memory_order_release);
            {
                std::lock_guard<std::mutex> outLock(outputsMutex_);
                telemetry_ = oldTelemetry;
                for (size_t i = 0; i < sources_.size(); ++i) sources_[i].latestOutputs = oldOutputs[i];
            }
            dispose(next, stagedSources, stagedEffects, stagedRegistered);
            return false;
        }
        simulationSettings_ = settings;
        // Old tail is already drained; commit only after matching SDK IRs were validated.
        std::swap(reflectionMixer_, stagedMixer);
        std::swap(extraLanes_, stagedLanes);
        for (auto& slot : sources_) slot.reflectionIrConsumed = false;
        reflectionMixerTail_ = false;
        useReflectionMixer_ = true;
        // Commit the matching buffers and decoder only after SDK IR validation.
        // Staged variables then own the old capacity and dispose() releases it.
        if (capacityChanges) {
            std::swap(ambiTempBuf_, stagedTemp);
            std::swap(ambiMixBuf_, stagedMix);
            std::swap(ambiDecodeEffect_, stagedDecode);
            allocatedOrder_ = nextOrder;
            maxAmbisonicChannels_ = nextChannels;
        }
        lastDecodedOrder_ = 0;
        lastThirdOrderPeak_ = 0.0f;
        // All old tails were drained. Reset only the shared reflection decoder.
        if (ambiDecodeEffect_) iplAmbisonicsDecodeEffectReset(ambiDecodeEffect_);
        decodeTail_ = false;
        reflectionResetPending_.store(false, std::memory_order_release);
        dispose(next, stagedSources, stagedEffects, stagedRegistered);
        return true;
    }

    void runTimedDirectSimulation() {
        const auto start = std::chrono::steady_clock::now();
        iplSimulatorRunDirect(simulator_);
        directNanos_.fetch_add(std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - start).count(), std::memory_order_relaxed);
        directRuns_.fetch_add(1, std::memory_order_relaxed);
    }

    void runTimedReflectionSimulation() {
        const auto start = std::chrono::steady_clock::now();
        iplSimulatorRunReflections(simulator_);
        reflectionNanos_.fetch_add(std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - start).count(), std::memory_order_relaxed);
        reflectionRuns_.fetch_add(1, std::memory_order_relaxed);
    }

    bool createReflectionMixer(IPLReflectionMixer& mixer, int channels, int irFrames) {
        IPLReflectionEffectSettings settings{};
        settings.type = IPL_REFLECTIONEFFECTTYPE_CONVOLUTION;
        settings.irSize = irFrames;
        settings.numChannels = channels;
        if (iplReflectionMixerCreate(context_, &audioSettings_, &settings, &mixer) != IPL_STATUS_SUCCESS || !mixer) {
            if (mixer) iplReflectionMixerRelease(&mixer);
            return false;
        }
        return true;
    }

    bool createReflectionEffect(IPLReflectionEffect& effect) {
        return createReflectionEffect(effect, reflectionType_, maxAmbisonicChannels_, maxIrSamples_);
    }

    bool createReflectionEffect(IPLReflectionEffect& effect, IPLReflectionEffectType type, int channels, int irFrames) {
        IPLReflectionEffectSettings settings{};
        settings.type = type;
        settings.irSize = irFrames;
        settings.numChannels = channels;
        const auto status = iplReflectionEffectCreate(context_, &audioSettings_, &settings, &effect);
        if (status != IPL_STATUS_SUCCESS || !effect) {
            if (effect) iplReflectionEffectRelease(&effect);
            return false;
        }
        return true;
    }

    struct ReflectionLane {
        IPLReflectionMixer mixer = nullptr;
        IPLAudioBuffer scratch{};
        IPLAudioBuffer output{};
        bool tail = false;
        bool produced = false;
        int64_t nanos = 0;
    };

    bool createExtraReflectionLanes(
        std::array<ReflectionLane, DspLanePool::kMaxLanes - 1>& lanes,
        int channels, int irFrames) {
        // One mixer and two buffers per worker, never a shared mutable mixer.
        // Every source retains its original full-sized reflection effect.
        for (int i = 0; i < dspThreads_ - 1; ++i) {
            auto& lane = lanes[static_cast<size_t>(i)];
            if (!createReflectionMixer(lane.mixer, channels, irFrames) ||
                iplAudioBufferAllocate(context_, channels, frameSize_, &lane.scratch) != IPL_STATUS_SUCCESS ||
                iplAudioBufferAllocate(context_, channels, frameSize_, &lane.output) != IPL_STATUS_SUCCESS)
                return false;
        }
        return true;
    }

    void releaseExtraReflectionLanes(std::array<ReflectionLane, DspLanePool::kMaxLanes - 1>& lanes) {
        for (auto& lane : lanes) {
            if (lane.mixer) iplReflectionMixerRelease(&lane.mixer);
            if (lane.scratch.data) iplAudioBufferFree(context_, &lane.scratch);
            if (lane.output.data) iplAudioBufferFree(context_, &lane.output);
            lane = ReflectionLane{};
        }
    }

    void resetReflectionMixers() {
        if (reflectionMixer_) iplReflectionMixerReset(reflectionMixer_);
        reflectionMixerTail_ = false;
        for (auto& lane : extraLanes_) {
            if (lane.mixer) iplReflectionMixerReset(lane.mixer);
            lane.tail = false;
            lane.produced = false;
            lane.nanos = 0;
        }
    }

    bool anyReflectionMixerTail() const {
        if (reflectionMixerTail_) return true;
        for (const auto& lane : extraLanes_) if (lane.tail) return true;
        return false;
    }

    struct SourceSlot {
        IPLSource simSource = nullptr;
        IPLDirectEffect directEffect = nullptr;
        IPLBinauralEffect binauralEffect = nullptr;
        IPLReflectionEffect reflectionEffect = nullptr;
        IPLSimulationOutputs latestOutputs{};
        IPLAudioBuffer mono{}; // SDK-aligned, dedicated post-gain/delay PCM
        PropagationDelay propagation;
        bool reflectionIrConsumed = false;
        float smoothedGain = 1.0f;
        float smoothedNearL = 1.0f;
        float smoothedNearR = 1.0f;
        float smoothedNearBass = 0.0f;
        float nearBassStateL = 0.0f;
        float nearBassStateR = 0.0f;
        bool directTail = false;
        bool binauralTail = false;
        bool reflectionTail = false;
        bool simRegistered = false;
    };

    using DspClock = std::chrono::steady_clock;
    static int64_t elapsedNanos(DspClock::time_point start) {
        return std::chrono::duration_cast<std::chrono::nanoseconds>(DspClock::now() - start).count();
    }

    struct SourceFrame {
        bool hasInput = false;
        bool nearPending = false;
        bool active = false;
        bool reflectInput = false;
        bool reflectionJob = false;
    };

    struct ReflectionFrame {
        SteamAudioEnvironmentEngine* engine;
        int lanes;
        int channels;
        int irFrames;
        bool useMixer;
        bool produced = false; // lane 0 only
        int64_t nanos = 0; // lane 0 only
    };

    void renderReflectionLane(ReflectionFrame& frame, int laneIndex) {
        const auto started = DspClock::now();
        auto* lane = laneIndex == 0 ? nullptr : &extraLanes_[static_cast<size_t>(laneIndex - 1)];
        IPLAudioBuffer& scratch = lane ? lane->scratch : ambiTempBuf_;
        IPLAudioBuffer& output = lane ? lane->output : ambiMixBuf_;
        IPLReflectionMixer mixer = frame.useMixer ? (lane ? lane->mixer : reflectionMixer_) : nullptr;
        bool& tail = lane ? lane->tail : reflectionMixerTail_;
        bool produced = false;
        for (int c = 0; c < maxAmbisonicChannels_; ++c)
            std::memset(output.data[c], 0, static_cast<size_t>(frameSize_) * sizeof(float));

        // Fixed lane assignment across blocks, including removal and EOF.
        // Distinct effect/IR handles and exclusive output/mixer scratch.
        for (int s = laneIndex; s < numSources_; s += frame.lanes) {
            const auto& job = sourceFrames_[static_cast<size_t>(s)];
            if (!job.reflectionJob) continue;
            auto& slot = sources_[static_cast<size_t>(s)];
            if (!mixer) for (int c = 0; c < maxAmbisonicChannels_; ++c)
                std::memset(scratch.data[c], 0, static_cast<size_t>(frameSize_) * sizeof(float));
            if (job.reflectInput) {
                // Both direct and reflected paths read the same post-propagation
                // PCM. Steam Audio effects are out-of-place; input is read-only.
                auto params = renderOutputs_[static_cast<size_t>(s)].reflections;
                params.type = reflectionType_;
                params.numChannels = frame.channels;
                params.irSize = frame.irFrames;
                slot.reflectionTail = iplReflectionEffectApply(slot.reflectionEffect, &params,
                    &slot.mono, &scratch, mixer) == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
                slot.reflectionIrConsumed = true;
            } else {
                slot.reflectionTail = iplReflectionEffectGetTail(slot.reflectionEffect, &scratch, mixer)
                    == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            }
            if (!mixer) for (int c = 0; c < frame.channels; ++c) {
                float* dst = output.data[c];
                const float* src = scratch.data[c];
                for (int i = 0; i < frameSize_; ++i) dst[i] += src[i];
            }
            produced = true; // include the final block returning TAILCOMPLETE
        }
        if (mixer && (produced || tail)) {
            IPLReflectionEffectParams params{};
            params.type = IPL_REFLECTIONEFFECTTYPE_CONVOLUTION;
            params.numChannels = frame.channels;
            params.irSize = frame.irFrames;
            tail = iplReflectionMixerApply(mixer, &params, &output) == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            produced = true;
        }
        if (lane) {
            lane->produced = produced;
            lane->nanos = elapsedNanos(started);
        } else {
            frame.produced = produced;
            frame.nanos = elapsedNanos(started);
        }
    }

    static void reflectionLaneJob(void* context, int lane) {
        auto& frame = *static_cast<ReflectionFrame*>(context);
        frame.engine->renderReflectionLane(frame, lane);
    }

    void processExactFrameLocked(
        const ListenerPose& listenerSnap,
        const QualitySettings& qSnap,
        const std::vector<SourceSpec>& specsSnap,
        float* outStereoInterleaved
    ) {
        const auto prepareStarted = DspClock::now();
        // Smoothly interpolate listener position (walking glide) & orientation per audio frame,
        // snapping immediately on first frame or large teleports (> 2.0 m).
        if (!hasRenderedListener_) {
            renderedListener_ = listenerSnap;
            hasRenderedListener_ = true;
        } else {
            const float dx = listenerSnap.x - renderedListener_.x;
            const float dy = listenerSnap.y - renderedListener_.y;
            const float dz = listenerSnap.z - renderedListener_.z;
            const float distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > 4.0f || distSq < 1e-6f) {
                renderedListener_.x = listenerSnap.x;
                renderedListener_.y = listenerSnap.y;
                renderedListener_.z = listenerSnap.z;
            } else {
                renderedListener_.x += dx * posSmoothAlpha_;
                renderedListener_.y += dy * posSmoothAlpha_;
                renderedListener_.z += dz * posSmoothAlpha_;
            }

            const float dYaw = wrapAngleDeg(listenerSnap.yawDeg - renderedListener_.yawDeg);
            const float dPitch = listenerSnap.pitchDeg - renderedListener_.pitchDeg;
            const float dRoll = listenerSnap.rollDeg - renderedListener_.rollDeg;
            renderedListener_.yawDeg = (std::fabs(dYaw) < 0.05f)
                ? listenerSnap.yawDeg
                : wrapAngleDeg(renderedListener_.yawDeg + dYaw * mediatool_spatial::turnAlpha(oriSmoothAlpha_, turnSmoothAlpha_, dYaw));
            renderedListener_.pitchDeg = (std::fabs(dPitch) < 0.05f)
                ? listenerSnap.pitchDeg
                : (renderedListener_.pitchDeg + dPitch * mediatool_spatial::turnAlpha(oriSmoothAlpha_, turnSmoothAlpha_, dPitch));
            renderedListener_.rollDeg = (std::fabs(dRoll) < 0.05f)
                ? listenerSnap.rollDeg
                : (renderedListener_.rollDeg + dRoll * mediatool_spatial::turnAlpha(oriSmoothAlpha_, turnSmoothAlpha_, dRoll));
        }

        const IPLCoordinateSpace3 listenerSpace = poseToSteamSpace(
            renderedListener_.x, renderedListener_.y, renderedListener_.z,
            renderedListener_.yawDeg, renderedListener_.pitchDeg, renderedListener_.rollDeg
        );
        if (reflectionResetPending_.exchange(false, std::memory_order_acq_rel)) {
            for (auto& slot : sources_) {
                if (slot.reflectionEffect) iplReflectionEffectReset(slot.reflectionEffect);
                slot.reflectionTail = false;
            }
            resetReflectionMixers();
            if (ambiDecodeEffect_) iplAmbisonicsDecodeEffectReset(ambiDecodeEffect_);
            decodeTail_ = false;
        }
        const int activeOrder = qSnap.ambisonicsOrder;
        const int activeAmbiCh = ambisonicChannels(activeOrder);

        std::memset(directMixBuf_.data[0], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        std::memset(directMixBuf_.data[1], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        const bool useMixer = useReflectionMixer_ && reflectionMixer_ != nullptr;
        const int lanes = (useMixer && parallelDspEnabled_) ? dspThreads_ : 1;
        unsigned activeMask = reflectionMixerTail_ ? 1u : 0u;
        int reflectionJobs = 0;
        bool mixedAnyReflection = false;
        bool hadDspActivity = false;
        bool sourceTailPending = false;
        // Copy one coherent set of simulator outputs, using preallocated storage.
        {
            std::lock_guard<std::mutex> outLock(outputsMutex_);
            for (int s = 0; s < numSources_; ++s)
                renderOutputs_[static_cast<size_t>(s)] = sources_[static_cast<size_t>(s)].latestOutputs;
        }

        for (int s = 0; s < numSources_; ++s) {
            const SourceSpec& spec = specsSnap[static_cast<size_t>(s)];
            SourceSlot& slot = sources_[static_cast<size_t>(s)];
            const float targetGain = spec.active ? spec.gain : 0.0f;

            // SDK-aligned per-source storage, allocated before playback.
            // All sources are prepared before any worker can read them.
            float* monoDst = slot.mono.data[0];
            const float* srcPtr = inputFifo_[static_cast<size_t>(s)].data();
            float g = slot.smoothedGain;
            bool hasInput = false;
            for (int i = 0; i < frameSize_; ++i) {
                g += (targetGain - g) * gainSmoothCoeff_;
                const float sample = std::isfinite(srcPtr[i]) ? srcPtr[i] * g : 0.0f;
                monoDst[i] = sample;
                hasInput = hasInput || sample != 0.0f;
            }
            slot.smoothedGain = targetGain == 0.0f && g < 1e-7f ? 0.0f : g;
            // Common direct-arrival time. Reflection IRs from this SDK are
            // relative to direct arrival (not absolute path delay).
            const float pdx = spec.x-renderedListener_.x;
            const float pdy = spec.y-renderedListener_.y;
            const float pdz = spec.z-renderedListener_.z;
            const double distanceM = std::sqrt(pdx*pdx+pdy*pdy+pdz*pdz);
            if (hasInput || slot.propagation.pending()) {
                hasInput = slot.propagation.process(monoDst, frameSize_, distanceM,
                    qSnap.enableDoppler, propagationTable_);
            }
            sourceTailPending = sourceTailPending || slot.propagation.pending();
            const bool nearPending = std::fabs(slot.nearBassStateL) > kTailSilence ||
                                     std::fabs(slot.nearBassStateR) > kTailSilence;
            auto& frame = sourceFrames_[static_cast<size_t>(s)];
            frame.hasInput = hasInput;
            frame.nearPending = nearPending;
            frame.active = hasInput || slot.directTail || slot.binauralTail || slot.reflectionTail || nearPending;
            const auto& simOut = renderOutputs_[static_cast<size_t>(s)];
            frame.reflectInput = hasInput && slot.reflectionEffect &&
                qSnap.enableReflections && qSnap.reflectionsMix > 1e-4f && simOut.reflections.ir != nullptr;
            frame.reflectionJob = slot.reflectionEffect && (frame.reflectInput || slot.reflectionTail);
            if (frame.reflectionJob) {
                activeMask |= 1u << (s % lanes);
                ++reflectionJobs;
            }
            hadDspActivity = hadDspActivity || frame.active;
        }
        for (int lane = 1; lane < lanes; ++lane) {
            if (extraLanes_[static_cast<size_t>(lane - 1)].tail) activeMask |= 1u << lane;
        }
        ReflectionFrame reflection{this, lanes, activeAmbiCh, std::min(maxIrSamples_,
            static_cast<int>(std::ceil(qSnap.durationSec * static_cast<float>(sampleRate_)))), useMixer};
        const unsigned workerMask = activeMask & ~1u;
        const int64_t prepareNs = elapsedNanos(prepareStarted);
        const auto reflectionStarted = DspClock::now();
        if (workerMask) dspPool_.begin(workerMask, &reflection, reflectionLaneJob);

        // Direct/binaural HRTF stays on this thread. IPLHRTF has mutable
        // interpolation scratch and is NOT safe to share between worker calls.
        // Meanwhile the workers render independent full convolution groups.
        const auto directStarted = DspClock::now();
        for (int s = 0; s < numSources_; ++s) {
            const auto& frame = sourceFrames_[static_cast<size_t>(s)];
            if (!frame.active) continue;
            const bool hasInput = frame.hasInput;
            const bool nearPending = frame.nearPending;
            const auto& spec = specsSnap[static_cast<size_t>(s)];
            auto& slot = sources_[static_cast<size_t>(s)];
            const auto& simOut = renderOutputs_[static_cast<size_t>(s)];
            // 1. Direct Path: distance + air absorption + volumetric occlusion + frequency-dependent transmission.
            IPLDirectEffectParams directParams = simOut.direct;
            int directFlags = IPL_DIRECTEFFECTFLAGS_APPLYDISTANCEATTENUATION;
            if (qSnap.enableAirAbsorption) directFlags |= IPL_DIRECTEFFECTFLAGS_APPLYAIRABSORPTION;
            if (spec.directivityWeight > 0.001f) directFlags |= IPL_DIRECTEFFECTFLAGS_APPLYDIRECTIVITY;
            if (qSnap.enableOcclusion) directFlags |= IPL_DIRECTEFFECTFLAGS_APPLYOCCLUSION;
            if (qSnap.enableOcclusion && qSnap.enableTransmission) {
                directFlags |= IPL_DIRECTEFFECTFLAGS_APPLYTRANSMISSION;
            }
            directParams.flags = static_cast<IPLDirectEffectFlags>(directFlags);
            directParams.transmissionType = IPL_TRANSMISSIONTYPE_FREQDEPENDENT;

            bool directProduced = false;
            if (hasInput) {
                slot.directTail = iplDirectEffectApply(slot.directEffect, &directParams, &slot.mono, &directOutBuf_)
                    == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
                directProduced = true;
            } else if (slot.directTail) {
                slot.directTail = iplDirectEffectGetTail(slot.directEffect, &directOutBuf_)
                    == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
                directProduced = true;
            }

            // 2. Direct Binaural HRTF spatialization using live listener pose.
            const IPLVector3 srcSteamPos = archToSteam(spec.x, spec.y, spec.z);
            const IPLVector3 relDir = iplCalculateRelativeDirection(
                context_, srcSteamPos, listenerSpace.origin, listenerSpace.ahead, listenerSpace.up
            );
            IPLBinauralEffectParams binParams{};
            binParams.direction = relDir;
            binParams.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
            binParams.spatialBlend = 1.0f;
            binParams.hrtf = hrtf_;
            binParams.peakDelays = nullptr;

            std::memset(binauralTempBuf_.data[0], 0, static_cast<size_t>(frameSize_) * sizeof(float));
            std::memset(binauralTempBuf_.data[1], 0, static_cast<size_t>(frameSize_) * sizeof(float));
            if (directProduced) {
                slot.binauralTail = iplBinauralEffectApply(slot.binauralEffect, &binParams, &directOutBuf_, &binauralTempBuf_)
                    == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            } else if (slot.binauralTail) {
                slot.binauralTail = iplBinauralEffectGetTail(slot.binauralEffect, &binauralTempBuf_)
                    == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            }

            // 2b. Near-Field Acoustic Model (< 1.0 m): smooth sub-1m loudness extension,
            // ear-spacing ILD contrast, and subtle low-frequency proximity warmth.
            const float sdx = srcSteamPos.x - listenerSpace.origin.x;
            const float sdy = srcSteamPos.y - listenerSpace.origin.y;
            const float sdz = srcSteamPos.z - listenerSpace.origin.z;
            const float distM = std::sqrt(sdx * sdx + sdy * sdy + sdz * sdz);
            float targetNearL = 1.0f;
            float targetNearR = 1.0f;
            float targetNearBass = 0.0f;
            if (distM < 1.0f) {
                const float dEff = std::max(distM, 0.20f);
                const float nf = clampF((1.0f - dEff) / 0.80f, 0.0f, 1.0f, 0.0f);
                const float nearDistGain = 1.0f / std::pow(dEff, 0.45f);
                constexpr float kEarHalfSpanM = 0.0875f;
                constexpr float kFarRefDistM = 1.5f;
                const float rx = clampF(relDir.x, -1.0f, 1.0f, 0.0f);
                const float rR = std::sqrt(dEff * dEff + kEarHalfSpanM * kEarHalfSpanM - 2.0f * dEff * kEarHalfSpanM * rx);
                const float rL = std::sqrt(dEff * dEff + kEarHalfSpanM * kEarHalfSpanM + 2.0f * dEff * kEarHalfSpanM * rx);
                const float rR0 = std::sqrt(kFarRefDistM * kFarRefDistM + kEarHalfSpanM * kEarHalfSpanM - 2.0f * kFarRefDistM * kEarHalfSpanM * rx);
                const float rL0 = std::sqrt(kFarRefDistM * kFarRefDistM + kEarHalfSpanM * kEarHalfSpanM + 2.0f * kFarRefDistM * kEarHalfSpanM * rx);
                const float ildL = clampF((dEff / std::max(rL, 0.05f)) / (kFarRefDistM / rL0), 0.45f, 1.85f, 1.0f);
                const float ildR = clampF((dEff / std::max(rR, 0.05f)) / (kFarRefDistM / rR0), 0.45f, 1.85f, 1.0f);
                targetNearL = nearDistGain * (1.0f + nf * (ildL - 1.0f));
                targetNearR = nearDistGain * (1.0f + nf * (ildR - 1.0f));
                targetNearBass = 0.38f * nf;
            }
            const bool needNearField =
                distM < 1.0f ||
                std::fabs(slot.smoothedNearL - 1.0f) > 1e-4f ||
                std::fabs(slot.smoothedNearR - 1.0f) > 1e-4f ||
                slot.smoothedNearBass > 1e-4f;
            if (needNearField || nearPending) {
                float* binL = binauralTempBuf_.data[0];
                float* binR = binauralTempBuf_.data[1];
                float nL = slot.smoothedNearL;
                float nR = slot.smoothedNearR;
                float nB = slot.smoothedNearBass;
                float lpL = slot.nearBassStateL;
                float lpR = slot.nearBassStateR;
                for (int i = 0; i < frameSize_; ++i) {
                    nL += (targetNearL - nL) * gainSmoothCoeff_;
                    nR += (targetNearR - nR) * gainSmoothCoeff_;
                    nB += (targetNearBass - nB) * gainSmoothCoeff_;
                    const float sL = binL[i] * nL;
                    const float sR = binR[i] * nR;
                    lpL += (sL - lpL) * nearBassCoeff_;
                    lpR += (sR - lpR) * nearBassCoeff_;
                    binL[i] = sL + lpL * nB;
                    binR[i] = sR + lpR * nB;
                }
                slot.smoothedNearL = nL;
                slot.smoothedNearR = nR;
                slot.smoothedNearBass = nB;
                slot.nearBassStateL = lpL;
                slot.nearBassStateR = lpR;
            }

            iplAudioBufferMix(context_, &binauralTempBuf_, &directMixBuf_);

        }
        const int64_t directNs = elapsedNanos(directStarted);
        // Lane 0 is computed on the render producer, including serial mode.
        // If only other lanes have jobs, lane 0 still clears its output.
        renderReflectionLane(reflection, 0);
        const auto waitStarted = DspClock::now();
        if (workerMask) dspPool_.finish();
        const int64_t waitNs = workerMask ? elapsedNanos(waitStarted) : 0;
        mixedAnyReflection = reflection.produced;
        int64_t maxLaneNs = reflection.nanos, sumLaneNs = reflection.nanos;
        int usedLanes = (activeMask & 1u) ? 1 : 0;
        // All workers are joined; deterministic ascending-lane sum. No
        // per-group EQ, limiter or binaural decode (those are applied once).
        for (int lane = 1; lane < lanes; ++lane) {
            if (!(workerMask & (1u << lane))) continue;
            auto& result = extraLanes_[static_cast<size_t>(lane - 1)];
            ++usedLanes;
            maxLaneNs = std::max(maxLaneNs, result.nanos);
            sumLaneNs += result.nanos;
            if (!result.produced) continue;
            mixedAnyReflection = true;
            for (int c = 0; c < activeAmbiCh; ++c) {
                float* dst = ambiMixBuf_.data[c];
                const float* src = result.output.data[c];
                for (int i = 0; i < frameSize_; ++i) dst[i] += src[i];
            }
        }
        const int64_t reflectionNs = elapsedNanos(reflectionStarted);
        for (const auto& slot : sources_) {
            sourceTailPending = sourceTailPending || slot.directTail || slot.binauralTail ||
                slot.reflectionTail || std::fabs(slot.nearBassStateL) > kTailSilence ||
                std::fabs(slot.nearBassStateR) > kTailSilence;
        }
        const auto decodeStarted = DspClock::now();

        // 4. Decode combined room Ambisonics reflections to binaural stereo (live head rotation).
        lastDecodedOrder_ = 0;
        lastThirdOrderPeak_ = 0.0f;
        std::memset(reflStereoBuf_.data[0], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        std::memset(reflStereoBuf_.data[1], 0, static_cast<size_t>(frameSize_) * sizeof(float));
        if (mixedAnyReflection) {
            IPLAmbisonicsDecodeEffectParams decParams{};
            decParams.order = activeOrder;
            decParams.hrtf = hrtf_;
            decParams.orientation = listenerSpace;
            decParams.binaural = IPL_TRUE;

            IPLAudioBuffer ambiView{};
            ambiView.numChannels = activeAmbiCh;
            ambiView.numSamples = frameSize_;
            ambiView.data = ambiMixBuf_.data;

            lastDecodedOrder_ = activeOrder;
            if (captureAmbisonicsDiagnostics_ && activeOrder == 3) {
                // Test-only opt-in: prove the actual summed degree-3 field has
                // signal, rather than merely reporting the requested order.
                for (int c = 9; c < activeAmbiCh; ++c) {
                    for (int i = 0; i < frameSize_; ++i) {
                        lastThirdOrderPeak_ = std::max(lastThirdOrderPeak_, std::fabs(ambiMixBuf_.data[c][i]));
                    }
                }
            }
            decodeTail_ = iplAmbisonicsDecodeEffectApply(ambiDecodeEffect_, &decParams, &ambiView, &reflStereoBuf_)
                == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            hadDspActivity = true;
        } else if (decodeTail_) {
            decodeTail_ = iplAmbisonicsDecodeEffectGetTail(ambiDecodeEffect_, &reflStereoBuf_)
                == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            hadDspActivity = true;
        }

        const int64_t decodeNs = elapsedNanos(decodeStarted);
        const auto postStarted = DspClock::now();
        // 5. Smooth mix combine + Headphone Parametric EQ + Lookahead Limiter.
        const float targetDirectMix = qSnap.directMix;
        const float targetReflMix = qSnap.enableReflections ? qSnap.reflectionsMix : 0.0f;
        float peak = 0.0f;
        for (int i = 0; i < frameSize_; ++i) {
            smoothedDirectMix_ += (targetDirectMix - smoothedDirectMix_) * gainSmoothCoeff_;
            smoothedReflMix_ += (targetReflMix - smoothedReflMix_) * gainSmoothCoeff_;
            float outL = directMixBuf_.data[0][i] * smoothedDirectMix_ + reflStereoBuf_.data[0][i] * smoothedReflMix_;
            float outR = directMixBuf_.data[1][i] * smoothedDirectMix_ + reflStereoBuf_.data[1][i] * smoothedReflMix_;
            if (!std::isfinite(outL)) outL = 0.0f;
            if (!std::isfinite(outR)) outR = 0.0f;
            headphoneEq_.processStereo(outL, outR);
            limiter_.processStereo(outL, outR);
            outStereoInterleaved[i * 2] = outL;
            outStereoInterleaved[i * 2 + 1] = outR;
            peak = std::max(peak, std::max(std::fabs(outL), std::fabs(outR)));
        }
        // After SDK tail completion, settle IIR EQ and limiter. Do not stop on
        // silence alone while a reflection or HRTF tail is still pending.
        const bool mixerPending = anyReflectionMixerTail();
        if (hadDspActivity || sourceTailPending || mixerPending || decodeTail_ || peak > kTailSilence) {
            postQuietBlocks_ = 0;
        } else {
            postQuietBlocks_ = std::min(kPostQuietBlocks, postQuietBlocks_ + 1);
        }
        tailPending_ = sourceTailPending || mixerPending || decodeTail_ || postQuietBlocks_ < kPostQuietBlocks;
        const int64_t values[12] = {1, workerMask ? 1 : 0, prepareNs, directNs, reflectionNs,
            maxLaneNs, waitNs, decodeNs, elapsedNanos(postStarted), sumLaneNs, usedLanes, reflectionJobs};
        for (size_t i = 0; i < dspStats_.size(); ++i)
            dspStats_[i].fetch_add(values[i], std::memory_order_relaxed);
    }

    bool createHrtfLocked(const char* sofaFilePath, std::string& errorOut) {
        IPLHRTF next = nullptr;
        if (!buildHrtfLocked(sofaFilePath, next, errorOut)) return false;
        if (hrtf_) iplHRTFRelease(&hrtf_);
        hrtf_ = next;
        return true;
    }

    bool buildHrtfLocked(const char* sofaFilePath, IPLHRTF& newHrtf, std::string& errorOut) {
        IPLHRTFSettings hrtfSettings{};
        if (sofaFilePath && sofaFilePath[0] != '\0') {
            hrtfSettings.type = IPL_HRTFTYPE_SOFA;
            hrtfSettings.sofaFileName = sofaFilePath;
            hrtfSettings.volume = 1.0f;
            hrtfSettings.normType = IPL_HRTFNORMTYPE_RMS;
        } else {
            hrtfSettings.type = IPL_HRTFTYPE_DEFAULT;
            hrtfSettings.volume = 1.0f;
            hrtfSettings.normType = IPL_HRTFNORMTYPE_NONE;
        }

        newHrtf = nullptr;
        IPLerror err = iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &newHrtf);
        if (err != IPL_STATUS_SUCCESS || !newHrtf) {
            if (newHrtf) iplHRTFRelease(&newHrtf);
            errorOut = "Không khởi tạo được Steam Audio HRTF đã chọn";
            return false;
        }

        return true;
    }

    static void appendQuad(
        std::vector<IPLVector3>& verts,
        std::vector<IPLTriangle>& tris,
        std::vector<IPLint32>& matIndices,
        const IPLVector3& v0,
        const IPLVector3& v1,
        const IPLVector3& v2,
        const IPLVector3& v3,
        IPLint32 matIdx
    ) {
        const IPLint32 base = static_cast<IPLint32>(verts.size());
        verts.push_back(v0);
        verts.push_back(v1);
        verts.push_back(v2);
        verts.push_back(v3);
        tris.push_back(IPLTriangle{{base + 0, base + 1, base + 2}});
        tris.push_back(IPLTriangle{{base + 0, base + 2, base + 3}});
        matIndices.push_back(matIdx);
        matIndices.push_back(matIdx);
    }

    static void appendObstacleBox(
        std::vector<IPLVector3>& verts,
        std::vector<IPLTriangle>& tris,
        std::vector<IPLint32>& matIndices,
        const WallObstacle& wall,
        IPLint32 matIdx
    ) {
        constexpr float kDegToRad = 3.14159265358979323846f / 180.0f;
        const float rad = wall.yawDeg * kDegToRad;
        const float c = std::cos(rad);
        const float s = std::sin(rad);

        const float hw = wall.width * 0.5f;
        const float ht = wall.thickness * 0.5f;
        const float hh = wall.height * 0.5f;

        auto pt = [&](float lx, float ly, float lz) -> IPLVector3 {
            const float wx = wall.centerX + lx * c - ly * s;
            const float wy = wall.centerY + lx * s + ly * c;
            const float wz = wall.centerZ + lz;
            return archToSteam(wx, wy, wz);
        };

        const IPLVector3 b0 = pt(-hw, -ht, -hh);
        const IPLVector3 b1 = pt( hw, -ht, -hh);
        const IPLVector3 b2 = pt( hw,  ht, -hh);
        const IPLVector3 b3 = pt(-hw,  ht, -hh);
        const IPLVector3 t0 = pt(-hw, -ht,  hh);
        const IPLVector3 t1 = pt( hw, -ht,  hh);
        const IPLVector3 t2 = pt( hw,  ht,  hh);
        const IPLVector3 t3 = pt(-hw,  ht,  hh);

        appendQuad(verts, tris, matIndices, b0, b1, t1, t0, matIdx);
        appendQuad(verts, tris, matIndices, b2, b3, t3, t2, matIdx);
        appendQuad(verts, tris, matIndices, b3, b0, t0, t3, matIdx);
        appendQuad(verts, tris, matIndices, b1, b2, t2, t1, matIdx);
        appendQuad(verts, tris, matIndices, t0, t1, t2, t3, matIdx);
        appendQuad(verts, tris, matIndices, b3, b2, b1, b0, matIdx);
    }

    void rebuildSceneAndSimulateLocked(bool rebuildScene, bool runReflections, bool runDirect = true) {
        RoomDimensions roomSnap{};
        IPLMaterial matsSnap[6]{};
        std::vector<WallObstacle> wallsSnap;
        ListenerPose listenerSnap{};
        QualitySettings qSnap{};
        std::vector<SourceSpec> specsSnap;
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            roomSnap = room_;
            for (int i = 0; i < 6; ++i) matsSnap[i] = roomMaterials_[i];
            wallsSnap = walls_;
            listenerSnap = listener_;
            qSnap = quality_;
            specsSnap = sourceSpecs_;
            if (runReflections) {
                lastReflListener_ = listenerSnap;
            }
        }

        if (rebuildScene) {
            IPLSceneSettings sceneSettings{};
            sceneSettings.type = IPL_SCENETYPE_DEFAULT;
            IPLScene newScene = nullptr;
            if (iplSceneCreate(context_, &sceneSettings, &newScene) == IPL_STATUS_SUCCESS && newScene) {
                std::vector<IPLVector3> verts;
                std::vector<IPLTriangle> tris;
                std::vector<IPLint32> matIndices;
                std::vector<IPLMaterial> materials;

                for (int i = 0; i < 6; ++i) {
                    materials.push_back(matsSnap[i]);
                }

                const float hx = roomSnap.widthX * 0.5f;
                const float hy = roomSnap.lengthY * 0.5f;
                const float hz = roomSnap.heightZ;

                const IPLVector3 f0 = archToSteam(-hx, -hy, 0.0f);
                const IPLVector3 f1 = archToSteam( hx, -hy, 0.0f);
                const IPLVector3 f2 = archToSteam( hx,  hy, 0.0f);
                const IPLVector3 f3 = archToSteam(-hx,  hy, 0.0f);
                const IPLVector3 c0 = archToSteam(-hx, -hy, hz);
                const IPLVector3 c1 = archToSteam( hx, -hy, hz);
                const IPLVector3 c2 = archToSteam( hx,  hy, hz);
                const IPLVector3 c3 = archToSteam(-hx,  hy, hz);

                appendQuad(verts, tris, matIndices, f0, f1, f2, f3, 0); // Floor
                appendQuad(verts, tris, matIndices, c3, c2, c1, c0, 1); // Ceiling
                appendQuad(verts, tris, matIndices, f3, f2, c2, c3, 2); // Front wall (+Y)
                appendQuad(verts, tris, matIndices, f1, f0, c0, c1, 3); // Back wall (-Y)
                appendQuad(verts, tris, matIndices, f0, f3, c3, c0, 4); // Left wall (-X)
                appendQuad(verts, tris, matIndices, f2, f1, c1, c2, 5); // Right wall (+X)

                for (const auto& wall : wallsSnap) {
                    const IPLint32 matIdx = static_cast<IPLint32>(materials.size());
                    materials.push_back(wall.material);
                    appendObstacleBox(verts, tris, matIndices, wall, matIdx);
                }

                IPLStaticMeshSettings meshSettings{};
                meshSettings.numVertices = static_cast<IPLint32>(verts.size());
                meshSettings.numTriangles = static_cast<IPLint32>(tris.size());
                meshSettings.numMaterials = static_cast<IPLint32>(materials.size());
                meshSettings.vertices = verts.data();
                meshSettings.triangles = tris.data();
                meshSettings.materialIndices = matIndices.data();
                meshSettings.materials = materials.data();

                IPLStaticMesh newMesh = nullptr;
                if (iplStaticMeshCreate(newScene, &meshSettings, &newMesh) == IPL_STATUS_SUCCESS && newMesh) {
                    iplStaticMeshAdd(newMesh, newScene);
                    iplSceneCommit(newScene);
                    iplSimulatorSetScene(simulator_, newScene);
                    iplSimulatorCommit(simulator_);

                    if (staticMesh_) iplStaticMeshRelease(&staticMesh_);
                    if (scene_) iplSceneRelease(&scene_);
                    staticMesh_ = newMesh;
                    scene_ = newScene;
                } else {
                    iplSceneRelease(&newScene);
                }
            }
        }

        const IPLCoordinateSpace3 listenerSpace = poseToSteamSpace(
            listenerSnap.x, listenerSnap.y, listenerSnap.z,
            listenerSnap.yawDeg, listenerSnap.pitchDeg, listenerSnap.rollDeg
        );

        IPLSimulationSharedInputs shared{};
        shared.listener = listenerSpace;
        shared.numRays = qSnap.numRays;
        shared.numBounces = qSnap.numBounces;
        shared.duration = qSnap.durationSec;
        shared.order = qSnap.ambisonicsOrder;
        shared.irradianceMinDistance = 1.0f;

        iplSimulatorSetSharedInputs(
            simulator_,
            static_cast<IPLSimulationFlags>(IPL_SIMULATIONFLAGS_DIRECT | IPL_SIMULATIONFLAGS_REFLECTIONS),
            &shared
        );

        bool anyActiveSource = false;
        for (int s = 0; s < numSources_; ++s) {
            const SourceSpec& spec = specsSnap[static_cast<size_t>(s)];
            SourceSlot& slot = sources_[static_cast<size_t>(s)];
            if (spec.active && !slot.simRegistered) {
                iplSourceAdd(slot.simSource, simulator_);
                slot.simRegistered = true;
            } else if (!spec.active && slot.simRegistered) {
                iplSourceRemove(slot.simSource, simulator_);
                slot.simRegistered = false;
            }
            if (!slot.simRegistered) continue;
            anyActiveSource = true;

            IPLSimulationInputs inputs{};
            inputs.flags = static_cast<IPLSimulationFlags>(
                IPL_SIMULATIONFLAGS_DIRECT | (qSnap.enableReflections ? IPL_SIMULATIONFLAGS_REFLECTIONS : 0)
            );
            int dFlags = IPL_DIRECTSIMULATIONFLAGS_DISTANCEATTENUATION;
            if (qSnap.enableAirAbsorption) dFlags |= IPL_DIRECTSIMULATIONFLAGS_AIRABSORPTION;
            if (spec.directivityWeight > 0.001f) dFlags |= IPL_DIRECTSIMULATIONFLAGS_DIRECTIVITY;
            if (qSnap.enableOcclusion) dFlags |= IPL_DIRECTSIMULATIONFLAGS_OCCLUSION;
            if (qSnap.enableOcclusion && qSnap.enableTransmission) {
                dFlags |= IPL_DIRECTSIMULATIONFLAGS_TRANSMISSION;
            }
            inputs.directFlags = static_cast<IPLDirectSimulationFlags>(dFlags);
            inputs.source = poseToSteamSpace(spec.x, spec.y, spec.z, spec.yawDeg, spec.pitchDeg, 0.0f);
            inputs.distanceAttenuationModel.type = IPL_DISTANCEATTENUATIONTYPE_DEFAULT;
            inputs.airAbsorptionModel.type = IPL_AIRABSORPTIONTYPE_DEFAULT;
            inputs.directivity.dipoleWeight = spec.directivityWeight;
            inputs.directivity.dipolePower = spec.directivityPower;
            inputs.occlusionType = IPL_OCCLUSIONTYPE_VOLUMETRIC;
            inputs.occlusionRadius = spec.radiusM;
            inputs.numOcclusionSamples = qSnap.occlusionSamples;
            inputs.reverbScale[0] = 1.0f;
            inputs.reverbScale[1] = 1.0f;
            inputs.reverbScale[2] = 1.0f;
            inputs.hybridReverbTransitionTime = qSnap.hybridTransitionSec;
            inputs.hybridReverbOverlapPercent = qSnap.hybridOverlap;
            inputs.baked = IPL_FALSE;
            inputs.numTransmissionRays = qSnap.numTransmissionRays;

            iplSourceSetInputs(slot.simSource, inputs.flags, &inputs);
        }

        iplSimulatorCommit(simulator_);
        if (!anyActiveSource) {
            if (runReflections) {
                std::lock_guard<std::mutex> stateLock(stateMutex_);
                lastReflRunTime_ = std::chrono::steady_clock::now();
            }
            return;
        }
        if (runDirect) {
            runTimedDirectSimulation();
            // Publish the new direct path without waiting for a potentially long
            // reflection trace. Keep the old reflection handles until the normal swap.
            if (runReflections && qSnap.enableReflections) {
                std::lock_guard<std::mutex> outLock(outputsMutex_);
                for (auto& source : sources_) {
                    if (!source.simRegistered) continue;
                    IPLSimulationOutputs now{};
                    iplSourceGetOutputs(source.simSource, IPL_SIMULATIONFLAGS_DIRECT, &now);
                    source.latestOutputs.direct = now.direct;
                }
            }
        }
        if (runReflections && qSnap.enableReflections) {
            runTimedReflectionSimulation();
            std::lock_guard<std::mutex> stateLock(stateMutex_);
            lastReflRunTime_ = std::chrono::steady_clock::now();
        }

        std::lock_guard<std::mutex> outLock(outputsMutex_);
        for (int s = 0; s < numSources_; ++s) {
            if (!sources_[static_cast<size_t>(s)].simRegistered) continue;
            IPLSimulationOutputs out{};
            iplSourceGetOutputs(
                sources_[static_cast<size_t>(s)].simSource,
                static_cast<IPLSimulationFlags>(IPL_SIMULATIONFLAGS_DIRECT | IPL_SIMULATIONFLAGS_REFLECTIONS),
                &out
            );
            sources_[static_cast<size_t>(s)].latestOutputs = out;

            const SourceSpec& spec = specsSnap[static_cast<size_t>(s)];
            const float dx = spec.x - listenerSnap.x;
            const float dy = spec.y - listenerSnap.y;
            const float dz = spec.z - listenerSnap.z;
            SourceTelemetry t{};
            t.distanceM = std::sqrt(dx * dx + dy * dy + dz * dz);
            t.distanceAttenuation = out.direct.distanceAttenuation;
            t.occlusion = out.direct.occlusion;
            t.transmissionLow = out.direct.transmission[0];
            t.transmissionMid = out.direct.transmission[1];
            t.transmissionHigh = out.direct.transmission[2];
            t.airAbsorptionLow = out.direct.airAbsorption[0];
            t.airAbsorptionMid = out.direct.airAbsorption[1];
            t.airAbsorptionHigh = out.direct.airAbsorption[2];
            t.reverbTimeLow = out.reflections.reverbTimes[0];
            t.reverbTimeMid = out.reflections.reverbTimes[1];
            t.reverbTimeHigh = out.reflections.reverbTimes[2];
            telemetry_[static_cast<size_t>(s)] = t;
        }
    }

    void simulationWorkerLoop() {
        constexpr auto kMinReflInterval = std::chrono::milliseconds(50);
        while (!stopWorker_.load(std::memory_order_acquire)) {
            {
                std::unique_lock<std::mutex> lock(stateMutex_);
                workerCv_.wait(lock, [this]() {
                    return stopWorker_.load(std::memory_order_acquire) ||
                           sceneDirty_ || directDirty_ || reflectionsDirty_;
                });
                if (stopWorker_.load(std::memory_order_acquire)) break;
                // Do not poll/sleep while waiting for the next allowed reflection update.
                if (!sceneDirty_ && !directDirty_ && reflectionsDirty_) {
                    const auto due = lastReflRunTime_ + kMinReflInterval;
                    if (std::chrono::steady_clock::now() < due) {
                        workerCv_.wait_until(lock, due, [this]() {
                            return stopWorker_.load(std::memory_order_acquire) || sceneDirty_ || directDirty_;
                        });
                    }
                }
            }
            // Acquire in the same order as runSimulationSync. Only claim dirty work after
            // owning the simulator; a synchronous exporter can never miss an in-flight update.
            std::lock_guard<std::mutex> simLock(simRunMutex_);
            bool needScene = false;
            bool needDirect = false;
            bool needRefl = false;
            {
                std::lock_guard<std::mutex> lock(stateMutex_);
                if (stopWorker_.load(std::memory_order_acquire)) break;
                const bool reflReady = std::chrono::steady_clock::now() - lastReflRunTime_ >= kMinReflInterval;
                needScene = sceneDirty_;
                needDirect = directDirty_ || sceneDirty_;
                needRefl = sceneDirty_ || (reflectionsDirty_ && reflReady);
                sceneDirty_ = false;
                directDirty_ = false;
                if (needRefl) reflectionsDirty_ = false;
            }
            if (needScene || needDirect || needRefl) {
                rebuildSceneAndSimulateLocked(needScene, needRefl, needDirect);
            }
        }
    }

    bool initialized_ = false;
    int sampleRate_ = 48000;
    int frameSize_ = 512;
    int numSources_ = 2;
    int maxOrder_ = 1; // configured capability
    int allocatedOrder_ = 1;
    int maxAmbisonicChannels_ = 4;
    float maxDurationSec_ = 2.0f;
    int maxIrSamples_ = 96000;
    float gainSmoothCoeff_ = 0.002f;
    float posSmoothAlpha_ = 0.12f;
    float oriSmoothAlpha_ = 0.26f;
    float turnSmoothAlpha_ = 0.26f;
    float nearBassCoeff_ = 0.028f;
    float smoothedDirectMix_ = 1.0f;
    float smoothedReflMix_ = 1.0f;

    IPLContext context_ = nullptr;
    IPLAudioSettings audioSettings_{};
    IPLHRTF hrtf_ = nullptr;
    IPLScene scene_ = nullptr;
    IPLStaticMesh staticMesh_ = nullptr;
    IPLSimulator simulator_ = nullptr;
    IPLSimulationSettings simulationSettings_{};
    IPLReflectionEffectType reflectionType_ = IPL_REFLECTIONEFFECTTYPE_HYBRID;
    IPLAmbisonicsDecodeEffect ambiDecodeEffect_ = nullptr;
    IPLReflectionMixer reflectionMixer_ = nullptr;
    bool reflectionMixerTail_ = false;
    bool useReflectionMixer_ = true;
    int dspThreads_ = 1;
    bool parallelDspEnabled_ = true;
    DspLanePool dspPool_;
    std::array<ReflectionLane, DspLanePool::kMaxLanes - 1> extraLanes_{};
    std::array<SourceFrame, kMaxEnvironmentSources> sourceFrames_{};
    std::array<std::atomic<int64_t>, 12> dspStats_{};

    bool buffersAllocated_ = false;
    IPLAudioBuffer directOutBuf_{};
    IPLAudioBuffer binauralTempBuf_{};
    IPLAudioBuffer directMixBuf_{};
    IPLAudioBuffer ambiTempBuf_{};
    IPLAudioBuffer ambiMixBuf_{};
    IPLAudioBuffer reflStereoBuf_{};

    PropagationSincTable propagationTable_;
    std::vector<SourceSlot> sources_;
    std::vector<SourceSpec> sourceSpecs_;
    std::vector<SourceSpec> renderSpecs_; // allocated once, render thread only
    std::vector<IPLSimulationOutputs> renderOutputs_;
    std::vector<SourceTelemetry> telemetry_;

    // Click-free arbitrary-block-size framing FIFOs
    std::vector<std::vector<float>> inputFifo_;
    int inputFifoFill_ = 0;
    std::vector<float> outputFifo_;
    size_t outputFifoReadPos_ = 0;
    std::vector<float> blockStereoScratch_;

    bool geometryConfigured_ = false;
    RoomDimensions room_{};
    IPLMaterial roomMaterials_[6]{};
    std::vector<WallObstacle> walls_;
    ListenerPose listener_{};
    ListenerPose renderedListener_{};
    bool hasRenderedListener_ = false;
    ListenerPose lastReflListener_{};
    QualitySettings quality_{};

    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};
    mediatool_openal::LookaheadLimiter limiter_{};

    mutable std::mutex stateMutex_;
    mutable std::mutex outputsMutex_;
    std::mutex simRunMutex_;
    static constexpr float kTailSilence = 1e-6f;
    static constexpr int kPostQuietBlocks = 4;
    bool decodeTail_ = false;
    bool captureAmbisonicsDiagnostics_ = false;
    int lastDecodedOrder_ = 0;
    float lastThirdOrderPeak_ = 0.0f;
    int postQuietBlocks_ = kPostQuietBlocks;
    bool tailPending_ = false;
    std::mutex audioMutex_;
    std::mutex reflectionPreparationMutex_;

    std::condition_variable workerCv_;
    std::atomic<int64_t> directRuns_{0}, directNanos_{0};
    std::atomic<int64_t> reflectionRuns_{0}, reflectionNanos_{0};
    std::atomic<bool> stopWorker_{false};
    std::atomic<bool> reflectionResetPending_{false};
    std::thread workerThread_;
    std::chrono::steady_clock::time_point lastReflRunTime_{};
    bool sceneDirty_ = false;
    bool directDirty_ = false;
    bool reflectionsDirty_ = false;
};

} // namespace mediatool_env
