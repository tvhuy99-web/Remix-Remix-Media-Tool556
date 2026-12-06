#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

// Mirror SpatialLoopSeam.kt. No allocation, no period change.
class SpatialLoopSeam {
public:
    SpatialLoopSeam() = default;
    SpatialLoopSeam(int64_t frames, int sampleRate, const float* head, const float* tail)
        : frames_(frames), radius_(std::min<int64_t>(frames / 2, std::max(1, sampleRate / 200))) {
        if (radius_ <= 0) return;
        for (int i = 0; i < 4; ++i) {
            if (!std::isfinite(head[i]) || !std::isfinite(tail[i])) return;
        }
        for (int ch = 0; ch < 2; ++ch) {
            const float first = head[ch], last = tail[ch + 2];
            const float slope = std::max(std::fabs(head[ch + 2] - first), std::fabs(last - tail[ch]));
            if (std::fabs(first - last) > std::max(0.002f, 2.0f * slope)) repair_ = true;
            midpoint_[ch] = first * 0.5f + last * 0.5f;
        }
    }
    void apply(float* samples, int count, int64_t cursor, int64_t timelineFrame, int64_t timelineLength) const {
        if (!repair_ || count <= 0) return;
        const int64_t cycleStart = timelineFrame - cursor;
        const bool headWrap = cycleStart > 0;
        const bool tailWrap = frames_ < timelineLength - cycleStart;
        if ((!headWrap || cursor >= radius_) && (!tailWrap || cursor + count <= frames_ - radius_)) return;
        for (int i = 0; i < count; ++i) {
            const int64_t pos = cursor + i;
            int64_t distance;
            if (headWrap && pos < radius_) distance = pos;
            else if (tailWrap && pos >= frames_ - radius_) distance = frames_ - 1 - pos;
            else continue;
            const float t = radius_ <= 1 ? 1.0f : 1.0f - static_cast<float>(distance) / static_cast<float>(radius_ - 1);
            const float w = t * t * (3.0f - 2.0f * t);
            for (int ch = 0; ch < 2; ++ch) {
                const int index = i * 2 + ch;
                samples[index] = samples[index] * (1.0f - w) + midpoint_[ch] * w;
            }
        }
    }
private:
    int64_t frames_ = 0, radius_ = 0;
    float midpoint_[2] = {};
    bool repair_ = false;
};
