#pragma once

#include <algorithm>
#include <cmath>

namespace mediatool_spatial {

constexpr float kEqPi = 3.14159265358979323846f;
constexpr int kMaxEqBands = 10;

struct EqBiquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = 0.0f;
        z2 = 0.0f;
    }

    // RBJ Audio EQ Cookbook: type 0=Peaking, 1=LowShelf, 2=HighShelf.
    void configure(int type, float sampleRate, float freqHz, float gainDb, float q) {
        const float sr = std::max(8000.0f, sampleRate);
        const float fc = std::max(20.0f, std::min(sr * 0.45f, freqHz));
        const float safeQ = std::max(0.1f, std::min(18.0f, q));
        const float safeGain = std::max(-18.0f, std::min(18.0f, gainDb));
        const float A = std::pow(10.0f, safeGain / 40.0f);
        const float w0 = 2.0f * kEqPi * fc / sr;
        const float cosW0 = std::cos(w0);
        const float sinW0 = std::sin(w0);
        const float alpha = sinW0 / (2.0f * safeQ);

        float nb0 = 1.0f, nb1 = 0.0f, nb2 = 0.0f;
        float na0 = 1.0f, na1 = 0.0f, na2 = 0.0f;

        if (type == 1) { // Low shelf
            const float sqrtA2Alpha = 2.0f * std::sqrt(A) * alpha;
            nb0 = A * ((A + 1.0f) - (A - 1.0f) * cosW0 + sqrtA2Alpha);
            nb1 = 2.0f * A * ((A - 1.0f) - (A + 1.0f) * cosW0);
            nb2 = A * ((A + 1.0f) - (A - 1.0f) * cosW0 - sqrtA2Alpha);
            na0 = (A + 1.0f) + (A - 1.0f) * cosW0 + sqrtA2Alpha;
            na1 = -2.0f * ((A - 1.0f) + (A + 1.0f) * cosW0);
            na2 = (A + 1.0f) + (A - 1.0f) * cosW0 - sqrtA2Alpha;
        } else if (type == 2) { // High shelf
            const float sqrtA2Alpha = 2.0f * std::sqrt(A) * alpha;
            nb0 = A * ((A + 1.0f) + (A - 1.0f) * cosW0 + sqrtA2Alpha);
            nb1 = -2.0f * A * ((A - 1.0f) + (A + 1.0f) * cosW0);
            nb2 = A * ((A + 1.0f) + (A - 1.0f) * cosW0 - sqrtA2Alpha);
            na0 = (A + 1.0f) - (A - 1.0f) * cosW0 + sqrtA2Alpha;
            na1 = 2.0f * ((A - 1.0f) - (A + 1.0f) * cosW0);
            na2 = (A + 1.0f) - (A - 1.0f) * cosW0 - sqrtA2Alpha;
        } else { // Peaking
            nb0 = 1.0f + alpha * A;
            nb1 = -2.0f * cosW0;
            nb2 = 1.0f - alpha * A;
            na0 = 1.0f + alpha / A;
            na1 = -2.0f * cosW0;
            na2 = 1.0f - alpha / A;
        }

        if (std::fabs(na0) < 1e-12f) na0 = 1.0f;
        b0 = nb0 / na0;
        b1 = nb1 / na0;
        b2 = nb2 / na0;
        a1 = na1 / na0;
        a2 = na2 / na0;
    }

    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

class HeadphoneParametricEq {
public:
    void configure(
        float sampleRate,
        float preampDb,
        const int* types,
        const float* freqs,
        const float* gains,
        const float* qs,
        int count
    ) {
        const int safeCount = std::max(0, std::min(kMaxEqBands, count));
        bandCount_ = safeCount;
        const float safePreamp = std::isfinite(preampDb) ? std::max(-18.0f, std::min(12.0f, preampDb)) : 0.0f;
        preampLinear_ = std::pow(10.0f, safePreamp / 20.0f);
        active_ = (bandCount_ > 0 || std::fabs(safePreamp) > 0.01f);
        for (int i = 0; i < bandCount_; ++i) {
            bandsL_[i].configure(types[i], sampleRate, freqs[i], gains[i], qs[i]);
            bandsR_[i].configure(types[i], sampleRate, freqs[i], gains[i], qs[i]);
            bandsL_[i].reset();
            bandsR_[i].reset();
        }
    }

    void reset() {
        for (int i = 0; i < kMaxEqBands; ++i) {
            bandsL_[i].reset();
            bandsR_[i].reset();
        }
    }

    inline void processStereo(float& l, float& r) {
        if (!active_) return;
        l *= preampLinear_;
        r *= preampLinear_;
        for (int i = 0; i < bandCount_; ++i) {
            l = bandsL_[i].process(l);
            r = bandsR_[i].process(r);
        }
    }

private:
    bool active_ = false;
    int bandCount_ = 0;
    float preampLinear_ = 1.0f;
    EqBiquad bandsL_[kMaxEqBands]{};
    EqBiquad bandsR_[kMaxEqBands]{};
};

} // namespace mediatool_spatial
