#include <jni.h>
#include <oboe/Oboe.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <memory>
#include <new>
#include <time.h>
#include "stereo_pcm_ring.h"

namespace {
constexpr int kRate = 48000;
constexpr int kBlock = 512;
constexpr int kCapacity = 16384;
using Clock = std::chrono::steady_clock;

struct Callback final : oboe::AudioStreamDataCallback, oboe::AudioStreamErrorCallback {
    mediatool_audio::StereoPcmRing<kCapacity> ring;
    std::atomic<bool> expecting{false};
    std::atomic<int32_t> error{0};
    std::atomic<uint64_t> underruns{0}, missingFrames{0};
    uint64_t timeline = 0; // only callback thread
    std::atomic<uint64_t> submittedFrames{0}, consumedFrames{0};

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream*, void* buffer, int32_t frames) override {
        if (frames <= 0) return oboe::DataCallbackResult::Continue;
        auto* pcm = static_cast<float*>(buffer);
        const bool wanted = expecting.load(std::memory_order_acquire);
        const auto n = ring.pop(pcm, static_cast<size_t>(frames), timeline);
        timeline += static_cast<uint64_t>(frames);
        consumedFrames.fetch_add(n, std::memory_order_release);
        submittedFrames.store(timeline, std::memory_order_release);
        if (wanted && n < static_cast<size_t>(frames)) {
            underruns.fetch_add(1, std::memory_order_relaxed);
            missingFrames.fetch_add(static_cast<uint64_t>(frames) - n, std::memory_order_relaxed);
        }
        return oboe::DataCallbackResult::Continue;
    }
    bool onError(oboe::AudioStream*, oboe::Result result) override {
        error.store(static_cast<int32_t>(result), std::memory_order_release);
        return false; // Oboe owns disconnection stop/close; owner releases shared_ptr.
    }
};

struct Output {
    std::shared_ptr<Callback> callback = std::make_shared<Callback>();
    std::shared_ptr<oboe::AudioStream> stream;
    std::array<float, kBlock * 2> scratch{};
    int target = kBlock * 2;
    int32_t lastCallError = 0;
    int burst = 0;
    int device = 0;
    bool started = false;
    uint64_t acceptedFrames = 0;
    int drainMethod = 0; // 1 presentation timestamp, 2 guarded fallback, 3 no PCM
    uint64_t previousUnderruns = 0;
    int previousXruns = -1;
    uint64_t pendingUnderruns = 0;
    int pendingXruns = 0;
    Clock::time_point lastGrowth{};
    Clock::time_point fallbackDrainStart{};

    ~Output() {
        callback->expecting.store(false, std::memory_order_release);
        if (stream) {
            stream->requestStop();
            stream->close(); // Oboe serializes close with its error thread.
        }
    }

    bool open(oboe::SharingMode mode, int requestedTarget) {
        oboe::AudioStreamBuilder builder;
        builder.setAudioApi(oboe::AudioApi::AAudio);
        builder.setDirection(oboe::Direction::Output);
        builder.setSharingMode(mode);
        builder.setPerformanceMode(oboe::PerformanceMode::LowLatency);
        builder.setUsage(oboe::Usage::Media);
        builder.setContentType(oboe::ContentType::Music);
        builder.setSampleRate(kRate);
        builder.setChannelCount(2);
        builder.setFormat(oboe::AudioFormat::Float);
        builder.setFormatConversionAllowed(false);
        builder.setChannelConversionAllowed(false);
        builder.setSampleRateConversionQuality(oboe::SampleRateConversionQuality::None);
        builder.setIsContentSpatialized(true);
        builder.setSpatializationBehavior(oboe::SpatializationBehavior::Never);
        builder.setBufferCapacityInFrames(kBlock * 8);
        builder.setDataCallback(std::static_pointer_cast<oboe::AudioStreamDataCallback>(callback));
        builder.setErrorCallback(std::static_pointer_cast<oboe::AudioStreamErrorCallback>(callback));
        if (builder.openStream(stream) != oboe::Result::OK || !stream) return false;
        burst = stream->getFramesPerBurst();
        if (stream->getAudioApi() != oboe::AudioApi::AAudio ||
            stream->getFormat() != oboe::AudioFormat::Float ||
            stream->getSampleRate() != kRate || stream->getChannelCount() != 2 ||
            burst <= 0 || burst > kCapacity / 2) return false;
        device = stream->getDeviceId();
        // Keep the prefill a whole number of DSP blocks; producer reserves a full block.
        target = std::min(kCapacity, std::max(requestedTarget, ((2 * burst + kBlock - 1) / kBlock) * kBlock));
        const int hardwareTarget = std::min(stream->getBufferCapacityInFrames(), 2 * burst);
        if (hardwareTarget > 0) stream->setBufferSizeInFrames(hardwareTarget);
        return true;
    }
    bool healthy() const {
        if (!stream || callback->error.load(std::memory_order_acquire) != 0) return false;
        const auto state = stream->getState();
        return state != oboe::StreamState::Disconnected && state != oboe::StreamState::Closed;
    }
    bool startIfReady(bool force) {
        if (!healthy()) return false;
        if (started || !callback->ring.queued() || (!force && callback->ring.queued() < static_cast<size_t>(target))) return true;
        const auto status = stream->requestStart();
        if (status != oboe::Result::OK) { lastCallError = static_cast<int32_t>(status); return false; }
        started = true;
        return true;
    }
    int writable() const {
        if (!healthy()) return -1;
        const auto queued = callback->ring.queued();
        return queued < static_cast<size_t>(target) ? target - static_cast<int>(queued) : 0;
    }
    int write(const float* pcm, int frames) {
        if (!healthy()) return -1;
        fallbackDrainStart = {};
        drainMethod = 0;
        callback->expecting.store(true, std::memory_order_release);
        const int n = static_cast<int>(callback->ring.push(pcm, static_cast<size_t>(frames), static_cast<size_t>(target)));
        acceptedFrames += static_cast<uint64_t>(n);
        if (!startIfReady(false)) return -1;
        return n;
    }
    // -1: disconnected/failed; 0: pending; 1: presented (or guarded consumption).
    int drain() {
        callback->expecting.store(false, std::memory_order_release);
        if (!startIfReady(true)) return -1;
        if (!started) { drainMethod = 3; return 1; }
        if (callback->ring.queued() != 0 || callback->consumedFrames.load(std::memory_order_acquire) != acceptedFrames) return 0;
        const auto end = callback->ring.lastContentEnd();
        const auto timestamp = stream->getTimestamp(CLOCK_MONOTONIC);
        if (timestamp) {
            fallbackDrainStart = {};
            if (timestamp.value().position >= 0 && static_cast<uint64_t>(timestamp.value().position) >= end) {
                drainMethod = 1;
                return 1;
            }
            return 0;
        }
        const auto consumed = stream->getFramesRead();
        if (consumed < 0 || static_cast<uint64_t>(consumed) < end) return 0;
        const auto now = Clock::now();
        if (fallbackDrainStart == Clock::time_point{}) fallbackDrainStart = now;
        // Some routes lack a presentation timestamp. Give downstream buffering
        // a conservative silent guard, not a claim of physical earbud timing.
        if (now - fallbackDrainStart < std::chrono::milliseconds(400)) return 0;
        drainMethod = 2;
        return 1;
    }
    void poll(jlong* out) {
        const auto under = callback->underruns.load(std::memory_order_relaxed);
        const auto miss = callback->missingFrames.load(std::memory_order_relaxed);
        const auto xr = stream->getXRunCount();
        const int x = xr ? xr.value() : -1;
        if (callback->expecting.load(std::memory_order_acquire) && started) {
            pendingUnderruns += under - previousUnderruns;
            if (x >= 0 && previousXruns >= 0 && x >= previousXruns) pendingXruns += x - previousXruns;
            const auto now = Clock::now();
            if (now - lastGrowth >= std::chrono::seconds(3) && (pendingUnderruns >= 2 || pendingXruns >= 2)) {
                if (pendingUnderruns >= 2) target = std::min(kCapacity, target + kBlock);
                if (pendingXruns >= 2) {
                    const int desired = std::min(stream->getBufferCapacityInFrames(), stream->getBufferSizeInFrames() + burst);
                    if (desired > 0) stream->setBufferSizeInFrames(desired);
                }
                pendingUnderruns = 0; pendingXruns = 0; lastGrowth = now;
            }
        }
        previousUnderruns = under;
        previousXruns = x;
        out[0] = static_cast<jlong>(under);
        out[1] = static_cast<jlong>(miss);
        out[2] = x;
        out[3] = static_cast<jlong>(callback->ring.queued());
        out[4] = target;
        out[5] = burst;
        out[6] = stream->getBufferSizeInFrames();
        out[7] = stream->getBufferCapacityInFrames();
        out[8] = static_cast<int>(stream->getPerformanceMode());
        out[9] = static_cast<int>(stream->getSharingMode());
        out[10] = device;
        const auto stamp = stream->getTimestamp(CLOCK_MONOTONIC);
        out[11] = stamp ? std::max<int64_t>(0, static_cast<int64_t>(callback->submittedFrames.load(std::memory_order_acquire)) - stamp.value().position) : -1;
        out[12] = static_cast<jlong>(acceptedFrames);
        out[13] = static_cast<jlong>(callback->consumedFrames.load(std::memory_order_acquire));
        out[14] = static_cast<jlong>(callback->ring.lastContentEnd());
        out[15] = drainMethod;
    }
};
Output* from(jlong h) { return reinterpret_cast<Output*>(static_cast<intptr_t>(h)); }
}

#define JNI_OUTPUT(name) Java_com_aistudio_mediatool_core_spatial_environment_OboeEnvironmentOutput_##name
extern "C" JNIEXPORT jlong JNICALL JNI_OUTPUT(nativeOpen)(JNIEnv*, jobject, jint target) {
    if (target < kBlock * 2 || target > kCapacity || target % kBlock != 0) return 0;
    for (auto mode : {oboe::SharingMode::Exclusive, oboe::SharingMode::Shared}) {
        auto output = std::unique_ptr<Output>(new (std::nothrow) Output());
        if (!output) return 0;
        if (output->open(mode, target)) return static_cast<jlong>(reinterpret_cast<intptr_t>(output.release()));
    }
    return 0;
}
extern "C" JNIEXPORT jint JNICALL JNI_OUTPUT(nativeWritable)(JNIEnv*, jobject, jlong h) {
    auto* output = from(h);
    return output ? output->writable() : -1;
}
extern "C" JNIEXPORT jint JNICALL JNI_OUTPUT(nativeWrite)(JNIEnv* env, jobject, jlong h, jfloatArray pcm, jint offset, jint frames) {
    auto* output = from(h);
    if (!output || !pcm || offset < 0 || frames <= 0 || frames > kBlock ||
        static_cast<int64_t>(offset) + 2LL * frames > env->GetArrayLength(pcm)) return -1;
    env->GetFloatArrayRegion(pcm, offset, frames * 2, output->scratch.data());
    if (env->ExceptionCheck()) return -1;
    return output->write(output->scratch.data(), frames);
}
extern "C" JNIEXPORT jint JNICALL JNI_OUTPUT(nativeDrain)(JNIEnv*, jobject, jlong h) {
    auto* output = from(h);
    return output ? output->drain() : -1;
}
extern "C" JNIEXPORT jboolean JNICALL JNI_OUTPUT(nativePoll)(JNIEnv* env, jobject, jlong h, jlongArray stats) {
    auto* output = from(h);
    if (!output || !output->healthy() || !stats || env->GetArrayLength(stats) < 16) return JNI_FALSE;
    jlong values[16]{};
    output->poll(values);
    env->SetLongArrayRegion(stats, 0, 16, values);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
// Safe producer-side diagnostic access even after disconnection. No callback logging.
extern "C" JNIEXPORT jint JNICALL JNI_OUTPUT(nativeErrorCode)(JNIEnv*, jobject, jlong h) {
    auto* output = from(h);
    if (!output) return 0;
    const int32_t callbackError = output->callback->error.load(std::memory_order_acquire);
    return callbackError != 0 ? callbackError : output->lastCallError;
}
extern "C" JNIEXPORT jint JNICALL JNI_OUTPUT(nativeStreamState)(JNIEnv*, jobject, jlong h) {
    auto* output = from(h);
    return output && output->stream ? static_cast<jint>(output->stream->getState()) : -1;
}
extern "C" JNIEXPORT void JNICALL JNI_OUTPUT(nativeClose)(JNIEnv*, jobject, jlong h) {
    delete from(h);
}
