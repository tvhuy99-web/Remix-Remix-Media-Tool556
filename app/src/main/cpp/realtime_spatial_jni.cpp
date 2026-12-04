#include <jni.h>
#include <android/log.h>
#include <phonon.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kTargetPeak = 0.89125094f; // -1.0 dBFS ceiling
constexpr float kSoftKneeThreshold = 0.80f;
constexpr float kBassCrossoverHz = 120.0f;
constexpr const char* kTag = "MediaToolRealtimeSpatial";

// 2nd-order biquad filter (used in pairs for 4th-order Linkwitz-Riley crossover at 120 Hz).
struct Biquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = 0.0f;
        z2 = 0.0f;
    }

    void configureButterworthLowPass(float sampleRate, float cutoffHz) {
        const float w0 = 2.0f * kPi * cutoffHz / sampleRate;
        const float cosW0 = std::cos(w0);
        const float alpha = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + alpha;
        b0 = ((1.0f - cosW0) * 0.5f) / a0;
        b1 = (1.0f - cosW0) / a0;
        b2 = ((1.0f - cosW0) * 0.5f) / a0;
        a1 = (-2.0f * cosW0) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void configureButterworthHighPass(float sampleRate, float cutoffHz) {
        const float w0 = 2.0f * kPi * cutoffHz / sampleRate;
        const float cosW0 = std::cos(w0);
        const float alpha = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + alpha;
        b0 = ((1.0f + cosW0) * 0.5f) / a0;
        b1 = -(1.0f + cosW0) / a0;
        b2 = ((1.0f + cosW0) * 0.5f) / a0;
        a1 = (-2.0f * cosW0) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

struct LR4Crossover {
    Biquad lp1, lp2;
    Biquad hp1, hp2;

    void configure(float sampleRate, float cutoffHz) {
        lp1.configureButterworthLowPass(sampleRate, cutoffHz);
        lp2.configureButterworthLowPass(sampleRate, cutoffHz);
        hp1.configureButterworthHighPass(sampleRate, cutoffHz);
        hp2.configureButterworthHighPass(sampleRate, cutoffHz);
    }

    void reset() {
        lp1.reset();
        lp2.reset();
        hp1.reset();
        hp2.reset();
    }

    inline void split(float x, float& lowOut, float& highOut) {
        lowOut = lp2.process(lp1.process(x));
        highOut = hp2.process(hp1.process(x));
    }
};

struct RoomGeometrySpec {
    float widthM;
    float lengthM;
    float heightM;
    float irDurationSec;
    IPLMaterial wallMaterial;
    IPLMaterial floorMaterial;
    IPLMaterial ceilingMaterial;
};

RoomGeometrySpec roomPresetSpec(int preset) {
    switch (preset) {
        case 1: // STUDIO
            return RoomGeometrySpec{
                5.2f, 4.4f, 2.9f, 0.9f,
                IPLMaterial{{0.24f, 0.36f, 0.48f}, 0.45f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.20f, 0.45f, 0.65f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.30f, 0.50f, 0.65f}, 0.55f, {0.0f, 0.0f, 0.0f}},
            };
        case 2: // LIVING_ROOM
            return RoomGeometrySpec{
                7.2f, 5.6f, 3.1f, 1.3f,
                IPLMaterial{{0.14f, 0.22f, 0.30f}, 0.40f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.18f, 0.38f, 0.55f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.12f, 0.18f, 0.24f}, 0.35f, {0.0f, 0.0f, 0.0f}},
            };
        case 3: // CONCERT_HALL
            return RoomGeometrySpec{
                16.0f, 14.0f, 8.0f, 2.0f,
                IPLMaterial{{0.10f, 0.12f, 0.18f}, 0.55f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.14f, 0.20f, 0.26f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.08f, 0.10f, 0.16f}, 0.55f, {0.0f, 0.0f, 0.0f}},
            };
        default: // OFF
            return RoomGeometrySpec{
                5.2f, 4.4f, 2.9f, 0.8f,
                IPLMaterial{{0.25f, 0.35f, 0.45f}, 0.45f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
            };
    }
}

inline float clampFinite(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return std::max(lo, std::min(hi, v));
}

inline IPLVector3 directionFromAngles(float azimuthDeg, float elevationDeg) {
    const float az = azimuthDeg * kPi / 180.0f;
    const float el = elevationDeg * kPi / 180.0f;
    const float h = std::cos(el);
    const float x = h * std::sin(az);
    const float y = std::sin(el);
    const float z = -h * std::cos(az);
    const float len = std::sqrt(x * x + y * y + z * z);
    if (!std::isfinite(len) || len < 1e-6f) return IPLVector3{0.0f, 0.0f, -1.0f};
    return IPLVector3{x / len, y / len, z / len};
}

inline float softLimitSample(float s) {
    if (!std::isfinite(s)) return 0.0f;
    const float absS = std::fabs(s);
    if (absS <= kSoftKneeThreshold) return s;
    const float headroom = kTargetPeak - kSoftKneeThreshold;
    const float excess = (absS - kSoftKneeThreshold) / headroom;
    const float limited = kSoftKneeThreshold + headroom * std::tanh(excess);
    return std::copysign(limited, s);
}

std::string fromJString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* raw = env->GetStringUTFChars(value, nullptr);
    if (!raw) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(value, raw);
    return out;
}

void steamLogCallback(IPLLogLevel level, const char* msg) {
    int prio = ANDROID_LOG_INFO;
    if (level == IPL_LOGLEVEL_WARNING) prio = ANDROID_LOG_WARN;
    if (level == IPL_LOGLEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    if (level == IPL_LOGLEVEL_DEBUG) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, kTag, "%s", msg ? msg : "");
}

struct SoundstageParams {
    bool enabled = true;
    float widthPercent = 100.0f;
    float elevationDeg = 0.0f;
    float azimuthDeg = 0.0f;
    float distanceM = 1.5f;
    int roomPreset = 1; // 0=OFF, 1=STUDIO, 2=LIVING_ROOM, 3=CONCERT_HALL
    float roomWet = 0.25f;
    bool preserveBass = true;
    int hoaOrder = 2; // 2 or 3
};

/**
 * Real-time & offline-consistent Steam Audio 4.8.1 soundstage session.
 * Designed around independent binaural objects + HOA physical room simulation so Phase 2
 * multi-stem objects can attach directly to the same acoustic room.
 */
class RealtimeSpatialSession {
public:
    RealtimeSpatialSession(int sampleRate, int frameSize, const std::string& sofaPath)
        : sampleRate_(std::max(8000, sampleRate)),
          frameSize_(std::max(128, frameSize)),
          sofaPath_(sofaPath) {}

    ~RealtimeSpatialSession() { destroy(); }

    bool init(std::string& errorOut) {
        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        ctxSettings.logCallback = steamLogCallback;
        if (iplContextCreate(&ctxSettings, &context_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không khởi tạo được Steam Audio context";
            return false;
        }

        audioSettings_.samplingRate = sampleRate_;
        audioSettings_.frameSize = frameSize_;

        if (!createHrtf(sofaPath_, errorOut)) {
            destroy();
            return false;
        }

        IPLBinauralEffectSettings binSettings{};
        binSettings.hrtf = hrtf_;
        if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &leftBinaural_) != IPL_STATUS_SUCCESS ||
            iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &rightBinaural_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLBinauralEffect";
            destroy();
            return false;
        }

        // Max HOA order = 3 (16 channels), max IR duration = 2.0s.
        const int maxOrder = 3;
        const int maxHoaChannels = (maxOrder + 1) * (maxOrder + 1);
        const int maxIrSize = static_cast<int>(std::ceil(2.0f * static_cast<float>(sampleRate_)));

        IPLReflectionEffectSettings reflSettings{};
        reflSettings.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        reflSettings.irSize = maxIrSize;
        reflSettings.numChannels = maxHoaChannels;
        if (iplReflectionEffectCreate(context_, &audioSettings_, &reflSettings, &reflectionEffect_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLReflectionEffect (Hybrid HOA)";
            destroy();
            return false;
        }

        IPLAmbisonicsBinauralEffectSettings ambiSettings{};
        ambiSettings.hrtf = hrtf_;
        ambiSettings.maxOrder = maxOrder;
        if (iplAmbisonicsBinauralEffectCreate(context_, &audioSettings_, &ambiSettings, &ambiBinaural_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLAmbisonicsBinauralEffect";
            destroy();
            return false;
        }

        if (iplAudioBufferAllocate(context_, 1, frameSize_, &leftMonoIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 1, frameSize_, &rightMonoIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 1, frameSize_, &roomMonoIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &leftBinauralOut_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &rightBinauralOut_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaChannels, frameSize_, &hoaBuffer_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &roomBinauralOut_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không cấp phát được bộ đệm âm thanh Steam Audio";
            destroy();
            return false;
        }
        buffersAllocated_ = true;

        // Create physical 3D scene & simulator for ray-traced HOA room reflections.
        IPLSceneSettings sceneSettings{};
        sceneSettings.type = IPL_SCENETYPE_DEFAULT;
        if (iplSceneCreate(context_, &sceneSettings, &scene_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLScene";
            destroy();
            return false;
        }

        IPLSimulationSettings simSettings{};
        simSettings.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        simSettings.sceneType = IPL_SCENETYPE_DEFAULT;
        simSettings.reflectionType = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        simSettings.maxNumOcclusionSamples = 1;
        simSettings.maxNumRays = 2048;
        simSettings.numDiffuseSamples = 32;
        simSettings.maxDuration = 2.0f;
        simSettings.maxOrder = maxOrder;
        simSettings.maxNumSources = 4;
        simSettings.numThreads = 2;
        simSettings.rayBatchSize = 1;
        simSettings.samplingRate = sampleRate_;
        simSettings.frameSize = frameSize_;
        if (iplSimulatorCreate(context_, &simSettings, &simulator_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLSimulator";
            destroy();
            return false;
        }

        IPLSourceSettings srcSettings{};
        srcSettings.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        if (iplSourceCreate(simulator_, &srcSettings, &roomSource_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLSource";
            destroy();
            return false;
        }
        iplSourceAdd(roomSource_, simulator_);

        crossoverL_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        crossoverR_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);

        rebuildRoomMeshAndSimulate(params_);
        initialized_ = true;
        return true;
    }

    void updateParams(const SoundstageParams& next) {
        std::lock_guard<std::mutex> lock(mutex_);
        const bool roomChanged =
            next.roomPreset != params_.roomPreset ||
            next.hoaOrder != params_.hoaOrder ||
            std::fabs(next.distanceM - params_.distanceM) > 0.08f ||
            std::fabs(next.azimuthDeg - params_.azimuthDeg) > 2.0f ||
            std::fabs(next.elevationDeg - params_.elevationDeg) > 2.0f;
        params_ = next;
        if (initialized_ && roomChanged && params_.roomPreset > 0) {
            rebuildRoomMeshAndSimulate(params_);
        }
    }

    void reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        crossoverL_.reset();
        crossoverR_.reset();
        if (leftBinaural_) iplBinauralEffectReset(leftBinaural_);
        if (rightBinaural_) iplBinauralEffectReset(rightBinaural_);
        if (reflectionEffect_) iplReflectionEffectReset(reflectionEffect_);
        if (ambiBinaural_) iplAmbisonicsBinauralEffectReset(ambiBinaural_);
        wetMixEnvelope_ = params_.enabled ? 1.0f : 0.0f;
    }

    void processInterleaved(const float* input, float* output, int numFrames) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!initialized_ || numFrames <= 0) {
            if (input && output && numFrames > 0) {
                std::copy(input, input + static_cast<size_t>(numFrames) * 2u, output);
            }
            return;
        }

        int offset = 0;
        while (offset < numFrames) {
            const int chunk = std::min(frameSize_, numFrames - offset);
            processBlockLocked(
                input + static_cast<size_t>(offset) * 2u,
                output + static_cast<size_t>(offset) * 2u,
                chunk
            );
            offset += chunk;
        }
    }

    int sampleRate() const { return sampleRate_; }
    int frameSize() const { return frameSize_; }

private:
    bool createHrtf(const std::string& sofaPath, std::string& errorOut) {
        IPLHRTFSettings hrtfSettings{};
        hrtfSettings.volume = 1.0f;
        hrtfSettings.normType = IPL_HRTFNORMTYPE_NONE;
        if (!sofaPath.empty()) {
            hrtfSettings.type = IPL_HRTFTYPE_SOFA;
            hrtfSettings.sofaFileName = sofaPath.c_str();
            if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) == IPL_STATUS_SUCCESS) {
                return true;
            }
            __android_log_print(ANDROID_LOG_WARN, kTag, "SOFA load failed, falling back to built-in HRTF");
        }
        hrtfSettings.type = IPL_HRTFTYPE_DEFAULT;
        hrtfSettings.sofaFileName = nullptr;
        if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không khởi tạo được HRTF";
            return false;
        }
        return true;
    }

    void rebuildRoomMeshAndSimulate(const SoundstageParams& p) {
        if (!scene_ || !simulator_ || !roomSource_) return;
        const RoomGeometrySpec spec = roomPresetSpec(p.roomPreset);

        if (roomMesh_) {
            iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
            roomMesh_ = nullptr;
        }

        const float hx = spec.widthM * 0.5f;
        const float hz = spec.lengthM * 0.5f;
        const float floorY = -1.35f; // listener ear height ~1.35 m above floor
        const float ceilY = floorY + spec.heightM;

        IPLVector3 vertices[8] = {
            {-hx, floorY, -hz}, {hx, floorY, -hz}, {hx, floorY, hz}, {-hx, floorY, hz},
            {-hx, ceilY,  -hz}, {hx, ceilY,  -hz}, {hx, ceilY,  hz}, {-hx, ceilY,  hz},
        };
        IPLTriangle triangles[12] = {
            // Floor (material 1)
            {{0, 1, 2}}, {{0, 2, 3}},
            // Ceiling (material 2)
            {{4, 6, 5}}, {{4, 7, 6}},
            // Front wall -Z (material 0)
            {{0, 5, 1}}, {{0, 4, 5}},
            // Back wall +Z (material 0)
            {{2, 7, 3}}, {{2, 6, 7}},
            // Left wall -X (material 0)
            {{3, 4, 0}}, {{3, 7, 4}},
            // Right wall +X (material 0)
            {{1, 6, 2}}, {{1, 5, 6}},
        };
        IPLint32 materialIndices[12] = {1, 1, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0};
        IPLMaterial materials[3] = {spec.wallMaterial, spec.floorMaterial, spec.ceilingMaterial};

        IPLStaticMeshSettings meshSettings{};
        meshSettings.numVertices = 8;
        meshSettings.numTriangles = 12;
        meshSettings.numMaterials = 3;
        meshSettings.vertices = vertices;
        meshSettings.triangles = triangles;
        meshSettings.materialIndices = materialIndices;
        meshSettings.materials = materials;

        if (iplStaticMeshCreate(scene_, &meshSettings, &roomMesh_) != IPL_STATUS_SUCCESS) {
            hasValidRoomIr_ = false;
            return;
        }
        iplStaticMeshAdd(roomMesh_, scene_);
        iplSceneCommit(scene_);
        iplSimulatorSetScene(simulator_, scene_);

        const int clampedOrder = std::max(1, std::min(3, p.hoaOrder));
        IPLSimulationSharedInputs shared{};
        shared.listener.right = IPLVector3{1.0f, 0.0f, 0.0f};
        shared.listener.up = IPLVector3{0.0f, 1.0f, 0.0f};
        shared.listener.ahead = IPLVector3{0.0f, 0.0f, -1.0f};
        shared.listener.origin = IPLVector3{0.0f, 0.0f, 0.0f};
        shared.numRays = clampedOrder >= 3 ? 2048 : 1024;
        shared.numBounces = 8;
        shared.duration = spec.irDurationSec;
        shared.order = clampedOrder;
        shared.irradianceMinDistance = 1.0f;
        iplSimulatorSetSharedInputs(simulator_, IPL_SIMULATIONFLAGS_REFLECTIONS, &shared);

        const IPLVector3 centerDir = directionFromAngles(p.azimuthDeg, p.elevationDeg);
        const float clampedDist = std::min(p.distanceM, std::min(hx, hz) * 0.85f);
        IPLSimulationInputs srcInputs{};
        srcInputs.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        srcInputs.source.right = IPLVector3{1.0f, 0.0f, 0.0f};
        srcInputs.source.up = IPLVector3{0.0f, 1.0f, 0.0f};
        srcInputs.source.ahead = IPLVector3{0.0f, 0.0f, 1.0f};
        srcInputs.source.origin = IPLVector3{
            centerDir.x * clampedDist,
            std::max(floorY + 0.2f, std::min(ceilY - 0.2f, centerDir.y * clampedDist)),
            centerDir.z * clampedDist,
        };
        srcInputs.reverbScale[0] = 1.0f;
        srcInputs.reverbScale[1] = 1.0f;
        srcInputs.reverbScale[2] = 0.88f; // Gentle high-band damping to keep room natural without hiss
        srcInputs.hybridReverbTransitionTime = 0.5f;
        srcInputs.hybridReverbOverlapPercent = 0.25f;
        srcInputs.baked = IPL_FALSE;

        iplSourceSetInputs(roomSource_, IPL_SIMULATIONFLAGS_REFLECTIONS, &srcInputs);
        iplSimulatorCommit(simulator_);
        iplSimulatorRunReflections(simulator_);

        IPLSimulationOutputs outputs{};
        iplSourceGetOutputs(roomSource_, IPL_SIMULATIONFLAGS_REFLECTIONS, &outputs);
        lastReflectionParams_ = outputs.reflections;
        lastReflectionParams_.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        lastReflectionParams_.numChannels = (clampedOrder + 1) * (clampedOrder + 1);
        lastHoaOrder_ = clampedOrder;
        hasValidRoomIr_ = true;
    }

    void processBlockLocked(const float* inInterleaved, float* outInterleaved, int count) {
        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));

        // 1. Prepare dry/bass-managed inputs (zero-pad tail if partial block).
        std::vector<float> bassL(static_cast<size_t>(count), 0.0f);
        std::vector<float> bassR(static_cast<size_t>(count), 0.0f);

        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float sideGain = widthNorm;
        const float distAtten = 1.0f / (1.0f + 0.12f * std::max(0.0f, params_.distanceM - 1.2f));

        for (int i = 0; i < frameSize_; ++i) {
            if (i < count) {
                const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                float procL = rawL;
                float procR = rawR;
                if (params_.preserveBass) {
                    crossoverL_.split(rawL, bassL[static_cast<size_t>(i)], procL);
                    crossoverR_.split(rawR, bassR[static_cast<size_t>(i)], procR);
                }
                const float mid = 0.5f * (procL + procR);
                const float side = 0.5f * (procL - procR) * sideGain;
                const float wideL = (mid + side) * distAtten;
                const float wideR = (mid - side) * distAtten;
                leftMonoIn_.data[0][i] = wideL;
                rightMonoIn_.data[0][i] = wideR;
                roomMonoIn_.data[0][i] = 0.5f * (wideL + wideR);
            } else {
                leftMonoIn_.data[0][i] = 0.0f;
                rightMonoIn_.data[0][i] = 0.0f;
                roomMonoIn_.data[0][i] = 0.0f;
            }
        }

        // 2. Dual virtual speaker binaural directions based on width, azimuth & elevation.
        const float halfAngleDeg = 35.0f * widthNorm; // 0° at 0%, ±35° at 100%, ±52.5° at 150%
        IPLBinauralEffectParams leftParams{};
        leftParams.direction = directionFromAngles(params_.azimuthDeg - halfAngleDeg, params_.elevationDeg);
        leftParams.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        leftParams.spatialBlend = 1.0f;
        leftParams.hrtf = hrtf_;
        leftParams.peakDelays = nullptr;

        IPLBinauralEffectParams rightParams = leftParams;
        rightParams.direction = directionFromAngles(params_.azimuthDeg + halfAngleDeg, params_.elevationDeg);

        iplBinauralEffectApply(leftBinaural_, &leftParams, &leftMonoIn_, &leftBinauralOut_);
        iplBinauralEffectApply(rightBinaural_, &rightParams, &rightMonoIn_, &rightBinauralOut_);

        // 3. Physical 3D room early reflections + HOA binaural decode.
        const bool applyRoom = params_.roomPreset > 0 && params_.roomWet > 0.001f && hasValidRoomIr_;
        if (applyRoom) {
            iplReflectionEffectApply(reflectionEffect_, &lastReflectionParams_, &roomMonoIn_, &hoaBuffer_, nullptr);
            IPLAmbisonicsBinauralEffectParams ambiParams{};
            ambiParams.hrtf = hrtf_;
            ambiParams.order = lastHoaOrder_;
            iplAmbisonicsBinauralEffectApply(ambiBinaural_, &ambiParams, &hoaBuffer_, &roomBinauralOut_);
        }

        // 4. Recombine direct binaural + HOA room + preserved bass + click-free A/B bypass.
        const float wetRoomGain = applyRoom ? clampFinite(params_.roomWet, 0.0f, 1.0f, 0.25f) * 0.85f : 0.0f;
        const float directScale = 0.72f; // Compensate dual-object HRTF summing energy

        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) {
                wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            } else if (wetMixEnvelope_ > targetWet) {
                wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
            }

            const float dryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float dryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;

            float spL = directScale * (leftBinauralOut_.data[0][i] + rightBinauralOut_.data[0][i]);
            float spR = directScale * (leftBinauralOut_.data[1][i] + rightBinauralOut_.data[1][i]);
            if (applyRoom) {
                spL += wetRoomGain * roomBinauralOut_.data[0][i];
                spR += wetRoomGain * roomBinauralOut_.data[1][i];
            }
            if (params_.preserveBass) {
                spL += bassL[static_cast<size_t>(i)];
                spR += bassR[static_cast<size_t>(i)];
            }

            const float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
            const float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
            outInterleaved[i * 2] = softLimitSample(outL);
            outInterleaved[i * 2 + 1] = softLimitSample(outR);
        }
    }

    void destroy() {
        std::lock_guard<std::mutex> lock(mutex_);
        initialized_ = false;
        hasValidRoomIr_ = false;
        if (buffersAllocated_ && context_) {
            iplAudioBufferFree(context_, &leftMonoIn_);
            iplAudioBufferFree(context_, &rightMonoIn_);
            iplAudioBufferFree(context_, &roomMonoIn_);
            iplAudioBufferFree(context_, &leftBinauralOut_);
            iplAudioBufferFree(context_, &rightBinauralOut_);
            iplAudioBufferFree(context_, &hoaBuffer_);
            iplAudioBufferFree(context_, &roomBinauralOut_);
            buffersAllocated_ = false;
        }
        if (roomSource_) {
            if (simulator_) iplSourceRemove(roomSource_, simulator_);
            iplSourceRelease(&roomSource_);
        }
        if (simulator_) iplSimulatorRelease(&simulator_);
        if (roomMesh_) {
            if (scene_) iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
        }
        if (scene_) iplSceneRelease(&scene_);
        if (ambiBinaural_) iplAmbisonicsBinauralEffectRelease(&ambiBinaural_);
        if (reflectionEffect_) iplReflectionEffectRelease(&reflectionEffect_);
        if (rightBinaural_) iplBinauralEffectRelease(&rightBinaural_);
        if (leftBinaural_) iplBinauralEffectRelease(&leftBinaural_);
        if (hrtf_) iplHRTFRelease(&hrtf_);
        if (context_) iplContextRelease(&context_);
    }

    int sampleRate_;
    int frameSize_;
    std::string sofaPath_;
    std::mutex mutex_;
    bool initialized_ = false;
    bool buffersAllocated_ = false;
    bool hasValidRoomIr_ = false;
    int lastHoaOrder_ = 2;
    float wetMixEnvelope_ = 1.0f;

    SoundstageParams params_{};
    LR4Crossover crossoverL_{};
    LR4Crossover crossoverR_{};

    IPLContext context_ = nullptr;
    IPLAudioSettings audioSettings_{};
    IPLHRTF hrtf_ = nullptr;
    IPLBinauralEffect leftBinaural_ = nullptr;
    IPLBinauralEffect rightBinaural_ = nullptr;
    IPLReflectionEffect reflectionEffect_ = nullptr;
    IPLAmbisonicsBinauralEffect ambiBinaural_ = nullptr;
    IPLScene scene_ = nullptr;
    IPLStaticMesh roomMesh_ = nullptr;
    IPLSimulator simulator_ = nullptr;
    IPLSource roomSource_ = nullptr;
    IPLReflectionEffectParams lastReflectionParams_{};

    IPLAudioBuffer leftMonoIn_{};
    IPLAudioBuffer rightMonoIn_{};
    IPLAudioBuffer roomMonoIn_{};
    IPLAudioBuffer leftBinauralOut_{};
    IPLAudioBuffer rightBinauralOut_{};
    IPLAudioBuffer hoaBuffer_{};
    IPLAudioBuffer roomBinauralOut_{};
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeCreateSession(
    JNIEnv* env,
    jobject,
    jint sampleRate,
    jint frameSize,
    jstring sofaPathJ
) {
    const std::string sofaPath = fromJString(env, sofaPathJ);
    auto* session = new RealtimeSpatialSession(sampleRate, frameSize, sofaPath);
    std::string error;
    if (!session->init(error)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "init failed: %s", error.c_str());
        delete session;
        return 0L;
    }
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateParams(
    JNIEnv*,
    jobject,
    jlong handle,
    jboolean enabled,
    jfloat widthPercent,
    jfloat elevationDeg,
    jfloat azimuthDeg,
    jfloat distanceM,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jint hoaOrder
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    SoundstageParams next{};
    next.enabled = (enabled == JNI_TRUE);
    next.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    next.elevationDeg = clampFinite(elevationDeg, -45.0f, 45.0f, 0.0f);
    next.azimuthDeg = clampFinite(azimuthDeg, -90.0f, 90.0f, 0.0f);
    next.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    next.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    next.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    next.preserveBass = (preserveBass == JNI_TRUE);
    next.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    session->updateParams(next);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeProcessInterleaved(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloatArray inputArray,
    jfloatArray outputArray,
    jint numFrames
) {
    if (handle == 0L || !inputArray || !outputArray || numFrames <= 0) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    jfloat* inPtr = env->GetFloatArrayElements(inputArray, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outputArray, nullptr);
    if (inPtr && outPtr) {
        session->processInterleaved(inPtr, outPtr, numFrames);
    }
    if (inPtr) env->ReleaseFloatArrayElements(inputArray, inPtr, JNI_ABORT);
    if (outPtr) env->ReleaseFloatArrayElements(outputArray, outPtr, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeResetSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return;
    reinterpret_cast<RealtimeSpatialSession*>(handle)->reset();
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeDestroySession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return;
    delete reinterpret_cast<RealtimeSpatialSession*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeRenderFile(
    JNIEnv* env,
    jobject,
    jstring inputPathJ,
    jstring outputPathJ,
    jstring sofaPathJ,
    jint sampleRate,
    jint frameSize,
    jboolean enabled,
    jfloat widthPercent,
    jfloat elevationDeg,
    jfloat azimuthDeg,
    jfloat distanceM,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jint hoaOrder
) {
    const std::string inputPath = fromJString(env, inputPathJ);
    const std::string outputPath = fromJString(env, outputPathJ);
    const std::string sofaPath = fromJString(env, sofaPathJ);

    RealtimeSpatialSession session(sampleRate, frameSize, sofaPath);
    std::string error;
    if (!session.init(error)) return JNI_FALSE;

    SoundstageParams params{};
    params.enabled = (enabled == JNI_TRUE);
    params.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    params.elevationDeg = clampFinite(elevationDeg, -45.0f, 45.0f, 0.0f);
    params.azimuthDeg = clampFinite(azimuthDeg, -90.0f, 90.0f, 0.0f);
    params.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    params.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    params.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    params.preserveBass = (preserveBass == JNI_TRUE);
    params.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    session.updateParams(params);
    session.reset();

    std::ifstream inFile(inputPath, std::ios::binary);
    std::ofstream outFile(outputPath, std::ios::binary | std::ios::trunc);
    if (!inFile || !outFile) return JNI_FALSE;

    const int blockFrames = session.frameSize();
    std::vector<float> inBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);
    std::vector<float> outBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);

    while (inFile.good()) {
        inFile.read(
            reinterpret_cast<char*>(inBuf.data()),
            static_cast<std::streamsize>(inBuf.size() * sizeof(float))
        );
        const std::streamsize bytesRead = inFile.gcount();
        const int framesRead = static_cast<int>(bytesRead / static_cast<std::streamsize>(2 * sizeof(float)));
        if (framesRead <= 0) break;
        session.processInterleaved(inBuf.data(), outBuf.data(), framesRead);
        outFile.write(
            reinterpret_cast<const char*>(outBuf.data()),
            static_cast<std::streamsize>(framesRead * 2 * sizeof(float))
        );
        if (!outFile) return JNI_FALSE;
    }

    outFile.flush();
    return outFile.good() ? JNI_TRUE : JNI_FALSE;
}
