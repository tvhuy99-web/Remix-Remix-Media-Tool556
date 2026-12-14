#include "spatial_response.h"
#include <cassert>
#include <iostream>

int main() {
    using namespace mediatool_spatial;
    const auto back = brirSurround(6, 0xfc, 1, 2, 0, 0);
    const auto side = brirSurround(6, 0x183c, 1, 2, 0, 0);
    const auto all = brirSurround(8, 0x18fc, 1, 2, 3, 4);
    assert(back.rl == 1 && back.rr == 2 && !back.sl && !back.sr);
    assert(side.sl == 1 && side.sr == 2 && !side.rl && !side.rr);
    assert(all.rl == 1 && all.rr == 2 && all.sl == 3 && all.sr == 4);

    // Sample a smooth, low-band continuous kernel at each rate. Its
    // discrete convolution DC transfer must not change when resampled.
    double ref = 0, area = 0;
    for (int sr : {48000, 44100, 96000, 192000}) {
        std::vector<float> ir[4];
        double sum = 0;
        for (int i = 0; i < sr / 100; ++i) {
            const double t = (double(i) / sr - 0.005) / .0002;
            const float y = static_cast<float>(std::exp(-t*t));
            ir[0].push_back(y);
            ir[3].push_back(.5f*y);
            sum += y;
        }
        const double energy = frontBandEnergy(ir, sr, 6000);
        if (sr == 48000) { ref = energy; area = sum; }
        const double delta = 20 * std::log10(sum * kernelGain(ref, energy, sr / 48000.) / area);
        assert(std::abs(delta) < .1);
    }
    assert(bassDistance(.8f) == 1 && bassDistance(1) == 1);
    assert(std::abs(bassDistance(5) - 1.f / 4.4f) < .00001f);
    float gain = 1;
    for (int i = 0; i < 720; ++i) gain = moveGain(gain, bassDistance(5), 1.f / 720);
    assert(gain == bassDistance(5));

    constexpr float dt = 512.f / 48000;
    const float slow = 1.f - std::exp(-dt / .035f);
    const float fast = 1.f - std::exp(-dt / .015f);
    assert(turnAlpha(slow, fast, .5f) == slow);
    for (float step : {90.f, -90.f}) {
        float remaining = step;
        int blocks = 0;
        while (std::abs(remaining) > 9.f && blocks < 20) {
            remaining *= 1.f - turnAlpha(slow, fast, remaining);
            ++blocks;
        }
        assert(blocks == 4);
    }
    std::cout << "BRIR rates, channel masks, bass gain, turn response OK\n";
}
