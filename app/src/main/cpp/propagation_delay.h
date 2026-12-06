#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace mediatool_env {

// Match Steam Audio 4.8.1 PropagationMedium::kSpeedOfSound. Its simulated
// reflection IR subtracts DirectSimulator::directPathDelay, so this common
// source delay belongs BEFORE both direct and reflection processing.
constexpr double kPropagationSpeedMps = 340.0;
constexpr double kMaxPropagationDistanceM = 120.0; // > diagonal of 80 x 80 x 30 m
constexpr int kPropagationKernelLatency = 16;
constexpr double kPropagationMaxRadialSpeedMps = 12.0;
constexpr double kPropagationTeleportM = 2.0;

class PropagationSincTable {
public:
    static constexpr int kTaps = 32;
    static constexpr int kPhases = 1024;
    static constexpr int kFirstOffset = -15;
    PropagationSincTable() {
        constexpr double pi = 3.14159265358979323846;
        for (int p = 0; p <= kPhases; ++p) {
            const double fraction = static_cast<double>(p) / kPhases;
            double sum = 0;
            for (int k = 0; k < kTaps; ++k) {
                const double x = k + kFirstOffset - fraction;
                const double sinc = std::abs(x) < 1e-12 ? 1.0 : std::sin(pi*x)/(pi*x);
                const double window = std::abs(x) >= 16.0 ? 0.0 :
                    0.42 + 0.5*std::cos(pi*x/16.0) + 0.08*std::cos(2*pi*x/16.0);
                weights_[p][k] = static_cast<float>(sinc * window);
                sum += weights_[p][k];
            }
            for (auto& v : weights_[p]) v = static_cast<float>(v / sum);
        }
    }
    const std::array<float,kTaps>& phase(int p) const { return weights_[p]; }
private:
    std::array<std::array<float,kTaps>,kPhases+1> weights_{};
};

// One bounded mono history per source, preallocated during engine creation.
// No allocations in process(). Fixed kernel latency allows symmetric
// interpolation even at zero metres, without reading future input samples.
class PropagationDelay {
public:
    void configure(int sampleRate) {
        rate_ = sampleRate;
        maxDelay_ = kMaxPropagationDistanceM * rate_ / kPropagationSpeedMps;
        size_t capacity = 1;
        while (capacity < static_cast<size_t>(std::ceil(maxDelay_)) + 2*kPropagationKernelLatency + 4) capacity *= 2;
        history_.assign(capacity, 0.0f);
        mask_ = capacity - 1;
        fadeLength_ = std::max(2, rate_ / 50); // 20 ms smooth fixed-tap crossfade
        reset();
    }

    void reset() {
        std::fill(history_.begin(), history_.end(), 0.0f);
        frame_ = 0;
        firstValid_ = 0;
        lastNonzero_ = -1;
        current_ = destination_ = desired_ = 0;
        fadePosition_ = 0;
        pending_ = false;
    }

    bool pending() const { return pending_; }

    // A block target is derived from the same rendered listener position as
    // HRTF. No extra pitch shifter: moving the fractional read head creates
    // the Doppler effect. In music mode use fixed taps instead of a moving head.
    bool process(float* pcm, int frames, double distanceM, bool doppler, const PropagationSincTable& table) {
        if (!pcm || frames <= 0 || history_.empty()) return false;
        bool input = false;
        for (int i = 0; i < frames; ++i) input = input || pcm[i] != 0.0f;
        if (!input && !pending_) return false;

        const double target = std::isfinite(distanceM)
            ? std::clamp(distanceM * rate_ / kPropagationSpeedMps, 0.0, maxDelay_) : desired_;
        if (!pending_) {
            // A new utterance must not replay old, already-drained history.
            firstValid_ = frame_;
            lastNonzero_ = -1;
            current_ = destination_ = desired_ = target;
            fadePosition_ = 0;
        }
        // Freeze the arrival target when the source has stopped emitting.
        // Removed/reused source slots may have different geometry now.
        const double previousTarget = desired_;
        if (input) desired_ = target;
        const bool discontinuity = input && std::abs(desired_-previousTarget) >
            kPropagationTeleportM*rate_/kPropagationSpeedMps;
        const bool fixedTaps = !doppler || discontinuity;
        const double maxStep = kPropagationMaxRadialSpeedMps / kPropagationSpeedMps;
        if (fadePosition_ == 0 && fixedTaps && std::abs(desired_-current_) >= 1e-6) beginFade();
        // Ramp toward a target with bounded subsonic read-head speed.
        const double step = std::clamp((desired_-current_)/frames, -maxStep, maxStep);
        bool produced = false;
        for (int i = 0; i < frames; ++i) {
            const float in = std::isfinite(pcm[i]) ? pcm[i] : 0.0f;
            history_[static_cast<size_t>(frame_) & mask_] = in;
            if (in != 0.0f) lastNonzero_ = frame_;
            float out;
            if (fadePosition_ > 0) {
                const double t = static_cast<double>(fadePosition_-1)/(fadeLength_-1);
                const float a = static_cast<float>(t*t*(3.0-2.0*t));
                out = (1.0f-a)*read(current_, table) + a*read(destination_, table);
                if (++fadePosition_ > fadeLength_) {
                    current_ = destination_;
                    fadePosition_ = 0;
                    if (fixedTaps && std::abs(desired_-current_) >= 1e-6) beginFade();
                }
            } else {
                out = read(current_, table);
                if (doppler && !fixedTaps) {
                    const double delta = desired_-current_;
                    current_ += std::clamp(delta, -std::abs(step), std::abs(step));
                }
            }
            pcm[i] = out;
            produced = produced || out != 0.0f;
            ++frame_;
        }
        // Include the complete symmetric interpolation support. Never decide
        // EOF from zero output while a long-distance impulse is still in flight.
        const double longest = std::max(current_, fadePosition_ ? destination_ : current_);
        const auto horizon = static_cast<int64_t>(std::ceil(std::max(longest, desired_))) +
            2*kPropagationKernelLatency + 2;
        pending_ = lastNonzero_ >= 0 && frame_ <= lastNonzero_ + horizon;
        if (!pending_) {
            firstValid_ = frame_;
        }
        return produced;
    }

private:
    void beginFade() {
        destination_ = desired_;
        fadePosition_ = 1;
    }
    float sample(int64_t i) const {
        if (i < firstValid_ || i > frame_) return 0.0f;
        return history_[static_cast<size_t>(i) & mask_];
    }
    float read(double delay, const PropagationSincTable& table) const {
        // Use relative arithmetic, not float absolute timestamps, so a long
        // session keeps its fractional precision.
        const double backwards = delay + kPropagationKernelLatency;
        const auto whole = static_cast<int64_t>(std::ceil(backwards));
        const int64_t base = frame_ - whole;
        const double frac = whole - backwards;
        if (frac <= 1e-9) return sample(base);
        if (frac >= 1.0-1e-9) return sample(base+1);
        const double phase = frac * PropagationSincTable::kPhases;
        const int p = std::min(PropagationSincTable::kPhases-1, static_cast<int>(phase));
        const float mix = static_cast<float>(phase-p);
        const auto& a = table.phase(p);
        const auto& b = table.phase(p+1);
        float out = 0;
        for (int k = 0; k < PropagationSincTable::kTaps; ++k) {
            const float weight = a[k] + mix*(b[k]-a[k]);
            out += weight * sample(base + PropagationSincTable::kFirstOffset + k);
        }
        return out;
    }

    std::vector<float> history_;
    size_t mask_ = 0;
    int rate_ = 48000;
    double maxDelay_ = 0;
    int64_t frame_ = 0, firstValid_ = 0, lastNonzero_ = -1;
    double current_ = 0, destination_ = 0, desired_ = 0;
    int fadeLength_ = 960, fadePosition_ = 0;
    bool pending_ = false;
};

} // namespace mediatool_env
