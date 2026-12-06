#include "propagation_delay.h"
#include <cstdlib>
#include <iostream>
#include <limits>

using namespace mediatool_env;
constexpr double pi = 3.14159265358979323846;
static void check(bool ok, const char* message) {
    if (!ok) { std::cerr << message << '\n'; std::abort(); }
}
static void impulses(const PropagationSincTable& table) {
    for (int rate : {16000, 44100, 48000, 96000}) {
        for (double distance : {0.0, 3.4, 34.0, 119.0, 120.0}) {
            PropagationDelay d;
            d.configure(rate);
            const int inputIndex = 127;
            const double expected = inputIndex + distance * rate / 340.0 + kPropagationKernelLatency;
            std::vector<float> signal;
            int block = 0;
            do {
                std::array<float,128> a{};
                if (block == 0) a[inputIndex] = 1;
                // Source geometry can change after removal. Pending arrival must not.
                d.process(a.data(), a.size(), block == 0 ? distance : 0.0, false, table);
                signal.insert(signal.end(), a.begin(), a.end());
                check(++block < rate, "tail failed to drain");
            } while (d.pending());
            const auto peak = std::max_element(signal.begin(), signal.end());
            check(std::abs((peak-signal.begin())-expected) <= 0.51, "wrong arrival time");
            double sum = 0;
            for (float v : signal) { check(std::isfinite(v), "nonfinite output"); sum += v; }
            check(std::abs(sum-1.0) < 0.0005, "impulse DC gain or tail lost");
            if (std::abs(expected-std::round(expected)) < 1e-6) {
                check(*peak == 1.0f, "integer delay changed sample");
            }
            std::array<float,512> silence{};
            check(!d.process(silence.data(), silence.size(), 120.0, true, table), "old impulse replayed");
            check(!d.pending(), "silence created false tail");
        }
    }
}
static void stationary(const PropagationSincTable& table) {
    constexpr int rate=48000, frames=512;
    const double delay=543.37;
    for (double f : {100.0,1000.0,8000.0,12000.0,16000.0,18000.0}) {
        PropagationDelay d;
        d.configure(rate);
        double error=0, energy=0;
        for (int b=0; b<100; ++b) {
            std::array<float,frames> a{};
            for (int i=0; i<frames; ++i) a[i]=std::sin(2*pi*f*(b*frames+i)/rate);
            d.process(a.data(),frames,delay*340.0/rate,false,table);
            if (b<4) continue;
            for (int i=0; i<frames; ++i) {
                const double expected=std::sin(2*pi*f*(b*frames+i-delay-kPropagationKernelLatency)/rate);
                error+=(a[i]-expected)*(a[i]-expected); energy+=expected*expected;
            }
        }
        const double relative=std::sqrt(error/energy);
        std::cout << "stationary_hz=" << f << " relative_rms=" << relative << '\n';
        check(relative<0.015,"fractional static frequency response error");
    }
}
static double motion(const PropagationSincTable& table, double velocity, bool doppler) {
    constexpr int rate=48000, frames=512, blocks=200;
    constexpr double f=1000.0;
    PropagationDelay d;
    d.configure(rate);
    float previous=0;
    std::vector<double> crossings;
    for(int b=0;b<blocks;++b) {
        std::array<float,frames> a{};
        for(int i=0;i<frames;++i) a[i]=std::sin(2*pi*f*(b*frames+i)/rate);
        d.process(a.data(),frames,10.0+velocity*(b*frames)/rate,doppler,table);
        for(int i=0;i<frames;++i) {
            const float v=a[i];
            check(std::isfinite(v)&&std::abs(v)<1.05,"motion output invalid");
            if(b>=40&&previous<0&&v>=0) crossings.push_back(b*frames+i-1+(-previous)/(v-previous));
            previous=v;
        }
    }
    check(crossings.size()>100,"motion output silent");
    return (crossings.size()-1)*rate/(crossings.back()-crossings.front());
}
static void motionAndReset(const PropagationSincTable& table) {
    for (double velocity : {-3.0,0.0,3.0,10.0}) {
        const double observed=motion(table,velocity,true);
        const double expected=1000.0*(1.0-velocity/340.0);
        std::cout << "velocity="<<velocity<<" expected_hz="<<expected<<" measured_hz="<<observed<<'\n';
        check(std::abs(observed-expected)<0.25,"Doppler frequency mismatch");
    }
    PropagationDelay d;
    d.configure(48000);
    // Constant input must have unity DC gain through both fixed and swept taps.
    for(int b=0;b<160;++b) {
        std::array<float,512> a{}; a.fill(.25f);
        const double distance=b<80 ? 1.0+0.005*b : (b<100 ? 20.0 : 2.0);
        d.process(a.data(),a.size(),distance,b>=120,table);
        if(b>=8 && b<80) for(float v:a) check(std::abs(v-.25f)<.0001f,"crossfade DC modulation");
        for(float v:a) check(std::isfinite(v)&&std::abs(v)<.51f,"teleport output invalid");
    }
    check(d.pending(),"lost active history");
    d.reset();
    std::array<float,512> a{};
    check(!d.process(a.data(),a.size(),120.0,true,table)&&!d.pending(),"reset leaked old samples");
}
int main() {
    const PropagationSincTable table;
    impulses(table);
    stationary(table);
    motionAndReset(table);
    std::cout<<"PASS: static/fractional delay, all room bounds, source removal, EOF, Doppler, crossfade and reset\n";
}
