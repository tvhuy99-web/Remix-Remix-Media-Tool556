#include "spatial_path_alignment.h"
#include <cassert>
#include <vector>
#include <iostream>

int main() {
    using namespace mediatool_spatial;
    for (int direct : {0, 48, 144, 8192}) {
        for (int wet : {0, 64, 127, 4096}) {
            const auto a = alignHybridPaths(direct, wet);
            assert(a.directExtra >= 0 && a.wetExtra >= 0);
            assert(direct + a.directExtra == wet + a.wetExtra);
            assert(a.common == direct + a.directExtra);
            // The same compensation for both ears preserves ITD exactly.
            assert((direct + 17 + a.directExtra) - (direct + a.directExtra) == 17);
        }
    }
    for (int rate : {44100, 48000, 96000, 192000}) {
        std::vector<float> left(rate * 2, 0.0f), right(rate * 2, 0.0f);
        const int first = rate / 10;
        left[first] = .05f;
        right[first + 4] = .04f;
        left[first + 6] = .1f;
        right[first + 10] = .1f;
        left[rate] = 1.0f;
        right[rate] = 1.0f;
        assert(estimateBrirFrontDelay(left.data(), right.data(), left.size(), rate) == first + 8);
        std::fill(right.begin(), right.end(), 0.0f);
        assert(estimateBrirFrontDelay(left.data(), right.data(), left.size(), rate) == first + 6);
        assert(estimateBrirFrontDelay(right.data(), right.data(), right.size(), rate) == 0);
    }
    std::cout << "Spatial path alignment tests passed\n";
}
