#include "stereo_pcm_ring.h"
#include <array>
#include <cstdlib>
#include <iostream>
#include <random>
#include <thread>

using mediatool_audio::StereoPcmRing;
static void check(bool ok, const char* message) {
    if (!ok) { std::cerr << message << '\n'; std::abort(); }
}
static float value(size_t frame) { return static_cast<float>(frame + 1) / 2097152.0f; }
static void fill(float* out, size_t first, size_t count) {
    for (size_t i = 0; i < count; ++i) {
        out[2*i] = value(first+i);
        out[2*i+1] = -out[2*i];
    }
}
static void verify(const float* out, size_t first, size_t n, size_t requested) {
    for (size_t i = 0; i < n; ++i) {
        check(out[2*i] == value(first+i) && out[2*i+1] == -value(first+i), "PCM order/channel mismatch");
    }
    for (size_t i = 2*n; i < 2*requested; ++i) check(out[i] == 0.0f, "underflow not zero-filled");
}
static void boundaries() {
    StereoPcmRing<8> ring;
    std::array<float, 32> input{}, output{};
    fill(input.data(), 0, 16);
    check(ring.pop(output.data(), 2, 0) == 0, "initial empty");
    check(ring.lastContentEnd() == 0, "silence changed endpoint");
    check(ring.push(input.data(), 6, 4) == 4, "limit not enforced");
    check(ring.push(input.data()+8, 2, 4) == 0, "overfilled limit");
    check(ring.pop(output.data(), 3, 2) == 3, "short read");
    verify(output.data(), 0, 3, 3);
    check(ring.push(input.data()+8, 5) == 5, "wrap write");
    check(ring.queued() == 6, "wrong queue length");
    output.fill(99.0f);
    check(ring.pop(output.data(), 8, 5) == 6, "wrap read");
    verify(output.data(), 3, 6, 8);
    check(ring.lastContentEnd() == 11, "endpoint includes trailing silence");
    check(ring.pop(output.data(), 8, 13) == 0, "empty ring not empty");
    check(ring.lastContentEnd() == 11, "idle changed endpoint");
    check(ring.push(input.data(), 16) == 8, "capacity not enforced");
    check(ring.push(input.data(), 1) == 0, "full ring overflow");
    check(ring.pop(output.data(), 8, 21) == 8, "full ring read");
    verify(output.data(), 0, 8, 8);
}
static void stress() {
    constexpr size_t total = 2000000;
    StereoPcmRing<8192> ring;
    std::thread producer([&] {
        std::mt19937 random(2036);
        std::array<float, 2*700> buffer{};
        size_t pos = 0;
        while (pos < total) {
            const size_t count = std::min<size_t>(1+random()%700, total-pos);
            const size_t limit = 512*(2+random()%15);
            fill(buffer.data(), pos, count);
            const size_t n = ring.push(buffer.data(), count, limit);
            pos += n;
            check(ring.queued() <= 8192, "queue exceeded capacity");
            if (!n) std::this_thread::yield();
        }
    });
    std::thread consumer([&] {
        std::mt19937 random(4123);
        std::array<float, 2*973> buffer{};
        size_t pos = 0;
        uint64_t timeline = 0, endpoint = 0;
        while (pos < total) {
            const size_t request = 1+random()%973;
            buffer.fill(99.0f);
            const size_t n = ring.pop(buffer.data(), request, timeline);
            verify(buffer.data(), pos, n, request);
            pos += n;
            if (n) endpoint = timeline+n;
            timeline += request;
            check(ring.lastContentEnd() == endpoint, "wrong content endpoint");
            if (!n) std::this_thread::yield();
        }
        check(pos == total, "unexpected frame count");
    });
    producer.join();
    consumer.join();
    check(ring.queued() == 0, "undrained frames");
}
int main() {
    boundaries();
    stress();
    std::cout << "PASS: ring boundaries, wrap, limits, zero fill, endpoint and 2000000 stereo frames across threads\n";
}
