#pragma once

#include <array>
#include <atomic>
#include <cassert>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#ifdef __ANDROID__
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif

namespace mediatool_env {

// A fixed, synchronous block executor. Lane 0 is the calling render thread.
// The mask can select any subset of lanes 1..3. No allocations or new threads
// occur between begin() and finish(). The caller owns the job context until
// finish(); each selected worker writes only its own lane's output/state.
class DspLanePool {
public:
    static constexpr int kMaxLanes = 4;
    using Job = void (*)(void*, int);
    DspLanePool() = default;
    ~DspLanePool() { stop(); }
    DspLanePool(const DspLanePool&) = delete;
    DspLanePool& operator=(const DspLanePool&) = delete;

    bool start(int lanes) {
        stop();
        if (lanes < 1 || lanes > kMaxLanes) return false;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            stopping_ = false;
            generation_ = 0;
            mask_ = 0;
            remaining_ = 0;
            ready_ = 0;
            for (auto& id : workerIds_) id.store(0, std::memory_order_relaxed);
            lanes_ = lanes;
        }
        try {
            for (int lane = 1; lane < lanes; ++lane)
                workers_[lane - 1] = std::thread([this, lane] { loop(lane); });
        } catch (...) {
            stop();
            return false;
        }
        // Startup happens off the audio thread. Ensure IDs exist before the
        // producer opens its Android performance hint session.
        std::unique_lock<std::mutex> lock(mutex_);
        done_.wait(lock, [this] { return ready_ == lanes_ - 1; });
        return true;
    }

    int readWorkerIds(int* out) const {
        int count = 0;
        for (const auto& id : workerIds_) {
            const int value = id.load(std::memory_order_acquire);
            if (value > 0) out[count++] = value;
        }
        return count;
    }

    void begin(unsigned mask, void* context, Job job) {
        assert((mask & 1u) == 0 && (mask >> lanes_) == 0);
        if (!mask) return;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            assert(!stopping_ && remaining_ == 0);
            mask_ = mask;
            context_ = context;
            job_ = job;
            for (int lane = 1; lane < lanes_; ++lane)
                if (mask & (1u << lane)) ++remaining_;
            ++generation_;
        }
        wake_.notify_all();
    }

    void finish() {
        std::unique_lock<std::mutex> lock(mutex_);
        done_.wait(lock, [this] { return remaining_ == 0; });
    }

    // Called only by the owner after the audio producer has stopped/joined.
    void stop() {
        finish();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            stopping_ = true;
        }
        wake_.notify_all();
        for (auto& worker : workers_) if (worker.joinable()) worker.join();
        lanes_ = 1;
        for (auto& id : workerIds_) id.store(0, std::memory_order_release);
    }

private:
    void loop(int lane) {
#ifdef __ANDROID__
        // Best-effort scheduling priority only. Never pin a CPU or busy-wait.
        setpriority(PRIO_PROCESS, 0, -16);
        workerIds_[lane - 1].store(static_cast<int>(syscall(SYS_gettid)), std::memory_order_release);
#endif
        uint64_t seen = 0;
        std::unique_lock<std::mutex> lock(mutex_);
        ++ready_;
        done_.notify_all();
        while (true) {
            wake_.wait(lock, [&] { return stopping_ || generation_ != seen; });
            if (stopping_) return;
            seen = generation_;
            if (!(mask_ & (1u << lane))) continue;
            auto job = job_;
            auto context = context_;
            lock.unlock();
            job(context, lane);
            lock.lock();
            if (--remaining_ == 0) done_.notify_one();
        }
    }

    int lanes_ = 1;
    bool stopping_ = true;
    uint64_t generation_ = 0;
    unsigned mask_ = 0;
    int remaining_ = 0;
    int ready_ = 0;
    std::array<std::atomic<int>, kMaxLanes - 1> workerIds_{};
    void* context_ = nullptr;
    Job job_ = nullptr;
    std::mutex mutex_;
    std::condition_variable wake_, done_;
    std::array<std::thread, kMaxLanes - 1> workers_;
};

} // namespace mediatool_env
