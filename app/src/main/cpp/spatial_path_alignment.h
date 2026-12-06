#pragma once
#include <algorithm>
#include <cmath>
#include <cstddef>

namespace mediatool_spatial {
struct HybridPathAlignment {
    int common;
    int directExtra;
    int wetExtra;
};
inline HybridPathAlignment alignHybridPaths(int direct, int wet) {
    direct = std::max(0, direct);
    wet = std::max(0, wet);
    const int common = std::max(direct, wet);
    return {common, common - direct, common - wet};
}

// Direct-arrival estimate for a measured ipsilateral IR. The first sample
// above -60 dB relative to the channel peak opens a 2 ms local peak search.
// This is intentionally not a global maximum or a fixed sample-rate-dependent
// search window. If the front channel is silent, use the other ear.
inline int estimateDirectPeak(const float* samples, size_t frames, int rate) {
    if (!samples || frames == 0 || rate <= 0) return -1;
    float maxAmp = 0.0f;
    for (size_t i = 0; i < frames; ++i) {
        if (std::isfinite(samples[i])) maxAmp = std::max(maxAmp, std::fabs(samples[i]));
    }
    if (maxAmp < 1e-8f) return -1;
    const float threshold = std::max(1e-8f, maxAmp * 0.001f);
    for (size_t i = 0; i < frames; ++i) {
        if (!std::isfinite(samples[i]) || std::fabs(samples[i]) < threshold) continue;
        size_t peak = i;
        float amplitude = std::fabs(samples[i]);
        const size_t end = std::min(frames, i + static_cast<size_t>(std::max(1, rate / 500)));
        for (size_t j = i + 1; j < end; ++j) {
            if (std::isfinite(samples[j]) && std::fabs(samples[j]) > amplitude) {
                amplitude = std::fabs(samples[j]);
                peak = j;
            }
        }
        return static_cast<int>(peak);
    }
    return -1;
}
inline int estimateBrirFrontDelay(const float* left, const float* right, size_t frames, int rate) {
    const int l = estimateDirectPeak(left, frames, rate);
    const int r = estimateDirectPeak(right, frames, rate);
    if (l < 0 || r < 0) return std::max(0, std::max(l, r));
    return l + (r - l) / 2;
}
} // namespace mediatool_spatial
