#include <jni.h>
#include <android/log.h>
#include <phonon.h>

#include "headphone_eq.h"

#include <algorithm>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kTargetPeak = 0.89125094f;
constexpr float kSoftKneeThreshold = 0.80f;
constexpr float kBassCrossoverHz = 120.0f;
constexpr int kMaxObjects = 4;
constexpr const char* kTag = "MediaToolMultiSpatial";

struct MultiBiquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() { z1 = 0.0f; z2 = 0.0f; }

    void configureLp(float sr, float fc) {
        const float w0 = 2.0f * kPi * fc / sr;
        const float c = std::cos(w0);
        const float a = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + a;
        b0 = ((1.0f - c) * 0.5f) / a0;
        b1 = (1.0f - c) / a0;
        b2 = ((1.0f - c) * 0.5f) / a0;
        a1 = (-2.0f * c) / a0;
        a2 = (1.0f - a) / a0;
    }

    void configureHp(float sr, float fc) {
        const float w0 = 2.0f * kPi * fc / sr;
        const float c = std::cos(w0);
        const float a = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + a;
        b0 = ((1.0f + c) * 0.5f) / a0;
        b1 = -(1.0f + c) / a0;
        b2 = ((1.0f + c) * 0.5f) / a0;
        a1 = (-2.0f * c) / a0;
        a2 = (1.0f - a) / a0;
    }

    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

struct MultiLR4 {
    MultiBiquad lp1, lp2, hp1, hp2;
    void configure(float sr, float fc) {
        lp1.configureLp(sr, fc); lp2.configureLp(sr, fc);
        hp1.configureHp(sr, fc); hp2.configureHp(sr, fc);
    }
    void reset() { lp1.reset(); lp2.reset(); hp1.reset(); hp2.reset(); }
    inline void split(float x, float& lo, float& hi) {
        lo = lp2.process(lp1.process(x));
        hi = hp2.process(hp1.process(x));
    }
};

struct MultiRoomSpec {
    float frontWidthM;
    float rearWidthM;
    float lengthM;
    float frontHeightM;
    float rearHeightM;
    float irDurationSec;
    IPLMaterial wallMaterial;
    IPLMaterial floorMaterial;
    IPLMaterial ceilingMaterial;
};

MultiRoomSpec multiRoomSpec(int preset) {
    switch (preset) {
        case 1:
            return MultiRoomSpec{
                4.6f, 5.8f, 4.8f, 2.7f, 3.2f, 0.9f,
                IPLMaterial{{0.24f, 0.36f, 0.50f}, 0.55f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.20f, 0.45f, 0.65f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.32f, 0.52f, 0.68f}, 0.60f, {0.0f, 0.0f, 0.0f}},
            };
        case 2:
            return MultiRoomSpec{
                6.8f, 7.6f, 5.8f, 3.0f, 3.25f, 1.3f,
                IPLMaterial{{0.14f, 0.22f, 0.30f}, 0.45f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.18f, 0.38f, 0.55f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.12f, 0.18f, 0.24f}, 0.38f, {0.0f, 0.0f, 0.0f}},
            };
        case 3:
            return MultiRoomSpec{
                14.5f, 18.0f, 15.0f, 7.2f, 8.8f, 2.0f,
                IPLMaterial{{0.10f, 0.12f, 0.18f}, 0.60f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.14f, 0.20f, 0.26f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.08f, 0.10f, 0.16f}, 0.60f, {0.0f, 0.0f, 0.0f}},
            };
        default:
            return MultiRoomSpec{
                4.6f, 5.8f, 4.8f, 2.7f, 3.2f, 0.8f,
                IPLMaterial{{0.25f, 0.35f, 0.45f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
            };
    }
}

inline float clampF(float v, float lo, float hi, float fb) {
    if (!std::isfinite(v)) return fb;
    return std::max(lo, std::min(hi, v));
}

inline IPLVector3 dirFromAngles(float azDeg, float elDeg) {
    const float az = azDeg * kPi / 180.0f;
    const float el = elDeg * kPi / 180.0f;
    const float h = std::cos(el);
    const float x = h * std::sin(az);
    const float y = std::sin(el);
    const float z = -h * std::cos(az);
    const float len = std::sqrt(x * x + y * y + z * z);
    if (!std::isfinite(len) || len < 1e-6f) return IPLVector3{0.0f, 0.0f, -1.0f};
    return IPLVector3{x / len, y / len, z / len};
}

inline float softLimit(float s) {
    if (!std::isfinite(s)) return 0.0f;
    const float a = std::fabs(s);
    if (a <= kSoftKneeThreshold) return s;
    const float hr = kTargetPeak - kSoftKneeThreshold;
    const float lim = kSoftKneeThreshold + hr * std::tanh((a - kSoftKneeThreshold) / hr);
    return std::copysign(lim, s);
}

std::string jstrToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* raw = env->GetStringUTFChars(s, nullptr);
    if (!raw) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(s, raw);
    return out;
}

void multiLogCb(IPLLogLevel level, const char* msg) {
    int p = ANDROID_LOG_INFO;
    if (level == IPL_LOGLEVEL_WARNING) p = ANDROID_LOG_WARN;
    if (level == IPL_LOGLEVEL_ERROR) p = ANDROID_LOG_ERROR;
    __android_log_print(p, kTag, "%s", msg ? msg : "");
}

struct ObjectPoseParams {
    float widthPercent = 100.0f;
    float elevationDeg = 0.0f;
    float azimuthDeg = 0.0f;
    float distanceM = 1.5f;
    float gainDb = 0.0f;
    bool muted = false;
    bool solo = false;
};

struct MultiGlobalParams {
    bool enabled = true;
    int roomPreset = 1;
    float roomWet = 0.25f;
    bool preserveBass = true;
    int hoaOrder = 2;
};

struct MultiSimSnapshot {
    MultiGlobalParams global{};
    ObjectPoseParams objects[kMaxObjects]{};
};

/**
 * Sample-accurate multi-object 3D spatial engine (2 or 4 stems) inside one shared splayed-wall
 * physical HOA room, with independent per-layer binaural speakers, 120 Hz bass management, and
 * 10-band AutoEQ headphone compensation.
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
          asyncSim_(asyncSim) {}

    ~MultiObjectSpatialSession() { destroy(); }

    bool init(std::string& errorOut) {
        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        ctxSettings.logCallback = multiLogCb;
        ctxSettings.simdLevel = IPL_SIMDLEVEL_NEON;
        if (iplContextCreate(&ctxSettings, &context_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không khởi tạo được Steam Audio context";
            return false;
        }

        audioSettings_.samplingRate = sampleRate_;
        audioSettings_.frameSize = frameSize_;

        IPLHRTFSettings hrtfSettings{};
        hrtfSettings.volume = 1.0f;
        hrtfSettings.normType = IPL_HRTFNORMTYPE_RMS;
        bool hrtfOk = false;
        if (!sofaPath_.empty()) {
            hrtfSettings.type = IPL_HRTFTYPE_SOFA;
            hrtfSettings.sofaFileName = sofaPath_.c_str();
            hrtfOk = (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) == IPL_STATUS_SUCCESS);
        }
        if (!hrtfOk) {
            hrtfSettings.type = IPL_HRTFTYPE_DEFAULT;
            hrtfSettings.sofaFileName = nullptr;
            if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) != IPL_STATUS_SUCCESS) {
                errorOut = "Không tạo được HRTF";
                destroy();
                return false;
            }
        }

        const int maxOrder = 3;
        const int maxHoaCh = (maxOrder + 1) * (maxOrder + 1);
        const int maxIrSize = static_cast<int>(std::ceil(2.0f * static_cast<float>(sampleRate_)));

        IPLBinauralEffectSettings binSettings{};
        binSettings.hrtf = hrtf_;
        IPLReflectionEffectSettings reflSettings{};
        reflSettings.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        reflSettings.irSize = maxIrSize;
        reflSettings.numChannels = maxHoaCh;

        for (int obj = 0; obj < numObjects_; ++obj) {
            if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &binL_[obj]) != IPL_STATUS_SUCCESS ||
                iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &binR_[obj]) != IPL_STATUS_SUCCESS) {
                errorOut = "Không tạo được effect cho đối tượng 3D";
                destroy();
                return false;
            }
            crossL_[obj].configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
            crossR_[obj].configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        }

        if (iplAudioBufferAllocate(context_, 1, frameSize_, &tmpMonoL_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 1, frameSize_, &tmpMonoR_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 1, frameSize_, &tmpRoomIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &tmpBinOutL_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &tmpBinOutR_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaCh, frameSize_, &tmpHoa_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaCh, frameSize_, &hoaSum_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &roomOut_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không cấp phát được bộ đệm đa đối tượng";
            destroy();
            return false;
        }
        buffersAllocated_ = true;

        roomSimAvailable_ = initMultiRoomSim(maxOrder, reflSettings);
        if (!roomSimAvailable_) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Multi-object HOA room unavailable; continuing with direct binaural");
        }

        sumDryL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumDryR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumSpL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        sumSpR_.assign(static_cast<size_t>(frameSize_), 0.0f);

        if (roomSimAvailable_) {
            MultiSimSnapshot snap{};
            snap.global = global_;
            for (int i = 0; i < numObjects_; ++i) snap.objects[i] = objects_[i];
            runSimulationAndSwap(snap);
            if (asyncSim_) {
                simThread_ = std::thread(&MultiObjectSpatialSession::simLoop, this);
            }
        }

        initialized_ = true;
        return true;
    }

    void updateGlobal(const MultiGlobalParams& next) {
        MultiSimSnapshot snap{};
        bool changed = false;
        {
            std::lock_guard<std::mutex> lock(audioMutex_);
            changed = next.roomPreset != global_.roomPreset || next.hoaOrder != global_.hoaOrder;
            global_ = next;
            snap.global = global_;
            for (int i = 0; i < numObjects_; ++i) snap.objects[i] = objects_[i];
        }
        if (initialized_ && roomSimAvailable_ && changed && next.roomPreset > 0) scheduleSim(snap);
    }

    void updateObject(int index, const ObjectPoseParams& next) {
        if (index < 0 || index >= numObjects_) return;
        MultiSimSnapshot snap{};
        bool changed = false;
        {
            std::lock_guard<std::mutex> lock(audioMutex_);
            const auto& prev = objects_[index];
            changed =
                std::fabs(next.azimuthDeg - prev.azimuthDeg) > 2.0f ||
                std::fabs(next.elevationDeg - prev.elevationDeg) > 2.0f ||
                std::fabs(next.distanceM - prev.distanceM) > 0.08f;
            objects_[index] = next;
            snap.global = global_;
            for (int i = 0; i < numObjects_; ++i) snap.objects[i] = objects_[i];
        }
        if (initialized_ && changed && snap.global.roomPreset > 0) scheduleSim(snap);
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
            airL_[obj] = 0.0f;
            airR_[obj] = 0.0f;
            if (binL_[obj]) iplBinauralEffectReset(binL_[obj]);
            if (binR_[obj]) iplBinauralEffectReset(binR_[obj]);
            if (refl_[obj]) iplReflectionEffectReset(refl_[obj]);
        }
        if (ambiBinaural_) iplAmbisonicsBinauralEffectReset(ambiBinaural_);
        headphoneEq_.reset();
        wetMixEnvelope_ = global_.enabled ? 1.0f : 0.0f;
        bool anySolo = false;
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (objects_[obj].solo) { anySolo = true; break; }
        }
        for (int obj = 0; obj < numObjects_; ++obj) {
            const auto& op = objects_[obj];
            const bool audible = anySolo ? op.solo : !op.muted;
            smoothedGain_[obj] = audible ? std::pow(10.0f, clampF(op.gainDb, -24.0f, 12.0f, 0.0f) / 20.0f) : 0.0f;
        }
    }

    // objectInputsFlat layout: [obj0: numFrames*2 floats, obj1: numFrames*2 floats, ...]
    void processMultiInterleaved(const float* objectInputsFlat, float* outputInterleaved, int numFrames) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || numFrames <= 0) return;
        int offset = 0;
        while (offset < numFrames) {
            const int chunk = std::min(frameSize_, numFrames - offset);
            processBlockLocked(objectInputsFlat, numFrames, offset, outputInterleaved + static_cast<size_t>(offset) * 2u, chunk);
            offset += chunk;
        }
    }

    int sampleRate() const { return sampleRate_; }
    int frameSize() const { return frameSize_; }
    bool hasTail() const { return global_.roomPreset > 0; }

private:
    bool initMultiRoomSim(int maxOrder, IPLReflectionEffectSettings reflSettings) {
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (iplReflectionEffectCreate(context_, &audioSettings_, &reflSettings, &refl_[obj]) != IPL_STATUS_SUCCESS) {
                return false;
            }
        }
        IPLAmbisonicsBinauralEffectSettings ambiSettings{};
        ambiSettings.hrtf = hrtf_;
        ambiSettings.maxOrder = maxOrder;
        if (iplAmbisonicsBinauralEffectCreate(context_, &audioSettings_, &ambiSettings, &ambiBinaural_) != IPL_STATUS_SUCCESS) {
            return false;
        }
        IPLSceneSettings sceneSettings{};
        sceneSettings.type = IPL_SCENETYPE_DEFAULT;
        if (iplSceneCreate(context_, &sceneSettings, &scene_) != IPL_STATUS_SUCCESS) {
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
        simSettings.maxNumSources = kMaxObjects;
        simSettings.numThreads = 2;
        simSettings.rayBatchSize = 1;
        simSettings.samplingRate = sampleRate_;
        simSettings.frameSize = frameSize_;
        if (iplSimulatorCreate(context_, &simSettings, &simulator_) != IPL_STATUS_SUCCESS) {
            return false;
        }
        IPLSourceSettings srcSettings{};
        srcSettings.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (iplSourceCreate(simulator_, &srcSettings, &roomSources_[obj]) != IPL_STATUS_SUCCESS) {
                return false;
            }
            iplSourceAdd(roomSources_[obj], simulator_);
        }
        return true;
    }

    void scheduleSim(const MultiSimSnapshot& snap) {
        if (!roomSimAvailable_) return;
        if (asyncSim_) {
            {
                std::lock_guard<std::mutex> lock(simMutex_);
                pendingSim_ = snap;
                simDirty_ = true;
            }
            simCv_.notify_one();
        } else {
            runSimulationAndSwap(snap);
        }
    }

    void simLoop() {
        while (true) {
            MultiSimSnapshot snap{};
            {
                std::unique_lock<std::mutex> lock(simMutex_);
                simCv_.wait(lock, [this]() { return simStop_ || simDirty_; });
                if (simStop_) return;
                snap = pendingSim_;
                simDirty_ = false;
            }
            runSimulationAndSwap(snap);
        }
    }

    void runSimulationAndSwap(const MultiSimSnapshot& snap) {
        if (!scene_ || !simulator_) return;
        const MultiRoomSpec spec = multiRoomSpec(snap.global.roomPreset);

        if (roomMesh_) {
            iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
            roomMesh_ = nullptr;
        }

        const float hfx = spec.frontWidthM * 0.5f;
        const float hrx = spec.rearWidthM * 0.5f;
        const float hz = spec.lengthM * 0.5f;
        const float floorY = -1.35f;
        const float frontCeilY = floorY + spec.frontHeightM;
        const float rearCeilY = floorY + spec.rearHeightM;

        IPLVector3 vertices[8] = {
            {-hfx, floorY, -hz}, {hfx, floorY, -hz}, {hrx, floorY, hz}, {-hrx, floorY, hz},
            {-hfx, frontCeilY, -hz}, {hfx, frontCeilY, -hz}, {hrx, rearCeilY, hz}, {-hrx, rearCeilY, hz},
        };
        IPLTriangle triangles[12] = {
            {{0, 1, 2}}, {{0, 2, 3}},
            {{4, 6, 5}}, {{4, 7, 6}},
            {{0, 5, 1}}, {{0, 4, 5}},
            {{2, 7, 3}}, {{2, 6, 7}},
            {{3, 4, 0}}, {{3, 7, 4}},
            {{1, 6, 2}}, {{1, 5, 6}},
        };
        IPLint32 matIdx[12] = {1, 1, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0};
        IPLMaterial mats[3] = {spec.wallMaterial, spec.floorMaterial, spec.ceilingMaterial};

        IPLStaticMeshSettings meshSettings{};
        meshSettings.numVertices = 8;
        meshSettings.numTriangles = 12;
        meshSettings.numMaterials = 3;
        meshSettings.vertices = vertices;
        meshSettings.triangles = triangles;
        meshSettings.materialIndices = matIdx;
        meshSettings.materials = mats;

        if (iplStaticMeshCreate(scene_, &meshSettings, &roomMesh_) != IPL_STATUS_SUCCESS) {
            std::lock_guard<std::mutex> lock(audioMutex_);
            hasValidRoomIr_ = false;
            return;
        }
        iplStaticMeshAdd(roomMesh_, scene_);
        iplSceneCommit(scene_);
        iplSimulatorSetScene(simulator_, scene_);

        const int clampedOrder = std::max(1, std::min(3, snap.global.hoaOrder));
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

        const float maxDist = std::min(hfx, hz) * 0.85f;
        const float maxCeilY = std::min(frontCeilY, rearCeilY) - 0.2f;

        for (int obj = 0; obj < numObjects_; ++obj) {
            const auto& op = snap.objects[obj];
            const IPLVector3 dir = dirFromAngles(op.azimuthDeg, op.elevationDeg);
            const float dist = std::min(op.distanceM, maxDist);
            IPLSimulationInputs srcInputs{};
            srcInputs.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
            srcInputs.source.right = IPLVector3{1.0f, 0.0f, 0.0f};
            srcInputs.source.up = IPLVector3{0.0f, 1.0f, 0.0f};
            srcInputs.source.ahead = IPLVector3{0.0f, 0.0f, -1.0f};
            srcInputs.source.origin = IPLVector3{
                dir.x * dist,
                std::max(floorY + 0.2f, std::min(maxCeilY, dir.y * dist)),
                dir.z * dist,
            };
            srcInputs.reverbScale[0] = 1.0f;
            srcInputs.reverbScale[1] = 1.0f;
            srcInputs.reverbScale[2] = 0.88f;
            srcInputs.hybridReverbTransitionTime = 0.5f;
            srcInputs.hybridReverbOverlapPercent = 0.25f;
            srcInputs.baked = IPL_FALSE;
            iplSourceSetInputs(roomSources_[obj], IPL_SIMULATIONFLAGS_REFLECTIONS, &srcInputs);
        }

        iplSimulatorCommit(simulator_);
        iplSimulatorRunReflections(simulator_);

        const int hoaCh = (clampedOrder + 1) * (clampedOrder + 1);
        IPLReflectionEffectParams nextRefl[kMaxObjects]{};
        for (int obj = 0; obj < numObjects_; ++obj) {
            IPLSimulationOutputs out{};
            iplSourceGetOutputs(roomSources_[obj], IPL_SIMULATIONFLAGS_REFLECTIONS, &out);
            nextRefl[obj] = out.reflections;
            nextRefl[obj].type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
            nextRefl[obj].numChannels = hoaCh;
        }

        std::lock_guard<std::mutex> lock(audioMutex_);
        for (int obj = 0; obj < numObjects_; ++obj) lastReflParams_[obj] = nextRefl[obj];
        lastHoaOrder_ = clampedOrder;
        hasValidRoomIr_ = true;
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
        std::fill(sumSpL_.begin(), sumSpL_.begin() + count, 0.0f);
        std::fill(sumSpR_.begin(), sumSpR_.begin() + count, 0.0f);

        const bool applyRoom = roomSimAvailable_ && global_.roomPreset > 0 && global_.roomWet > 0.001f && hasValidRoomIr_;
        const int hoaCh = (lastHoaOrder_ + 1) * (lastHoaOrder_ + 1);
        if (applyRoom) {
            for (int c = 0; c < hoaCh; ++c) {
                std::fill(hoaSum_.data[c], hoaSum_.data[c] + frameSize_, 0.0f);
            }
        }

        bool anySolo = false;
        for (int obj = 0; obj < numObjects_; ++obj) {
            if (objects_[obj].solo) { anySolo = true; break; }
        }

        const float directScale = 0.85f;
        const float gainSmoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        for (int obj = 0; obj < numObjects_; ++obj) {
            const auto& op = objects_[obj];
            const bool audible = anySolo ? op.solo : !op.muted;
            const float targetGain = audible ? std::pow(10.0f, clampF(op.gainDb, -24.0f, 12.0f, 0.0f) / 20.0f) : 0.0f;
            const float widthNorm = clampF(op.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
            const float sideGain = widthNorm <= 1.0f ? widthNorm : (1.0f + (widthNorm - 1.0f) * 1.6f);
            const float distExcess = std::max(0.0f, clampF(op.distanceM, 0.5f, 4.0f, 1.5f) - 1.0f);
            const float distAtten = 1.0f / (1.0f + 0.28f * distExcess);
            const float airCutoffHz = std::max(4500.0f, 18000.0f - distExcess * 4500.0f);
            const float airAlpha = 1.0f - std::exp(-2.0f * kPi * airCutoffHz / static_cast<float>(sampleRate_));
            const float* srcBase = objectInputsFlat +
                (static_cast<size_t>(obj) * static_cast<size_t>(totalFramesPerObj) + static_cast<size_t>(frameOffset)) * 2u;

            for (int i = 0; i < frameSize_; ++i) {
                if (i < count) {
                    float curGain = smoothedGain_[obj];
                    if (curGain < targetGain) curGain = std::min(targetGain, curGain + gainSmoothStep);
                    else if (curGain > targetGain) curGain = std::max(targetGain, curGain - gainSmoothStep);
                    smoothedGain_[obj] = curGain;
                    const float rawL = (std::isfinite(srcBase[i * 2]) ? srcBase[i * 2] : 0.0f) * curGain;
                    const float rawR = (std::isfinite(srcBase[i * 2 + 1]) ? srcBase[i * 2 + 1] : 0.0f) * curGain;
                    sumDryL_[static_cast<size_t>(i)] += rawL;
                    sumDryR_[static_cast<size_t>(i)] += rawR;

                    float procL = rawL, procR = rawR;
                    if (global_.preserveBass) {
                        float bL = 0.0f, bR = 0.0f;
                        crossL_[obj].split(rawL, bL, procL);
                        crossR_[obj].split(rawR, bR, procR);
                        sumSpL_[static_cast<size_t>(i)] += bL;
                        sumSpR_[static_cast<size_t>(i)] += bR;
                    }
                    airL_[obj] += airAlpha * (procL - airL_[obj]);
                    airR_[obj] += airAlpha * (procR - airR_[obj]);
                    const float fL = distExcess > 0.05f ? airL_[obj] : procL;
                    const float fR = distExcess > 0.05f ? airR_[obj] : procR;
                    const float mid = 0.5f * (fL + fR);
                    const float side = 0.5f * (fL - fR) * sideGain;
                    tmpMonoL_.data[0][i] = (mid + side) * distAtten;
                    tmpMonoR_.data[0][i] = (mid - side) * distAtten;
                    tmpRoomIn_.data[0][i] = 0.70710678f * (fL + fR);
                } else {
                    tmpMonoL_.data[0][i] = 0.0f;
                    tmpMonoR_.data[0][i] = 0.0f;
                    tmpRoomIn_.data[0][i] = 0.0f;
                }
            }

            const float halfAngle = std::min(85.0f, 48.0f * widthNorm);
            IPLBinauralEffectParams pL{};
            pL.direction = dirFromAngles(op.azimuthDeg - halfAngle, op.elevationDeg);
            pL.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
            pL.spatialBlend = 1.0f;
            pL.hrtf = hrtf_;
            IPLBinauralEffectParams pR = pL;
            pR.direction = dirFromAngles(op.azimuthDeg + halfAngle, op.elevationDeg);

            iplBinauralEffectApply(binL_[obj], &pL, &tmpMonoL_, &tmpBinOutL_);
            iplBinauralEffectApply(binR_[obj], &pR, &tmpMonoR_, &tmpBinOutR_);

            for (int i = 0; i < count; ++i) {
                sumSpL_[static_cast<size_t>(i)] += directScale * (tmpBinOutL_.data[0][i] + tmpBinOutR_.data[0][i]);
                sumSpR_[static_cast<size_t>(i)] += directScale * (tmpBinOutL_.data[1][i] + tmpBinOutR_.data[1][i]);
            }

            if (applyRoom) {
                iplReflectionEffectApply(refl_[obj], &lastReflParams_[obj], &tmpRoomIn_, &tmpHoa_, nullptr);
                for (int c = 0; c < hoaCh; ++c) {
                    float* dst = hoaSum_.data[c];
                    const float* src = tmpHoa_.data[c];
                    for (int i = 0; i < frameSize_; ++i) dst[i] += src[i];
                }
            }
        }

        if (applyRoom) {
            IPLAmbisonicsBinauralEffectParams ambiParams{};
            ambiParams.hrtf = hrtf_;
            ambiParams.order = lastHoaOrder_;
            iplAmbisonicsBinauralEffectApply(ambiBinaural_, &ambiParams, &hoaSum_, &roomOut_);
        }

        const float wetRoomGain = applyRoom ? clampF(global_.roomWet, 0.0f, 1.0f, 0.25f) * 3.8f : 0.0f;
        const float targetWet = global_.enabled ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));

        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);

            float spL = sumSpL_[static_cast<size_t>(i)];
            float spR = sumSpR_[static_cast<size_t>(i)];
            if (applyRoom) {
                spL += wetRoomGain * roomOut_.data[0][i];
                spR += wetRoomGain * roomOut_.data[1][i];
            }
            float outL = sumDryL_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
            float outR = sumDryR_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
            headphoneEq_.processStereo(outL, outR);
            outInterleaved[i * 2] = softLimit(outL);
            outInterleaved[i * 2 + 1] = softLimit(outR);
        }
    }

    void destroy() {
        if (simThread_.joinable()) {
            {
                std::lock_guard<std::mutex> lock(simMutex_);
                simStop_ = true;
            }
            simCv_.notify_one();
            simThread_.join();
        }
        std::lock_guard<std::mutex> lock(audioMutex_);
        initialized_ = false;
        hasValidRoomIr_ = false;
        if (buffersAllocated_ && context_) {
            iplAudioBufferFree(context_, &tmpMonoL_);
            iplAudioBufferFree(context_, &tmpMonoR_);
            iplAudioBufferFree(context_, &tmpRoomIn_);
            iplAudioBufferFree(context_, &tmpBinOutL_);
            iplAudioBufferFree(context_, &tmpBinOutR_);
            iplAudioBufferFree(context_, &tmpHoa_);
            iplAudioBufferFree(context_, &hoaSum_);
            iplAudioBufferFree(context_, &roomOut_);
            buffersAllocated_ = false;
        }
        for (int obj = 0; obj < kMaxObjects; ++obj) {
            if (roomSources_[obj]) {
                if (simulator_) iplSourceRemove(roomSources_[obj], simulator_);
                iplSourceRelease(&roomSources_[obj]);
            }
            if (refl_[obj]) iplReflectionEffectRelease(&refl_[obj]);
            if (binR_[obj]) iplBinauralEffectRelease(&binR_[obj]);
            if (binL_[obj]) iplBinauralEffectRelease(&binL_[obj]);
        }
        if (simulator_) iplSimulatorRelease(&simulator_);
        if (roomMesh_) {
            if (scene_) iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
        }
        if (scene_) iplSceneRelease(&scene_);
        if (ambiBinaural_) iplAmbisonicsBinauralEffectRelease(&ambiBinaural_);
        if (hrtf_) iplHRTFRelease(&hrtf_);
        if (context_) iplContextRelease(&context_);
    }

    int sampleRate_;
    int frameSize_;
    int numObjects_;
    std::string sofaPath_;
    bool asyncSim_;

    std::mutex audioMutex_;
    std::mutex simMutex_;
    std::condition_variable simCv_;
    std::thread simThread_;
    bool simDirty_ = false;
    bool simStop_ = false;
    MultiSimSnapshot pendingSim_{};

    bool initialized_ = false;
    bool buffersAllocated_ = false;
    bool roomSimAvailable_ = false;
    bool hasValidRoomIr_ = false;
    float airL_[kMaxObjects]{};
    float airR_[kMaxObjects]{};
    int lastHoaOrder_ = 2;
    float wetMixEnvelope_ = 1.0f;
    float smoothedGain_[kMaxObjects] = {1.0f, 1.0f, 1.0f, 1.0f};

    MultiGlobalParams global_{};
    ObjectPoseParams objects_[kMaxObjects]{};
    MultiLR4 crossL_[kMaxObjects]{};
    MultiLR4 crossR_[kMaxObjects]{};
    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};

    std::vector<float> sumDryL_, sumDryR_, sumSpL_, sumSpR_;

    IPLContext context_ = nullptr;
    IPLAudioSettings audioSettings_{};
    IPLHRTF hrtf_ = nullptr;
    IPLBinauralEffect binL_[kMaxObjects]{};
    IPLBinauralEffect binR_[kMaxObjects]{};
    IPLReflectionEffect refl_[kMaxObjects]{};
    IPLAmbisonicsBinauralEffect ambiBinaural_ = nullptr;
    IPLScene scene_ = nullptr;
    IPLStaticMesh roomMesh_ = nullptr;
    IPLSimulator simulator_ = nullptr;
    IPLSource roomSources_[kMaxObjects]{};
    IPLReflectionEffectParams lastReflParams_[kMaxObjects]{};

    IPLAudioBuffer tmpMonoL_{}, tmpMonoR_{}, tmpRoomIn_{};
    IPLAudioBuffer tmpBinOutL_{}, tmpBinOutR_{};
    IPLAudioBuffer tmpHoa_{}, hoaSum_{}, roomOut_{};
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
    auto* session = new MultiObjectSpatialSession(sampleRate, frameSize, numObjects, jstrToStd(env, sofaPathJ), true);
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
    jint hoaOrder
) {
    if (handle == 0L) return;
    MultiGlobalParams p{};
    p.enabled = (enabled == JNI_TRUE);
    p.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    p.roomWet = clampF(roomWet, 0.0f, 1.0f, 0.25f);
    p.preserveBass = (preserveBass == JNI_TRUE);
    p.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    reinterpret_cast<MultiObjectSpatialSession*>(handle)->updateGlobal(p);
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
    jboolean solo
) {
    if (handle == 0L) return;
    ObjectPoseParams op{};
    op.widthPercent = clampF(widthPercent, 0.0f, 150.0f, 100.0f);
    op.elevationDeg = clampF(elevationDeg, -45.0f, 45.0f, 0.0f);
    op.azimuthDeg = clampF(azimuthDeg, -90.0f, 90.0f, 0.0f);
    op.distanceM = clampF(distanceM, 0.8f, 5.0f, 1.5f);
    op.gainDb = clampF(gainDb, -24.0f, 12.0f, 0.0f);
    op.muted = (muted == JNI_TRUE);
    op.solo = (solo == JNI_TRUE);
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
    const int count = typesJ ? std::min<int>(mediatool_spatial::kMaxEqBands, env->GetArrayLength(typesJ)) : 0;
    if (count <= 0 || !freqsJ || !gainsJ || !qsJ) {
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
    jfloat* inPtr = env->GetFloatArrayElements(objectInputsFlat, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outputArray, nullptr);
    if (inPtr && outPtr) {
        reinterpret_cast<MultiObjectSpatialSession*>(handle)->processMultiInterleaved(inPtr, outPtr, numFrames);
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
    jint hoaOrder,
    jfloatArray widthsJ,
    jfloatArray elevationsJ,
    jfloatArray azimuthsJ,
    jfloatArray distancesJ,
    jfloatArray gainsJ,
    jbooleanArray mutesJ,
    jbooleanArray solosJ,
    jfloat eqPreampDb,
    jintArray eqTypesJ,
    jfloatArray eqFreqsJ,
    jfloatArray eqGainsJ,
    jfloatArray eqQsJ,
    jboolean flushTail
) {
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

    MultiObjectSpatialSession session(sampleRate, frameSize, numObjects, jstrToStd(env, sofaPathJ), false);
    std::string err;
    if (!session.init(err)) return JNI_FALSE;

    MultiGlobalParams gp{};
    gp.enabled = (enabled == JNI_TRUE);
    gp.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    gp.roomWet = clampF(roomWet, 0.0f, 1.0f, 0.25f);
    gp.preserveBass = (preserveBass == JNI_TRUE);
    gp.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    session.updateGlobal(gp);

    jfloat* w = widthsJ ? env->GetFloatArrayElements(widthsJ, nullptr) : nullptr;
    jfloat* el = elevationsJ ? env->GetFloatArrayElements(elevationsJ, nullptr) : nullptr;
    jfloat* az = azimuthsJ ? env->GetFloatArrayElements(azimuthsJ, nullptr) : nullptr;
    jfloat* d = distancesJ ? env->GetFloatArrayElements(distancesJ, nullptr) : nullptr;
    jfloat* g = gainsJ ? env->GetFloatArrayElements(gainsJ, nullptr) : nullptr;
    jboolean* m = mutesJ ? env->GetBooleanArrayElements(mutesJ, nullptr) : nullptr;
    jboolean* so = solosJ ? env->GetBooleanArrayElements(solosJ, nullptr) : nullptr;
    for (int i = 0; i < numObjects; ++i) {
        ObjectPoseParams op{};
        if (w) op.widthPercent = w[i];
        if (el) op.elevationDeg = el[i];
        if (az) op.azimuthDeg = az[i];
        if (d) op.distanceM = d[i];
        if (g) op.gainDb = g[i];
        if (m) op.muted = (m[i] == JNI_TRUE);
        if (so) op.solo = (so[i] == JNI_TRUE);
        session.updateObject(i, op);
    }
    if (w) env->ReleaseFloatArrayElements(widthsJ, w, JNI_ABORT);
    if (el) env->ReleaseFloatArrayElements(elevationsJ, el, JNI_ABORT);
    if (az) env->ReleaseFloatArrayElements(azimuthsJ, az, JNI_ABORT);
    if (d) env->ReleaseFloatArrayElements(distancesJ, d, JNI_ABORT);
    if (g) env->ReleaseFloatArrayElements(gainsJ, g, JNI_ABORT);
    if (m) env->ReleaseBooleanArrayElements(mutesJ, m, JNI_ABORT);
    if (so) env->ReleaseBooleanArrayElements(solosJ, so, JNI_ABORT);

    const int eqCount = eqTypesJ ? std::min<int>(mediatool_spatial::kMaxEqBands, env->GetArrayLength(eqTypesJ)) : 0;
    if (eqCount > 0 && eqFreqsJ && eqGainsJ && eqQsJ) {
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

    std::vector<std::ifstream> inputs(static_cast<size_t>(numObjects));
    for (int i = 0; i < numObjects; ++i) {
        inputs[static_cast<size_t>(i)].open(paths[static_cast<size_t>(i)], std::ios::binary);
        if (!inputs[static_cast<size_t>(i)]) return JNI_FALSE;
    }
    std::ofstream outFile(jstrToStd(env, outputPathJ), std::ios::binary | std::ios::trunc);
    if (!outFile) return JNI_FALSE;

    const int blockFrames = session.frameSize();
    std::vector<float> flatIn(static_cast<size_t>(numObjects) * static_cast<size_t>(blockFrames) * 2u, 0.0f);
    std::vector<float> outBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);

    while (true) {
        int maxFramesRead = 0;
        std::fill(flatIn.begin(), flatIn.end(), 0.0f);
        for (int obj = 0; obj < numObjects; ++obj) {
            float* dst = flatIn.data() + static_cast<size_t>(obj) * static_cast<size_t>(blockFrames) * 2u;
            inputs[static_cast<size_t>(obj)].read(
                reinterpret_cast<char*>(dst),
                static_cast<std::streamsize>(blockFrames * 2 * sizeof(float))
            );
            const int fRead = static_cast<int>(inputs[static_cast<size_t>(obj)].gcount() / static_cast<std::streamsize>(2 * sizeof(float)));
            if (fRead > maxFramesRead) maxFramesRead = fRead;
        }
        if (maxFramesRead <= 0) break;
        session.processMultiInterleaved(flatIn.data(), outBuf.data(), blockFrames);
        outFile.write(
            reinterpret_cast<const char*>(outBuf.data()),
            static_cast<std::streamsize>(maxFramesRead * 2 * sizeof(float))
        );
        if (!outFile) return JNI_FALSE;
    }

    if (flushTail == JNI_TRUE && gp.enabled && session.hasTail()) {
        std::fill(flatIn.begin(), flatIn.end(), 0.0f);
        const int totalTail = static_cast<int>(std::ceil(0.45f * static_cast<float>(session.sampleRate())));
        const int fadeFrames = static_cast<int>(std::ceil(0.10f * static_cast<float>(session.sampleRate())));
        const int fadeStart = std::max(0, totalTail - fadeFrames);
        int written = 0;
        while (written < totalTail) {
            const int step = std::min(blockFrames, totalTail - written);
            session.processMultiInterleaved(flatIn.data(), outBuf.data(), blockFrames);
            for (int i = 0; i < step; ++i) {
                const int idx = written + i;
                if (idx >= fadeStart && fadeFrames > 0) {
                    const float gain = std::max(0.0f, 1.0f - static_cast<float>(idx - fadeStart) / static_cast<float>(fadeFrames));
                    outBuf[static_cast<size_t>(i * 2)] *= gain;
                    outBuf[static_cast<size_t>(i * 2 + 1)] *= gain;
                }
            }
            outFile.write(
                reinterpret_cast<const char*>(outBuf.data()),
                static_cast<std::streamsize>(step * 2 * sizeof(float))
            );
            if (!outFile) return JNI_FALSE;
            written += step;
        }
    }

    outFile.flush();
    return outFile.good() ? JNI_TRUE : JNI_FALSE;
}
