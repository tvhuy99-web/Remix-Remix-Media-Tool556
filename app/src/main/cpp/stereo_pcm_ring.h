#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace mediatool_audio {

// Stereo interleaved Float32 SPSC ring. One producer, one callback consumer.
// Only destroy after the callback stream is closed. No allocations, JNI or locks
// on the consumer path; publishing read advances only after the data is copied.
template <size_t Capacity>
class StereoPcmRing {
    static_assert(Capacity > 0 && (Capacity & (Capacity - 1)) == 0);
    static_assert(std::atomic<uint64_t>::is_always_lock_free);
public:
    size_t queued() const noexcept {
        const auto r = read_.load(std::memory_order_acquire);
        return static_cast<size_t>(write_.load(std::memory_order_acquire) - r);
    }

    size_t push(const float* pcm, size_t frames, size_t limit = Capacity) noexcept {
        const auto w = write_.load(std::memory_order_relaxed);
        const auto r = read_.load(std::memory_order_acquire);
        const size_t used = static_cast<size_t>(w - r);
        limit = std::min(limit, Capacity);
        const size_t n = std::min(frames, used < limit ? limit - used : 0);
        if (!n) return 0;
        const size_t pos = static_cast<size_t>(w) & (Capacity - 1);
        const size_t first = std::min(n, Capacity - pos);
        std::memcpy(data_.data() + 2 * pos, pcm, 2 * first * sizeof(float));
        if (first < n) std::memcpy(data_.data(), pcm + 2 * first, 2 * (n - first) * sizeof(float));
        write_.store(w + n, std::memory_order_release);
        return n;
    }

    // Returns real input frames. Underflow is zero-filled (never stale PCM).
    // The stream timeline includes silence, so the final content endpoint can
    // be compared with an AAudio presentation timestamp during drain.
    size_t pop(float* pcm, size_t frames, uint64_t callbackStart) noexcept {
        const auto r = read_.load(std::memory_order_relaxed);
        const auto w = write_.load(std::memory_order_acquire);
        const size_t n = std::min(frames, static_cast<size_t>(w - r));
        if (n) {
            const size_t pos = static_cast<size_t>(r) & (Capacity - 1);
            const size_t first = std::min(n, Capacity - pos);
            std::memcpy(pcm, data_.data() + 2 * pos, 2 * first * sizeof(float));
            if (first < n) std::memcpy(pcm + 2 * first, data_.data(), 2 * (n - first) * sizeof(float));
            lastContentEnd_.store(callbackStart + n, std::memory_order_release);
            read_.store(r + n, std::memory_order_release);
        }
        if (n < frames) std::fill_n(pcm + 2 * n, 2 * (frames - n), 0.0f);
        return n;
    }

    uint64_t lastContentEnd() const noexcept {
        return lastContentEnd_.load(std::memory_order_acquire);
    }

private:
    std::array<float, Capacity * 2> data_{};
    alignas(64) std::atomic<uint64_t> write_{0};
    alignas(64) std::atomic<uint64_t> read_{0};
    std::atomic<uint64_t> lastContentEnd_{0};
};
} // namespace mediatool_audio
