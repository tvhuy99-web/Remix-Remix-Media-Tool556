#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "steam_audio_environment.h"

namespace {

constexpr const char* kTag = "SteamAudioEnvJNI";

struct EnvJniSession {
    mediatool_env::SteamAudioEnvironmentEngine engine;
    std::vector<float> scratchStereoIn;
    std::vector<float> scratchLeft;
    std::vector<float> scratchRight;
    std::vector<float> scratchStereoOut;
    std::vector<float> scratchPlanarIn;
    std::vector<const float*> scratchMultiPtrs;
};

EnvJniSession* fromHandle(jlong handle) {
    return reinterpret_cast<EnvJniSession*>(handle);
}

IPLMaterial unpackMaterial(const float* arr, int offset) {
    IPLMaterial m{};
    m.absorption[0] = arr[offset + 0];
    m.absorption[1] = arr[offset + 1];
    m.absorption[2] = arr[offset + 2];
    m.scattering = arr[offset + 3];
    m.transmission[0] = arr[offset + 4];
    m.transmission[1] = arr[offset + 5];
    m.transmission[2] = arr[offset + 6];
    return m;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeCreate(
    JNIEnv* env,
    jobject /* thiz */,
    jint sampleRate,
    jint frameSize,
    jint maxSources,
    jint maxOrder,
    jfloat maxDurationSec,
    jstring sofaPath,
    jint lazyMusicSlots,
    jboolean fullConvolution,
    jint simulationThreads,
    jint dspThreads
) {
    auto session = std::unique_ptr<EnvJniSession>(new (std::nothrow) EnvJniSession());
    if (!session) return 0L;

    std::string sofaStr;
    if (sofaPath != nullptr) {
        const char* chars = env->GetStringUTFChars(sofaPath, nullptr);
        if (chars != nullptr) {
            sofaStr.assign(chars);
            env->ReleaseStringUTFChars(sofaPath, chars);
        }
    }

    std::string errorOut;
    const bool ok = session->engine.init(
        static_cast<int>(sampleRate),
        static_cast<int>(frameSize),
        static_cast<int>(maxSources),
        static_cast<int>(maxOrder),
        static_cast<float>(maxDurationSec),
        sofaStr.empty() ? nullptr : sofaStr.c_str(),
        errorOut,
        std::max(0, std::min(static_cast<int>(maxSources), static_cast<int>(lazyMusicSlots))),
        fullConvolution == JNI_TRUE,
        static_cast<int>(simulationThreads),
        static_cast<int>(dspThreads)
    );
    if (!ok) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "SteamAudioEnvironmentEngine init failed: %s", errorOut.c_str());
        return 0L;
    }

    session->scratchMultiPtrs.resize(static_cast<size_t>(session->engine.numSources()), nullptr);
    const size_t frame = static_cast<size_t>(session->engine.frameSize());
    session->scratchStereoIn.resize(frame * 2);
    session->scratchLeft.resize(frame);
    session->scratchRight.resize(frame);
    session->scratchStereoOut.resize(frame * 2);
    session->scratchPlanarIn.resize(frame * static_cast<size_t>(session->engine.numSources()));
    return reinterpret_cast<jlong>(session.release());
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeHasPendingTail(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session && session->engine.hasPendingTail() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeHasSourceTail(JNIEnv*, jobject, jlong handle, jint index) {
    auto* session = fromHandle(handle);
    return session && session->engine.hasSourceTail(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeLimiterLatencyFrames(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? session->engine.limiterLatencyFrames() : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeResetSourcePropagation(JNIEnv*, jobject, jlong handle, jint index) {
    auto* session = fromHandle(handle);
    return session && session->engine.resetSourcePropagation(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeProcessingLatencyFrames(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? session->engine.processingLatencyFrames() : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeReadSimulationStats(
    JNIEnv* env, jobject, jlong handle, jlongArray output
) {
    auto* session = fromHandle(handle);
    if (!session || !output || env->GetArrayLength(output) < 4) return JNI_FALSE;
    int64_t stats[4]{};
    session->engine.readSimulationStats(stats);
    jlong values[4] = {static_cast<jlong>(stats[0]), static_cast<jlong>(stats[1]),
                      static_cast<jlong>(stats[2]), static_cast<jlong>(stats[3])};
    env->SetLongArrayRegion(output, 0, 4, values);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativePrepareSourceReflection(
    JNIEnv*, jobject, jlong handle, jint index
) {
    auto* session = fromHandle(handle);
    return session && session->engine.prepareSourceReflection(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeDestroy(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto* session = fromHandle(handle);
    delete session;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetRoomGeometry(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloat widthX,
    jfloat lengthY,
    jfloat heightZ,
    jfloatArray surfaceMaterials42,
    jfloatArray wallObstaclesFlat
) {
    auto* session = fromHandle(handle);
    if (!session || !surfaceMaterials42) return JNI_FALSE;

    const jsize surfLen = env->GetArrayLength(surfaceMaterials42);
    if (surfLen < 42) return JNI_FALSE;

    float surfBuf[42];
    env->GetFloatArrayRegion(surfaceMaterials42, 0, 42, surfBuf);

    IPLMaterial surfaces[6];
    for (int i = 0; i < 6; ++i) {
        surfaces[i] = unpackMaterial(surfBuf, i * 7);
    }

    std::vector<mediatool_env::WallObstacle> walls;
    if (wallObstaclesFlat != nullptr) {
        constexpr int kFloatsPerWall = 14;
        const jsize wallLen = env->GetArrayLength(wallObstaclesFlat);
        const int numWalls = std::min(mediatool_env::kMaxWallObstacles, static_cast<int>(wallLen / kFloatsPerWall));
        if (numWalls > 0) {
            std::vector<float> flat(static_cast<size_t>(numWalls * kFloatsPerWall));
            env->GetFloatArrayRegion(wallObstaclesFlat, 0, static_cast<jsize>(flat.size()), flat.data());
            walls.reserve(static_cast<size_t>(numWalls));
            for (int w = 0; w < numWalls; ++w) {
                const int b = w * kFloatsPerWall;
                mediatool_env::WallObstacle obs{};
                obs.centerX = flat[static_cast<size_t>(b + 0)];
                obs.centerY = flat[static_cast<size_t>(b + 1)];
                obs.centerZ = flat[static_cast<size_t>(b + 2)];
                obs.width = flat[static_cast<size_t>(b + 3)];
                obs.height = flat[static_cast<size_t>(b + 4)];
                obs.thickness = flat[static_cast<size_t>(b + 5)];
                obs.yawDeg = flat[static_cast<size_t>(b + 6)];
                obs.material = unpackMaterial(flat.data(), b + 7);
                walls.push_back(obs);
            }
        }
    }

    mediatool_env::RoomDimensions dims{
        static_cast<float>(widthX),
        static_cast<float>(lengthY),
        static_cast<float>(heightZ)
    };
    return session->engine.setRoomGeometry(dims, surfaces, walls) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetListenerPose(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jfloat x,
    jfloat y,
    jfloat z,
    jfloat yawDeg,
    jfloat pitchDeg,
    jfloat rollDeg
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    mediatool_env::ListenerPose pose{
        static_cast<float>(x),
        static_cast<float>(y),
        static_cast<float>(z),
        static_cast<float>(yawDeg),
        static_cast<float>(pitchDeg),
        static_cast<float>(rollDeg)
    };
    session->engine.setListenerPose(pose);
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetSourceSpec(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint sourceIndex,
    jfloat x,
    jfloat y,
    jfloat z,
    jfloat radiusM,
    jfloat gain,
    jfloat directivityWeight,
    jfloat directivityPower,
    jfloat yawDeg,
    jfloat pitchDeg,
    jboolean active
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    mediatool_env::SourceSpec spec{};
    spec.x = static_cast<float>(x);
    spec.y = static_cast<float>(y);
    spec.z = static_cast<float>(z);
    spec.radiusM = static_cast<float>(radiusM);
    spec.gain = static_cast<float>(gain);
    spec.directivityWeight = static_cast<float>(directivityWeight);
    spec.directivityPower = static_cast<float>(directivityPower);
    spec.yawDeg = static_cast<float>(yawDeg);
    spec.pitchDeg = static_cast<float>(pitchDeg);
    spec.active = (active == JNI_TRUE);
    session->engine.setSourceSpec(static_cast<int>(sourceIndex), spec);
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetQuality(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint numRays,
    jint numBounces,
    jfloat durationSec,
    jint ambisonicsOrder,
    jint occlusionSamples,
    jint numTransmissionRays,
    jfloat hybridTransitionSec,
    jfloat hybridOverlap,
    jfloat directMix,
    jfloat reflectionsMix,
    jboolean enableOcclusion,
    jboolean enableTransmission,
    jboolean enableAirAbsorption,
    jboolean enableReflections,
    jboolean fullConvolution,
    jboolean enableDoppler,
    jboolean allowIrResize
) {
    auto* session = fromHandle(handle);
    if (!session) return JNI_FALSE;
    mediatool_env::QualitySettings q{};
    q.numRays = static_cast<int>(numRays);
    q.numBounces = static_cast<int>(numBounces);
    q.durationSec = static_cast<float>(durationSec);
    q.ambisonicsOrder = static_cast<int>(ambisonicsOrder);
    q.occlusionSamples = static_cast<int>(occlusionSamples);
    q.numTransmissionRays = static_cast<int>(numTransmissionRays);
    q.hybridTransitionSec = static_cast<float>(hybridTransitionSec);
    q.hybridOverlap = static_cast<float>(hybridOverlap);
    q.directMix = static_cast<float>(directMix);
    q.reflectionsMix = static_cast<float>(reflectionsMix);
    q.enableOcclusion = (enableOcclusion == JNI_TRUE);
    q.enableTransmission = (enableTransmission == JNI_TRUE);
    q.enableAirAbsorption = (enableAirAbsorption == JNI_TRUE);
    q.enableReflections = (enableReflections == JNI_TRUE);
    q.enableDoppler = (enableDoppler == JNI_TRUE);
    return session->engine.setQualitySettings(q, fullConvolution == JNI_TRUE, allowIrResize == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetReflectionMixerForTest(JNIEnv*, jobject, jlong handle, jboolean enabled) {
    auto* session = fromHandle(handle);
    return session && session->engine.setReflectionMixerForTest(enabled == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetParallelDspForTest(
    JNIEnv*, jobject, jlong handle, jboolean enabled) {
    auto* session = fromHandle(handle);
    return session && session->engine.setParallelDspForTest(enabled == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeReadDspWorkerIds(
    JNIEnv* env, jobject, jlong handle, jintArray output) {
    auto* session = fromHandle(handle);
    if (!session || !output || env->GetArrayLength(output) < 3) return 0;
    int ids[3]{};
    const int count = session->engine.readDspWorkerIds(ids);
    jint values[3]{};
    for (int i = 0; i < count; ++i) values[i] = static_cast<jint>(ids[i]);
    env->SetIntArrayRegion(output, 0, count, values);
    return env->ExceptionCheck() ? 0 : count;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeReadDspStats(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    auto* session = fromHandle(handle);
    if (!session || !output || env->GetArrayLength(output) < 12) return JNI_FALSE;
    int64_t stats[12]{};
    jlong values[12]{};
    session->engine.readDspStats(stats);
    for (int i = 0; i < 12; ++i) values[i] = static_cast<jlong>(stats[i]);
    env->SetLongArrayRegion(output, 0, 12, values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetAmbisonicsDiagnosticCapture(JNIEnv*, jobject, jlong handle, jboolean enabled) {
    auto* session = fromHandle(handle);
    if (session) session->engine.setAmbisonicsDiagnosticCapture(enabled == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeReadAmbisonicsDiagnostics(JNIEnv* env, jobject, jlong handle, jint index, jfloatArray output) {
    auto* session = fromHandle(handle);
    if (!session || !output || env->GetArrayLength(output) < 7) return JNI_FALSE;
    float values[7]{};
    if (!session->engine.readAmbisonicsDiagnostics(index, values)) return JNI_FALSE;
    env->SetFloatArrayRegion(output, 0, 7, values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeIsFullConvolution(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session && session->engine.isFullConvolution() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetSofaHrtf(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring sofaPath
) {
    auto* session = fromHandle(handle);
    if (!session) return JNI_FALSE;
    std::string pathStr;
    if (sofaPath != nullptr) {
        const char* chars = env->GetStringUTFChars(sofaPath, nullptr);
        if (chars != nullptr) {
            pathStr.assign(chars);
            env->ReleaseStringUTFChars(sofaPath, chars);
        }
    }
    std::string err;
    return session->engine.setSofaHrtf(pathStr.empty() ? nullptr : pathStr.c_str(), err)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeSetHeadphoneEq(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloat preampDb,
    jintArray filterTypes,
    jfloatArray freqs,
    jfloatArray gains,
    jfloatArray qs
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    if (!filterTypes || !freqs || !gains || !qs) {
        session->engine.setHeadphoneEq(0.0f, nullptr, nullptr, nullptr, nullptr, 0);
        return;
    }
    const int n = std::min({
        static_cast<int>(env->GetArrayLength(filterTypes)),
        static_cast<int>(env->GetArrayLength(freqs)),
        static_cast<int>(env->GetArrayLength(gains)),
        static_cast<int>(env->GetArrayLength(qs)),
        16
    });
    if (n <= 0) {
        session->engine.setHeadphoneEq(0.0f, nullptr, nullptr, nullptr, nullptr, 0);
        return;
    }
    int t[16];
    float f[16], g[16], q[16];
    env->GetIntArrayRegion(filterTypes, 0, n, t);
    env->GetFloatArrayRegion(freqs, 0, n, f);
    env->GetFloatArrayRegion(gains, 0, n, g);
    env->GetFloatArrayRegion(qs, 0, n, q);
    session->engine.setHeadphoneEq(static_cast<float>(preampDb), t, f, g, q, n);
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeRunSimulationSync(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    session->engine.runSimulationSync();
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeRunDirectSimulationSync(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    session->engine.runDirectSimulationSync();
}

JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeResetAudioState(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto* session = fromHandle(handle);
    if (!session) return;
    session->engine.resetAudioState();
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeProcessStereoInterleaved(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray stereoIn,
    jfloatArray stereoOut,
    jint numFrames
) {
    auto* session = fromHandle(handle);
    if (!session || !stereoIn || !stereoOut || numFrames <= 0) return JNI_FALSE;
    const jsize needed = static_cast<jsize>(numFrames) * 2;
    if (env->GetArrayLength(stereoIn) < needed || env->GetArrayLength(stereoOut) < needed) {
        return JNI_FALSE;
    }

    const size_t frames = static_cast<size_t>(numFrames);
    if (session->scratchStereoIn.size() < frames * 2) {
        session->scratchStereoIn.resize(frames * 2);
        session->scratchLeft.resize(frames);
        session->scratchRight.resize(frames);
        session->scratchStereoOut.resize(frames * 2);
    }

    env->GetFloatArrayRegion(stereoIn, 0, needed, session->scratchStereoIn.data());
    for (size_t i = 0; i < frames; ++i) {
        session->scratchLeft[i] = session->scratchStereoIn[i * 2];
        session->scratchRight[i] = session->scratchStereoIn[i * 2 + 1];
    }

    const float* ptrs[2] = {session->scratchLeft.data(), session->scratchRight.data()};
    const bool ok = session->engine.processBlock(ptrs, 2, static_cast<int>(numFrames), session->scratchStereoOut.data());
    if (!ok) return JNI_FALSE;

    env->SetFloatArrayRegion(stereoOut, 0, needed, session->scratchStereoOut.data());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeProcessMultiSourcePlanar(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray planarInputs,
    jint sourceCount,
    jfloatArray stereoOut,
    jint numFrames
) {
    auto* session = fromHandle(handle);
    if (!session || !planarInputs || !stereoOut || sourceCount <= 0 || numFrames <= 0) return JNI_FALSE;

    const int activeSrc = std::min(static_cast<int>(sourceCount), session->engine.numSources());
    const jsize inNeeded = static_cast<jsize>(activeSrc) * static_cast<jsize>(numFrames);
    const jsize outNeeded = static_cast<jsize>(numFrames) * 2;
    if (env->GetArrayLength(planarInputs) < inNeeded || env->GetArrayLength(stereoOut) < outNeeded) {
        return JNI_FALSE;
    }

    if (session->scratchPlanarIn.size() < static_cast<size_t>(inNeeded)) {
        session->scratchPlanarIn.resize(static_cast<size_t>(inNeeded));
    }
    if (session->scratchStereoOut.size() < static_cast<size_t>(outNeeded)) {
        session->scratchStereoOut.resize(static_cast<size_t>(outNeeded));
    }

    env->GetFloatArrayRegion(planarInputs, 0, inNeeded, session->scratchPlanarIn.data());
    for (int s = 0; s < activeSrc; ++s) {
        session->scratchMultiPtrs[static_cast<size_t>(s)] =
            session->scratchPlanarIn.data() + static_cast<size_t>(s) * static_cast<size_t>(numFrames);
    }

    const bool ok = session->engine.processBlock(
        session->scratchMultiPtrs.data(),
        activeSrc,
        static_cast<int>(numFrames),
        session->scratchStereoOut.data()
    );
    if (!ok) return JNI_FALSE;

    env->SetFloatArrayRegion(stereoOut, 0, outNeeded, session->scratchStereoOut.data());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeProcessTail(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray stereoOut,
    jint numFrames
) {
    auto* session = fromHandle(handle);
    if (!session || !stereoOut || numFrames <= 0) return JNI_FALSE;
    const jsize outNeeded = static_cast<jsize>(numFrames) * 2;
    if (env->GetArrayLength(stereoOut) < outNeeded) return JNI_FALSE;

    if (session->scratchStereoOut.size() < static_cast<size_t>(outNeeded)) {
        session->scratchStereoOut.resize(static_cast<size_t>(outNeeded));
    }

    const bool ok = session->engine.processTail(static_cast<int>(numFrames), session->scratchStereoOut.data());
    if (!ok) return JNI_FALSE;

    env->SetFloatArrayRegion(stereoOut, 0, outNeeded, session->scratchStereoOut.data());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_environment_SteamAudioEnvironmentBridge_nativeGetSourceTelemetry(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint sourceIndex,
    jfloatArray outTelemetry12
) {
    auto* session = fromHandle(handle);
    if (!session || !outTelemetry12 || env->GetArrayLength(outTelemetry12) < 12) return JNI_FALSE;

    mediatool_env::SourceTelemetry t{};
    if (!session->engine.getSourceTelemetry(static_cast<int>(sourceIndex), t)) return JNI_FALSE;

    float vals[12] = {
        t.distanceM,
        t.distanceAttenuation,
        t.occlusion,
        t.transmissionLow,
        t.transmissionMid,
        t.transmissionHigh,
        t.airAbsorptionLow,
        t.airAbsorptionMid,
        t.airAbsorptionHigh,
        t.reverbTimeLow,
        t.reverbTimeMid,
        t.reverbTimeHigh
    };
    env->SetFloatArrayRegion(outTelemetry12, 0, 12, vals);
    return JNI_TRUE;
}

} // extern "C"
