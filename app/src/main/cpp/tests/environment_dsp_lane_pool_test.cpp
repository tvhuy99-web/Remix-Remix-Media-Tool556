#include "environment_dsp_lane_pool.h"
#include <array>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <iostream>
#include <mutex>

using mediatool_env::DspLanePool;

struct Work {
    std::array<uint64_t,4> result{};
    uint64_t input = 0;
    static void render(void* ctx, int lane) {
        auto& w = *static_cast<Work*>(ctx);
        w.result[lane] = w.input * 17u + static_cast<unsigned>(lane);
    }
};

struct Rendezvous {
    std::mutex lock;
    std::condition_variable ready;
    int arrived = 0;
    static void job(void* ctx, int) {
        auto& r = *static_cast<Rendezvous*>(ctx);
        std::unique_lock<std::mutex> guard(r.lock);
        ++r.arrived;
        r.ready.notify_all();
        // Would fail if jobs were executed sequentially on a single worker.
        assert(r.ready.wait_for(guard, std::chrono::seconds(5), [&] { return r.arrived == 3; }));
    }
};

int main() {
    DspLanePool pool;
    assert(!pool.start(0));
    for (int cycle = 0; cycle < 12; ++cycle) {
        const int lanes = 1 + cycle%4;
        assert(pool.start(lanes));
        for (unsigned block = 0; block < 3000; ++block) {
            Work work{};
            work.input = cycle*3000u + block;
            const unsigned mask = ((block*7u) & ((1u << lanes)-1u)) & ~1u;
            pool.begin(mask, &work, Work::render);
            Work::render(&work, 0);
            pool.finish();
            for (int lane = 0; lane < 4; ++lane)
                assert(work.result[lane] == ((lane == 0 || (mask & (1u << lane))) ?
                    work.input*17u + static_cast<unsigned>(lane) : 0u));
        }
        if (lanes == 4) {
            Rendezvous r;
            pool.begin(0b1110u, &r, Rendezvous::job);
            pool.finish();
            assert(r.arrived == 3);
        }
        pool.stop();
        pool.stop();
    }
    std::cout << "DSP lane pool: 36,000 block dispatches, sparse masks, concurrent rendezvous, restart OK\n";
}
