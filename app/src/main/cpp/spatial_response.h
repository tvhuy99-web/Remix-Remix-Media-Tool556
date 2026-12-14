#pragma once

#include <algorithm>
#include <cmath>
#include <vector>

namespace mediatool_spatial {

// Measure the same physical passband before/after resampling. Cascaded 2-pole
// lowpasses reject the moving Nyquist edge; use the same scalar
// for both ears. Include the filter ring-out even for a one-sample impulse.
inline double frontBandEnergy(const std::vector<float>* ir, int rate, int cutoff) {
    const double k = std::tan(3.141592653589793 * cutoff / rate);
    const double norm = 1 / (1 + std::sqrt(2.0) * k + k*k);
    const double b = k*k * norm;
    const double a1 = 2 * (k*k - 1) * norm;
    const double a2 = (1 - std::sqrt(2.0) * k + k*k) * norm;
    double energy = 0;
    for (int c = 0; c < 4; ++c) {
        double z1 = 0, z2 = 0, z3 = 0, z4 = 0;
        const size_t n = ir[c].size();
        for (size_t i = 0; i < n + 5 * rate / cutoff; ++i) {
            const double x = i < n ? ir[c][i] : 0;
            const double y = b*x + z1;
            z1 = 2*b*x - a1*y + z2;
            z2 = b*x - a2*y;
            const double out = b*y + z3;
            z3 = 2*b*y - a1*out + z4;
            z4 = b*y - a2*out;
            energy += out*out;
        }
    }
    return energy;
}

// For an IR, equal physical transfer energy means sum(h²) * rate is
// constant. Cap boundary correction on custom kernels with little band energy.
inline double kernelGain(double before, double after, double ratio) {
    const double correction = (before > 1e-12 && after > 1e-12)
        ? std::clamp(std::sqrt(before * ratio / after), 0.85, 1.15) : 1.0;
    return correction / ratio;
}

struct SurroundPairs { float sl, sr, rl, rr; };

// Android CHANNEL_OUT_5POINT1 = 0xfc (back); CHANNEL_OUT_5POINT1_SIDE = 0x183c.
// Retain the legacy side mapping for raw six-channel files without metadata.
inline SurroundPairs brirSurround(int channels, int mask, float l, float r, float sl, float sr) {
    if (channels == 8) return {sl, sr, l, r};
    if (mask == 0xfc) return {0, 0, l, r};
    return {l, r, 0, 0};
}

// Keep the crossover bypass non-directional, but track the virtual source's
// inverse-distance law. Measured rooms, dry bypass and discrete LFE do not use this.
inline float bassDistance(float metres) {
    return 1.f / (1.f + 0.85f * std::max(0.f, metres - 1.f));
}

inline float moveGain(float previous, float target, float step) {
    return previous + std::clamp(target - previous, -step, step);
}

// Retain the 35 ms time constant at rest to reject sensor jitter. During
// intentional turns accelerate only the angular response, not movement/Doppler.
inline float turnAlpha(float slow, float fast, float degrees) {
    return slow + (fast - slow) * std::clamp((std::fabs(degrees) - 1.f) / 7.f, 0.f, 1.f);
}

} // namespace mediatool_spatial
