#pragma once

namespace mediatool_env {
// Steam Audio 4.8.1 IHRTFMap::kMaxAmbisonicsOrder is 3.
// Higher reflection orders alone cannot extend its binaural decoder safely.
constexpr int kMaxAmbisonicsOrder = 3;
constexpr int ambisonicChannels(int order) { return (order + 1) * (order + 1); }
constexpr bool supportsAmbisonics(int order) { return order >= 1 && order <= kMaxAmbisonicsOrder; }

// Retain capacity for Balanced <-> High without reallocating their simulator.
// Only a request for order 3 needs the larger reflection bank.
constexpr int reflectionCapacityOrder(int ceiling, int requested) {
    const int base = ceiling < 2 ? ceiling : 2;
    return requested > base ? requested : base;
}
}
