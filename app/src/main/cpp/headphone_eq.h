#pragma once

#include <algorithm>
#include <cmath>

namespace mediatool_spatial {

constexpr float kEqPi = 3.14159265358979323846f;
constexpr int kMaxEqBands = 12;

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

struct EqBank {
    bool active = false;
    int bandCount = 0;
    float preampLinear = 1.0f;
    EqBiquad bandsL[kMaxEqBands]{};
    EqBiquad bandsR[kMaxEqBands]{};

    void configure(
        float sampleRate,
        float preampDb,
        const int* types,
        const float* freqs,
        const float* gains,
        const float* qs,
        int count,
        bool preserveState = false
    ) {
        const int safeCount = std::max(0, std::min(kMaxEqBands, count));
        const bool keepState = preserveState && (safeCount == bandCount);
        bandCount = safeCount;
        const float safePreamp = std::isfinite(preampDb) ? std::max(-18.0f, std::min(12.0f, preampDb)) : 0.0f;
        preampLinear = std::pow(10.0f, safePreamp / 20.0f);
        active = (bandCount > 0 || std::fabs(safePreamp) > 0.01f);
        for (int i = 0; i < bandCount; ++i) {
            bandsL[i].configure(types[i], sampleRate, freqs[i], gains[i], qs[i]);
            bandsR[i].configure(types[i], sampleRate, freqs[i], gains[i], qs[i]);
            if (!keepState) {
                bandsL[i].reset();
                bandsR[i].reset();
            }
        }
    }

    void reset() {
        for (int i = 0; i < kMaxEqBands; ++i) {
            bandsL[i].reset();
            bandsR[i].reset();
        }
    }

    inline void processStereo(float& l, float& r) {
        if (!active) return;
        l *= preampLinear;
        r *= preampLinear;
        for (int i = 0; i < bandCount; ++i) {
            l = bandsL[i].process(l);
            r = bandsR[i].process(r);
        }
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
        const int fadeLen = std::max(1, static_cast<int>(std::max(8000.0f, sampleRate) * 0.040f));
        EqBank next{};
        next.configure(sampleRate, preampDb, types, freqs, gains, qs, count);
        if (!configured_) {
            curr_ = next;
            configured_ = true;
        } else if (fadeRemaining_ > 0) {
            // Coalesce slider changes; never jump the current blend envelope backwards.
            pending_ = next;
            pendingFade_ = fadeLen;
            hasPending_ = true;
        } else {
            startFade(next, fadeLen);
        }
    }

    void reset() {
        if (hasPending_) {
            curr_ = pending_;
            hasPending_ = false;
        }
        curr_.reset();
        prev_.reset();
        fadeRemaining_ = 0;
    }

    inline void processStereo(float& l, float& r) {
        if (fadeRemaining_ <= 0) {
            curr_.processStereo(l, r);
            return;
        }
        float pL = l;
        float pR = r;
        prev_.processStereo(pL, pR);

        float cL = l;
        float cR = r;
        curr_.processStereo(cL, cR);

        const float alpha = 1.0f - static_cast<float>(fadeRemaining_) / static_cast<float>(fadeTotal_);
        l = pL * (1.0f - alpha) + cL * alpha;
        r = pR * (1.0f - alpha) + cR * alpha;
        --fadeRemaining_;
        if (fadeRemaining_ == 0 && hasPending_) {
            hasPending_ = false;
            startFade(pending_, pendingFade_);
        }
    }

private:
    void startFade(const EqBank& next, int frames) {
        prev_ = curr_;
        curr_ = next;
        fadeTotal_ = frames;
        fadeRemaining_ = frames;
    }
    bool configured_ = false;
    bool hasPending_ = false;
    int pendingFade_ = 0;
    EqBank pending_{};
    int fadeTotal_ = 0;
    int fadeRemaining_ = 0;
    EqBank curr_{};
    EqBank prev_{};
};

} // namespace mediatool_spatial
