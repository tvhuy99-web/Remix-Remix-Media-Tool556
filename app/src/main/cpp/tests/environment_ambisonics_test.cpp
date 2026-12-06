#include "environment_ambisonics.h"
#include <cstdlib>
#include <iostream>
using namespace mediatool_env;

static_assert(kMaxAmbisonicsOrder == 3);
static_assert(ambisonicChannels(1) == 4 && ambisonicChannels(2) == 9 && ambisonicChannels(3) == 16);
static_assert(!supportsAmbisonics(0) && !supportsAmbisonics(4));
static_assert(reflectionCapacityOrder(3,1) == 2);
static_assert(reflectionCapacityOrder(3,2) == 2);
static_assert(reflectionCapacityOrder(3,3) == 3);
static_assert(reflectionCapacityOrder(2,1) == 2);
static_assert(reflectionCapacityOrder(1,1) == 1);

int main() {
    int cases = 0;
    for (int ceiling = 1; ceiling <= kMaxAmbisonicsOrder; ++ceiling) {
        for (int order = 1; order <= ceiling; ++order) {
            const int capacity = reflectionCapacityOrder(ceiling, order);
            if (!supportsAmbisonics(order) || capacity < order || capacity > ceiling ||
                ambisonicChannels(capacity) < ambisonicChannels(order)) std::abort();
            ++cases;
        }
    }
    std::cout << "PASS: " << cases << " supported capacity combinations; 4/9/16 channels; SDK ceiling 3\n";
}
