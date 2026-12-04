#include <jni.h>
#include <android/log.h>
#include <phonon.h>

#include "headphone_eq.h"

#include <algorithm>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kTargetPeak = 0.89125094f; // -1.0 dBFS ceiling
constexpr float kSoftKneeThreshold = 0.80f;
constexpr float kBassCrossoverHz = 120.0f;
constexpr const char* kTag = "MediaToolRealtimeSpatial";

// 2nd-order biquad filter (cascaded in pairs for 4th-order Linkwitz-Riley crossover at 120 Hz).
struct Biquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = 0.0f;
        z2 = 0.0f;
    }

    void configureButterworthLowPass(float sampleRate, float cutoffHz) {
        const float w0 = 2.0f * kPi * cutoffHz / sampleRate;
        const float cosW0 = std::cos(w0);
        const float alpha = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + alpha;
        b0 = ((1.0f - cosW0) * 0.5f) / a0;
        b1 = (1.0f - cosW0) / a0;
        b2 = ((1.0f - cosW0) * 0.5f) / a0;
        a1 = (-2.0f * cosW0) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void configureButterworthHighPass(float sampleRate, float cutoffHz) {
        const float w0 = 2.0f * kPi * cutoffHz / sampleRate;
        const float cosW0 = std::cos(w0);
        const float alpha = std::sin(w0) / std::sqrt(2.0f);
        const float a0 = 1.0f + alpha;
        b0 = ((1.0f + cosW0) * 0.5f) / a0;
        b1 = -(1.0f + cosW0) / a0;
        b2 = ((1.0f + cosW0) * 0.5f) / a0;
        a1 = (-2.0f * cosW0) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    inline float process(float x) {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

struct LR4Crossover {
    Biquad lp1, lp2;
    Biquad hp1, hp2;

    void configure(float sampleRate, float cutoffHz) {
        lp1.configureButterworthLowPass(sampleRate, cutoffHz);
        lp2.configureButterworthLowPass(sampleRate, cutoffHz);
        hp1.configureButterworthHighPass(sampleRate, cutoffHz);
        hp2.configureButterworthHighPass(sampleRate, cutoffHz);
    }

    void reset() {
        lp1.reset();
        lp2.reset();
        hp1.reset();
        hp2.reset();
    }

    inline void split(float x, float& lowOut, float& highOut) {
        lowOut = lp2.process(lp1.process(x));
        highOut = hp2.process(hp1.process(x));
    }
};

// Zero-allocation fixed ring-buffer delay line to phase-align preserved bass with BRIR direct peak.
class FixedDelayLine {
public:
    void configure(int delaySamples) {
        delay_ = std::max(0, std::min(4096, delaySamples));
        buffer_.assign(static_cast<size_t>(delay_ + 1), 0.0f);
        writePos_ = 0;
    }

    void reset() {
        std::fill(buffer_.begin(), buffer_.end(), 0.0f);
        writePos_ = 0;
    }

    inline float process(float x) {
        if (delay_ <= 0) return x;
        const size_t size = buffer_.size();
        buffer_[writePos_] = x;
        const size_t readPos = (writePos_ + size - static_cast<size_t>(delay_)) % size;
        writePos_ = (writePos_ + 1u) % size;
        return buffer_[readPos];
    }

private:
    int delay_ = 0;
    size_t writePos_ = 0;
    std::vector<float> buffer_;
};

// Lightweight power-of-2 radix-2 FFT for real-time partitioned BRIR convolution.
class Radix2Fft {
public:
    void configure(int n) {
        n_ = n;
        bitRev_.assign(static_cast<size_t>(n), 0);
        int bits = 0;
        while ((1 << bits) < n) ++bits;
        for (int i = 0; i < n; ++i) {
            int rev = 0;
            int x = i;
            for (int b = 0; b < bits; ++b) {
                rev = (rev << 1) | (x & 1);
                x >>= 1;
            }
            bitRev_[static_cast<size_t>(i)] = rev;
        }
        cosTable_.resize(static_cast<size_t>(n / 2));
        sinTable_.resize(static_cast<size_t>(n / 2));
        for (int i = 0; i < n / 2; ++i) {
            const float angle = -2.0f * kPi * static_cast<float>(i) / static_cast<float>(n);
            cosTable_[static_cast<size_t>(i)] = std::cos(angle);
            sinTable_[static_cast<size_t>(i)] = std::sin(angle);
        }
    }

    void transform(float* re, float* im, bool inverse) const {
        for (int i = 0; i < n_; ++i) {
            const int j = bitRev_[static_cast<size_t>(i)];
            if (i < j) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }
        const float sign = inverse ? -1.0f : 1.0f;
        for (int len = 2; len <= n_; len <<= 1) {
            const int half = len >> 1;
            const int step = n_ / len;
            for (int i = 0; i < n_; i += len) {
                for (int j = 0; j < half; ++j) {
                    const int tw = j * step;
                    const float wr = cosTable_[static_cast<size_t>(tw)];
                    const float wi = sign * sinTable_[static_cast<size_t>(tw)];
                    const int u = i + j;
                    const int v = u + half;
                    const float tr = re[v] * wr - im[v] * wi;
                    const float ti = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - tr;
                    im[v] = im[u] - ti;
                    re[u] += tr;
                    im[u] += ti;
                }
            }
        }
        if (inverse) {
            const float invN = 1.0f / static_cast<float>(n_);
            for (int i = 0; i < n_; ++i) {
                re[i] *= invN;
                im[i] *= invN;
            }
        }
    }

    int size() const { return n_; }

private:
    int n_ = 0;
    std::vector<int> bitRev_;
    std::vector<float> cosTable_;
    std::vector<float> sinTable_;
};

// Uniformly Partitioned Overlap-Add True-Stereo (4-path: LL, LR, RL, RR) BRIR Convolver.
class TrueStereoBrirConvolver {
public:
    bool loadWav(const std::string& path, int targetSampleRate, int blockSize) {
        clear();
        if (path.empty() || blockSize <= 0) return false;

        std::ifstream file(path, std::ios::binary);
        if (!file) return false;

        char riff[12];
        file.read(riff, 12);
        if (!file || std::memcmp(riff, "RIFF", 4) != 0 || std::memcmp(riff + 8, "WAVE", 4) != 0) {
            return false;
        }

        uint16_t audioFormat = 0;
        uint16_t numChannels = 0;
        uint32_t sampleRate = 0;
        uint16_t bitsPerSample = 0;
        std::vector<uint8_t> pcmData;

        while (file.good()) {
            char chunkId[4];
            uint32_t chunkSize = 0;
            file.read(chunkId, 4);
            file.read(reinterpret_cast<char*>(&chunkSize), 4);
            if (!file) break;

            if (std::memcmp(chunkId, "fmt ", 4) == 0 && chunkSize >= 16) {
                std::vector<uint8_t> fmt(chunkSize);
                file.read(reinterpret_cast<char*>(fmt.data()), static_cast<std::streamsize>(chunkSize));
                if (!file) return false;
                std::memcpy(&audioFormat, fmt.data() + 0, 2);
                std::memcpy(&numChannels, fmt.data() + 2, 2);
                std::memcpy(&sampleRate, fmt.data() + 4, 4);
                std::memcpy(&bitsPerSample, fmt.data() + 14, 2);
                if (audioFormat == 0xFFFE && chunkSize >= 26) {
                    std::memcpy(&audioFormat, fmt.data() + 24, 2);
                }
            } else if (std::memcmp(chunkId, "data", 4) == 0) {
                const uint32_t safeBytes = std::min<uint32_t>(chunkSize, 16u * 1024u * 1024u);
                pcmData.resize(safeBytes);
                file.read(reinterpret_cast<char*>(pcmData.data()), static_cast<std::streamsize>(safeBytes));
                if (!file) return false;
                break;
            } else {
                file.seekg(static_cast<std::streamoff>(chunkSize), std::ios::cur);
            }
            if (chunkSize & 1u) file.seekg(1, std::ios::cur);
        }

        if (pcmData.empty() || sampleRate < 8000 || (numChannels != 2 && numChannels != 4)) {
            return false;
        }
        const int bytesPerSample = bitsPerSample / 8;
        if ((audioFormat != 1 && audioFormat != 3) ||
            (bytesPerSample != 2 && bytesPerSample != 3 && bytesPerSample != 4)) {
            return false;
        }

        const size_t frameStride = static_cast<size_t>(numChannels) * static_cast<size_t>(bytesPerSample);
        const size_t rawFrames = pcmData.size() / frameStride;
        if (rawFrames == 0) return false;

        std::vector<float> ch[4];
        for (int c = 0; c < 4; ++c) ch[c].assign(rawFrames, 0.0f);

        auto decodeSample = [&](const uint8_t* p) -> float {
            if (audioFormat == 3 && bytesPerSample == 4) {
                float v = 0.0f;
                std::memcpy(&v, p, 4);
                return std::isfinite(v) ? v : 0.0f;
            }
            if (audioFormat == 1 && bytesPerSample == 2) {
                int16_t s = 0;
                std::memcpy(&s, p, 2);
                return static_cast<float>(s) / 32768.0f;
            }
            if (audioFormat == 1 && bytesPerSample == 3) {
                int32_t s = (static_cast<int32_t>(p[0])) |
                            (static_cast<int32_t>(p[1]) << 8) |
                            (static_cast<int32_t>(static_cast<int8_t>(p[2])) << 16);
                return static_cast<float>(s) / 8388608.0f;
            }
            if (audioFormat == 1 && bytesPerSample == 4) {
                int32_t s = 0;
                std::memcpy(&s, p, 4);
                return static_cast<float>(s) / 2147483648.0f;
            }
            return 0.0f;
        };

        for (size_t f = 0; f < rawFrames; ++f) {
            const uint8_t* base = pcmData.data() + f * frameStride;
            if (numChannels == 4) {
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[1][f] = decodeSample(base + 1 * bytesPerSample);
                ch[2][f] = decodeSample(base + 2 * bytesPerSample);
                ch[3][f] = decodeSample(base + 3 * bytesPerSample);
            } else {
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[3][f] = decodeSample(base + 1 * bytesPerSample);
            }
        }

        if (static_cast<int>(sampleRate) != targetSampleRate) {
            const double ratio = static_cast<double>(targetSampleRate) / static_cast<double>(sampleRate);
            const size_t newFrames = std::max<size_t>(1, static_cast<size_t>(std::llround(rawFrames * ratio)));
            for (int c = 0; c < 4; ++c) {
                std::vector<float> resampled(newFrames, 0.0f);
                for (size_t i = 0; i < newFrames; ++i) {
                    const double srcPos = static_cast<double>(i) / ratio;
                    const size_t i0 = std::min(rawFrames - 1, static_cast<size_t>(srcPos));
                    const size_t i1 = std::min(rawFrames - 1, i0 + 1);
                    const float frac = static_cast<float>(srcPos - static_cast<double>(i0));
                    resampled[i] = ch[c][i0] * (1.0f - frac) + ch[c][i1] * frac;
                }
                ch[c].swap(resampled);
            }
        }

        const size_t maxFrames = static_cast<size_t>(targetSampleRate) * 5u / 2u;
        const size_t irFrames = std::min(ch[0].size(), maxFrames);

        // Measure direct-sound impulse peak delay (average of LL and RR) to phase-align preserved bass.
        size_t peakIdxL = 0, peakIdxR = 0;
        float peakValL = -1.0f, peakValR = -1.0f;
        const size_t searchLimit = std::min<size_t>(irFrames, 4096u);
        for (size_t i = 0; i < searchLimit; ++i) {
            const float aL = std::fabs(ch[0][i]);
            if (aL > peakValL) { peakValL = aL; peakIdxL = i; }
            const float aR = std::fabs(ch[3][i]);
            if (aR > peakValR) { peakValR = aR; peakIdxR = i; }
        }
        directDelaySamples_ = static_cast<int>((peakIdxL + peakIdxR) / 2u);

        blockSize_ = blockSize;
        fftSize_ = 1;
        while (fftSize_ < blockSize_ * 2) fftSize_ <<= 1;
        fft_.configure(fftSize_);

        numPartitions_ = static_cast<int>((irFrames + static_cast<size_t>(blockSize_) - 1u) / static_cast<size_t>(blockSize_));
        if (numPartitions_ <= 0) return false;

        std::vector<float> tmpRe(static_cast<size_t>(fftSize_), 0.0f);
        std::vector<float> tmpIm(static_cast<size_t>(fftSize_), 0.0f);

        for (int c = 0; c < 4; ++c) {
            irRe_[c].assign(static_cast<size_t>(numPartitions_) * static_cast<size_t>(fftSize_), 0.0f);
            irIm_[c].assign(static_cast<size_t>(numPartitions_) * static_cast<size_t>(fftSize_), 0.0f);
            for (int p = 0; p < numPartitions_; ++p) {
                std::fill(tmpRe.begin(), tmpRe.end(), 0.0f);
                std::fill(tmpIm.begin(), tmpIm.end(), 0.0f);
                const size_t start = static_cast<size_t>(p) * static_cast<size_t>(blockSize_);
                const size_t copyLen = std::min<size_t>(static_cast<size_t>(blockSize_), irFrames - start);
                for (size_t i = 0; i < copyLen; ++i) tmpRe[i] = ch[c][start + i];
                fft_.transform(tmpRe.data(), tmpIm.data(), false);
                const size_t dstOff = static_cast<size_t>(p) * static_cast<size_t>(fftSize_);
                std::copy(tmpRe.begin(), tmpRe.end(), irRe_[c].begin() + static_cast<std::ptrdiff_t>(dstOff));
                std::copy(tmpIm.begin(), tmpIm.end(), irIm_[c].begin() + static_cast<std::ptrdiff_t>(dstOff));
            }
        }

        for (int chIdx = 0; chIdx < 2; ++chIdx) {
            fdlRe_[chIdx].assign(static_cast<size_t>(numPartitions_) * static_cast<size_t>(fftSize_), 0.0f);
            fdlIm_[chIdx].assign(static_cast<size_t>(numPartitions_) * static_cast<size_t>(fftSize_), 0.0f);
            overlap_[chIdx].assign(static_cast<size_t>(blockSize_), 0.0f);
        }
        accumRe_[0].assign(static_cast<size_t>(fftSize_), 0.0f);
        accumIm_[0].assign(static_cast<size_t>(fftSize_), 0.0f);
        accumRe_[1].assign(static_cast<size_t>(fftSize_), 0.0f);
        accumIm_[1].assign(static_cast<size_t>(fftSize_), 0.0f);
        fdlPos_ = 0;
        loaded_ = true;
        return true;
    }

    void reset() {
        if (!loaded_) return;
        for (int chIdx = 0; chIdx < 2; ++chIdx) {
            std::fill(fdlRe_[chIdx].begin(), fdlRe_[chIdx].end(), 0.0f);
            std::fill(fdlIm_[chIdx].begin(), fdlIm_[chIdx].end(), 0.0f);
            std::fill(overlap_[chIdx].begin(), overlap_[chIdx].end(), 0.0f);
        }
        fdlPos_ = 0;
    }

    void clear() {
        loaded_ = false;
        numPartitions_ = 0;
        fdlPos_ = 0;
        directDelaySamples_ = 0;
    }

    bool isLoaded() const { return loaded_; }
    int directDelaySamples() const { return directDelaySamples_; }

    void processBlock(const float* inL, const float* inR, float* outL, float* outR) {
        if (!loaded_) {
            std::copy(inL, inL + blockSize_, outL);
            std::copy(inR, inR + blockSize_, outR);
            return;
        }

        const size_t slotOff = static_cast<size_t>(fdlPos_) * static_cast<size_t>(fftSize_);
        float* curLRe = fdlRe_[0].data() + slotOff;
        float* curLIm = fdlIm_[0].data() + slotOff;
        float* curRRe = fdlRe_[1].data() + slotOff;
        float* curRIm = fdlIm_[1].data() + slotOff;

        std::copy(inL, inL + blockSize_, curLRe);
        std::fill(curLRe + blockSize_, curLRe + fftSize_, 0.0f);
        std::fill(curLIm, curLIm + fftSize_, 0.0f);
        fft_.transform(curLRe, curLIm, false);

        std::copy(inR, inR + blockSize_, curRRe);
        std::fill(curRRe + blockSize_, curRRe + fftSize_, 0.0f);
        std::fill(curRIm, curRIm + fftSize_, 0.0f);
        fft_.transform(curRRe, curRIm, false);

        std::fill(accumRe_[0].begin(), accumRe_[0].end(), 0.0f);
        std::fill(accumIm_[0].begin(), accumIm_[0].end(), 0.0f);
        std::fill(accumRe_[1].begin(), accumRe_[1].end(), 0.0f);
        std::fill(accumIm_[1].begin(), accumIm_[1].end(), 0.0f);

        for (int p = 0; p < numPartitions_; ++p) {
            int fdlIdx = fdlPos_ - p;
            if (fdlIdx < 0) fdlIdx += numPartitions_;
            const size_t fOff = static_cast<size_t>(fdlIdx) * static_cast<size_t>(fftSize_);
            const size_t hOff = static_cast<size_t>(p) * static_cast<size_t>(fftSize_);

            const float* xLRe = fdlRe_[0].data() + fOff;
            const float* xLIm = fdlIm_[0].data() + fOff;
            const float* xRRe = fdlRe_[1].data() + fOff;
            const float* xRIm = fdlIm_[1].data() + fOff;

            const float* hLLRe = irRe_[0].data() + hOff;
            const float* hLLIm = irIm_[0].data() + hOff;
            const float* hLRRe = irRe_[1].data() + hOff;
            const float* hLRIm = irIm_[1].data() + hOff;
            const float* hRLRe = irRe_[2].data() + hOff;
            const float* hRLIm = irIm_[2].data() + hOff;
            const float* hRRRe = irRe_[3].data() + hOff;
            const float* hRRIm = irIm_[3].data() + hOff;

            float* yLRe = accumRe_[0].data();
            float* yLIm = accumIm_[0].data();
            float* yRRe = accumRe_[1].data();
            float* yRIm = accumIm_[1].data();

            for (int k = 0; k < fftSize_; ++k) {
                const float xlR = xLRe[k], xlI = xLIm[k];
                const float xrR = xRRe[k], xrI = xRIm[k];
                yLRe[k] += (xlR * hLLRe[k] - xlI * hLLIm[k]) + (xrR * hRLRe[k] - xrI * hRLIm[k]);
                yLIm[k] += (xlR * hLLIm[k] + xlI * hLLRe[k]) + (xrR * hRLIm[k] + xrI * hRLRe[k]);
                yRRe[k] += (xlR * hLRRe[k] - xlI * hLRIm[k]) + (xrR * hRRRe[k] - xrI * hRRIm[k]);
                yRIm[k] += (xlR * hLRIm[k] + xlI * hLRRe[k]) + (xrR * hRRIm[k] + xrI * hRRRe[k]);
            }
        }

        fft_.transform(accumRe_[0].data(), accumIm_[0].data(), true);
        fft_.transform(accumRe_[1].data(), accumIm_[1].data(), true);

        for (int i = 0; i < blockSize_; ++i) {
            outL[i] = accumRe_[0][static_cast<size_t>(i)] + overlap_[0][static_cast<size_t>(i)];
            outR[i] = accumRe_[1][static_cast<size_t>(i)] + overlap_[1][static_cast<size_t>(i)];
            overlap_[0][static_cast<size_t>(i)] = accumRe_[0][static_cast<size_t>(i + blockSize_)];
            overlap_[1][static_cast<size_t>(i)] = accumRe_[1][static_cast<size_t>(i + blockSize_)];
        }

        fdlPos_ = (fdlPos_ + 1) % numPartitions_;
    }

private:
    bool loaded_ = false;
    int blockSize_ = 512;
    int fftSize_ = 1024;
    int numPartitions_ = 0;
    int fdlPos_ = 0;
    int directDelaySamples_ = 0;
    Radix2Fft fft_;
    std::vector<float> irRe_[4];
    std::vector<float> irIm_[4];
    std::vector<float> fdlRe_[2];
    std::vector<float> fdlIm_[2];
    std::vector<float> overlap_[2];
    std::vector<float> accumRe_[2];
    std::vector<float> accumIm_[2];
};

struct RoomGeometrySpec {
    float frontWidthM;
    float rearWidthM;
    float lengthM;
    float frontHeightM;
    float rearHeightM;
    float irDurationSec;
    IPLMaterial wallMaterial;
    IPLMaterial floorMaterial;
    IPLMaterial ceilingMaterial;
};

RoomGeometrySpec roomPresetSpec(int preset) {
    switch (preset) {
        case 1: // STUDIO
            return RoomGeometrySpec{
                4.6f, 5.8f, 4.8f, 2.7f, 3.2f, 0.9f,
                IPLMaterial{{0.24f, 0.36f, 0.50f}, 0.55f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.20f, 0.45f, 0.65f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.32f, 0.52f, 0.68f}, 0.60f, {0.0f, 0.0f, 0.0f}},
            };
        case 2: // LIVING_ROOM
            return RoomGeometrySpec{
                6.8f, 7.6f, 5.8f, 3.0f, 3.25f, 1.3f,
                IPLMaterial{{0.14f, 0.22f, 0.30f}, 0.45f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.18f, 0.38f, 0.55f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.12f, 0.18f, 0.24f}, 0.38f, {0.0f, 0.0f, 0.0f}},
            };
        case 3: // CONCERT_HALL
            return RoomGeometrySpec{
                14.5f, 18.0f, 15.0f, 7.2f, 8.8f, 2.0f,
                IPLMaterial{{0.10f, 0.12f, 0.18f}, 0.60f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.14f, 0.20f, 0.26f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.08f, 0.10f, 0.16f}, 0.60f, {0.0f, 0.0f, 0.0f}},
            };
        default: // OFF
            return RoomGeometrySpec{
                4.6f, 5.8f, 4.8f, 2.7f, 3.2f, 0.8f,
                IPLMaterial{{0.25f, 0.35f, 0.45f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
                IPLMaterial{{0.25f, 0.45f, 0.60f}, 0.50f, {0.0f, 0.0f, 0.0f}},
            };
    }
}

inline float clampFinite(float v, float lo, float hi, float fallback) {
    if (!std::isfinite(v)) return fallback;
    return std::max(lo, std::min(hi, v));
}

inline IPLVector3 directionFromAngles(float azimuthDeg, float elevationDeg) {
    const float az = azimuthDeg * kPi / 180.0f;
    const float el = elevationDeg * kPi / 180.0f;
    const float h = std::cos(el);
    const float x = h * std::sin(az);
    const float y = std::sin(el);
    const float z = -h * std::cos(az);
    const float len = std::sqrt(x * x + y * y + z * z);
    if (!std::isfinite(len) || len < 1e-6f) return IPLVector3{0.0f, 0.0f, -1.0f};
    return IPLVector3{x / len, y / len, z / len};
}

inline float softLimitSample(float s) {
    if (!std::isfinite(s)) return 0.0f;
    const float absS = std::fabs(s);
    if (absS <= kSoftKneeThreshold) return s;
    const float headroom = kTargetPeak - kSoftKneeThreshold;
    const float excess = (absS - kSoftKneeThreshold) / headroom;
    const float limited = kSoftKneeThreshold + headroom * std::tanh(excess);
    return std::copysign(limited, s);
}

std::string fromJString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* raw = env->GetStringUTFChars(value, nullptr);
    if (!raw) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(value, raw);
    return out;
}

void steamLogCallback(IPLLogLevel level, const char* msg) {
    int prio = ANDROID_LOG_INFO;
    if (level == IPL_LOGLEVEL_WARNING) prio = ANDROID_LOG_WARN;
    if (level == IPL_LOGLEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    if (level == IPL_LOGLEVEL_DEBUG) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, kTag, "%s", msg ? msg : "");
}

struct SoundstageParams {
    bool enabled = true;
    float widthPercent = 100.0f;
    float elevationDeg = 0.0f;
    float azimuthDeg = 0.0f;
    float distanceM = 1.5f;
    int roomPreset = 1;
    float roomWet = 0.25f;
    bool preserveBass = true;
    int hoaOrder = 2;
};

class RealtimeSpatialSession {
public:
    RealtimeSpatialSession(
        int sampleRate,
        int frameSize,
        const std::string& sofaPath,
        const std::string& brirPath,
        bool asyncSimulation
    )
        : sampleRate_(std::max(8000, sampleRate)),
          frameSize_(std::max(128, frameSize)),
          sofaPath_(sofaPath),
          brirPath_(brirPath),
          asyncSimulation_(asyncSimulation) {}

    ~RealtimeSpatialSession() { destroy(); }

    bool init(std::string& errorOut) {
        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        ctxSettings.logCallback = steamLogCallback;
        ctxSettings.simdLevel = IPL_SIMDLEVEL_NEON;
        if (iplContextCreate(&ctxSettings, &context_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không khởi tạo được Steam Audio context";
            return false;
        }

        audioSettings_.samplingRate = sampleRate_;
        audioSettings_.frameSize = frameSize_;

        if (!createHrtf(sofaPath_, errorOut)) {
            destroy();
            return false;
        }

        IPLBinauralEffectSettings binSettings{};
        binSettings.hrtf = hrtf_;
        if (iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &leftBinaural_) != IPL_STATUS_SUCCESS ||
            iplBinauralEffectCreate(context_, &audioSettings_, &binSettings, &rightBinaural_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không tạo được IPLBinauralEffect";
            destroy();
            return false;
        }

        const int maxOrder = 3;
        const int maxHoaChannels = (maxOrder + 1) * (maxOrder + 1);
        const int maxIrSize = static_cast<int>(std::ceil(2.0f * static_cast<float>(sampleRate_)));

        if (iplAudioBufferAllocate(context_, 1, frameSize_, &leftMonoIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 1, frameSize_, &rightMonoIn_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &leftBinauralOut_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &rightBinauralOut_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaChannels, frameSize_, &hoaBufferL_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaChannels, frameSize_, &hoaBufferR_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, maxHoaChannels, frameSize_, &hoaSumBuffer_) != IPL_STATUS_SUCCESS ||
            iplAudioBufferAllocate(context_, 2, frameSize_, &roomBinauralOut_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không cấp phát được bộ đệm âm thanh Steam Audio";
            destroy();
            return false;
        }
        buffersAllocated_ = true;

        // HOA room simulation is non-fatal so direct binaural + BRIR + AutoEQ never silently bypass.
        roomSimAvailable_ = initRoomSimulation(maxOrder, maxHoaChannels, maxIrSize);
        if (!roomSimAvailable_) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "HOA room simulation unavailable; continuing with direct binaural/BRIR");
        }

        // Pre-allocate all audio-thread scratch buffers (zero heap allocation in callback).
        crossoverL_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        crossoverR_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        bassL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        bassR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        brirOutL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        brirOutR_.assign(static_cast<size_t>(frameSize_), 0.0f);

        if (!brirPath_.empty()) {
            if (brirConvolver_.loadWav(brirPath_, sampleRate_, frameSize_)) {
                bassDelayL_.configure(brirConvolver_.directDelaySamples());
                bassDelayR_.configure(brirConvolver_.directDelaySamples());
            } else {
                __android_log_print(ANDROID_LOG_WARN, kTag, "BRIR load failed, falling back to HOA room");
                bassDelayL_.configure(0);
                bassDelayR_.configure(0);
            }
        } else {
            bassDelayL_.configure(0);
            bassDelayR_.configure(0);
        }

        if (roomSimAvailable_) {
            runRoomSimulationAndSwap(params_);
            if (asyncSimulation_) {
                simThread_ = std::thread(&RealtimeSpatialSession::simulationWorkerLoop, this);
            }
        }

        initialized_ = true;
        return true;
    }

    void updateParams(const SoundstageParams& next) {
        bool roomChanged = false;
        {
            std::lock_guard<std::mutex> lock(audioMutex_);
            roomChanged =
                next.roomPreset != params_.roomPreset ||
                next.hoaOrder != params_.hoaOrder ||
                std::fabs(next.widthPercent - params_.widthPercent) > 3.0f ||
                std::fabs(next.distanceM - params_.distanceM) > 0.08f ||
                std::fabs(next.azimuthDeg - params_.azimuthDeg) > 2.0f ||
                std::fabs(next.elevationDeg - params_.elevationDeg) > 2.0f;
            params_ = next;
        }
        if (initialized_ && roomSimAvailable_ && roomChanged && next.roomPreset > 0 && !brirConvolver_.isLoaded()) {
            if (asyncSimulation_) {
                {
                    std::lock_guard<std::mutex> simLock(simMutex_);
                    pendingSimParams_ = next;
                    simDirty_ = true;
                }
                simCv_.notify_one();
            } else {
                runRoomSimulationAndSwap(next);
            }
        }
    }

    void setHeadphoneEq(float preampDb, const int* types, const float* freqs, const float* gains, const float* qs, int count) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        headphoneEq_.configure(static_cast<float>(sampleRate_), preampDb, types, freqs, gains, qs, count);
    }

    void reset() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        headphoneEq_.reset();
        crossoverL_.reset();
        crossoverR_.reset();
        bassDelayL_.reset();
        bassDelayR_.reset();
        airStateL_ = 0.0f;
        airStateR_ = 0.0f;
        brirConvolver_.reset();
        if (leftBinaural_) iplBinauralEffectReset(leftBinaural_);
        if (rightBinaural_) iplBinauralEffectReset(rightBinaural_);
        if (reflectionEffectL_) iplReflectionEffectReset(reflectionEffectL_);
        if (reflectionEffectR_) iplReflectionEffectReset(reflectionEffectR_);
        if (ambiBinaural_) iplAmbisonicsBinauralEffectReset(ambiBinaural_);
        wetMixEnvelope_ = params_.enabled ? 1.0f : 0.0f;
    }

    void processInterleaved(const float* input, float* output, int numFrames) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || numFrames <= 0) {
            if (input && output && numFrames > 0) {
                std::copy(input, input + static_cast<size_t>(numFrames) * 2u, output);
            }
            return;
        }

        int offset = 0;
        while (offset < numFrames) {
            const int chunk = std::min(frameSize_, numFrames - offset);
            processBlockLocked(
                input + static_cast<size_t>(offset) * 2u,
                output + static_cast<size_t>(offset) * 2u,
                chunk
            );
            offset += chunk;
        }
    }

    int sampleRate() const { return sampleRate_; }
    int frameSize() const { return frameSize_; }
    bool hasTail() const { return brirConvolver_.isLoaded() || params_.roomPreset > 0; }

private:
    void simulationWorkerLoop() {
        while (true) {
            SoundstageParams jobParams{};
            {
                std::unique_lock<std::mutex> lock(simMutex_);
                simCv_.wait(lock, [this]() { return simStop_ || simDirty_; });
                if (simStop_) return;
                jobParams = pendingSimParams_;
                simDirty_ = false;
            }
            // Run heavy ray-tracing completely off the audio thread without holding audioMutex_.
            runRoomSimulationAndSwap(jobParams);
        }
    }

    bool initRoomSimulation(int maxOrder, int maxHoaChannels, int maxIrSize) {
        IPLReflectionEffectSettings reflSettings{};
        reflSettings.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        reflSettings.irSize = maxIrSize;
        reflSettings.numChannels = maxHoaChannels;
        if (iplReflectionEffectCreate(context_, &audioSettings_, &reflSettings, &reflectionEffectL_) != IPL_STATUS_SUCCESS ||
            iplReflectionEffectCreate(context_, &audioSettings_, &reflSettings, &reflectionEffectR_) != IPL_STATUS_SUCCESS) {
            return false;
        }

        IPLAmbisonicsBinauralEffectSettings ambiSettings{};
        ambiSettings.hrtf = hrtf_;
        ambiSettings.maxOrder = maxOrder;
        if (iplAmbisonicsBinauralEffectCreate(context_, &audioSettings_, &ambiSettings, &ambiBinaural_) != IPL_STATUS_SUCCESS) {
            return false;
        }

        IPLSceneSettings sceneSettings{};
        sceneSettings.type = IPL_SCENETYPE_DEFAULT;
        if (iplSceneCreate(context_, &sceneSettings, &scene_) != IPL_STATUS_SUCCESS) {
            return false;
        }

        IPLSimulationSettings simSettings{};
        simSettings.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        simSettings.sceneType = IPL_SCENETYPE_DEFAULT;
        simSettings.reflectionType = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        simSettings.maxNumOcclusionSamples = 1;
        simSettings.maxNumRays = 2048;
        simSettings.numDiffuseSamples = 32;
        simSettings.maxDuration = 2.0f;
        simSettings.maxOrder = maxOrder;
        simSettings.maxNumSources = 4;
        simSettings.numThreads = 2;
        simSettings.rayBatchSize = 1;
        simSettings.samplingRate = sampleRate_;
        simSettings.frameSize = frameSize_;
        if (iplSimulatorCreate(context_, &simSettings, &simulator_) != IPL_STATUS_SUCCESS) {
            return false;
        }

        IPLSourceSettings srcSettings{};
        srcSettings.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        if (iplSourceCreate(simulator_, &srcSettings, &roomSourceL_) != IPL_STATUS_SUCCESS ||
            iplSourceCreate(simulator_, &srcSettings, &roomSourceR_) != IPL_STATUS_SUCCESS) {
            return false;
        }
        iplSourceAdd(roomSourceL_, simulator_);
        iplSourceAdd(roomSourceR_, simulator_);
        return true;
    }

    bool createHrtf(const std::string& sofaPath, std::string& errorOut) {
        IPLHRTFSettings hrtfSettings{};
        hrtfSettings.volume = 1.0f;
        hrtfSettings.normType = IPL_HRTFNORMTYPE_RMS;
        if (!sofaPath.empty()) {
            hrtfSettings.type = IPL_HRTFTYPE_SOFA;
            hrtfSettings.sofaFileName = sofaPath.c_str();
            if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) == IPL_STATUS_SUCCESS) {
                return true;
            }
            __android_log_print(ANDROID_LOG_WARN, kTag, "SOFA load failed, falling back to built-in HRTF");
        }
        hrtfSettings.type = IPL_HRTFTYPE_DEFAULT;
        hrtfSettings.sofaFileName = nullptr;
        if (iplHRTFCreate(context_, &audioSettings_, &hrtfSettings, &hrtf_) != IPL_STATUS_SUCCESS) {
            errorOut = "Không khởi tạo được HRTF";
            return false;
        }
        return true;
    }

    void runRoomSimulationAndSwap(const SoundstageParams& p) {
        if (!scene_ || !simulator_ || !roomSourceL_ || !roomSourceR_) return;
        const RoomGeometrySpec spec = roomPresetSpec(p.roomPreset);

        if (roomMesh_) {
            iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
            roomMesh_ = nullptr;
        }

        const float hfx = spec.frontWidthM * 0.5f;
        const float hrx = spec.rearWidthM * 0.5f;
        const float hz = spec.lengthM * 0.5f;
        const float floorY = -1.35f;
        const float frontCeilY = floorY + spec.frontHeightM;
        const float rearCeilY = floorY + spec.rearHeightM;

        IPLVector3 vertices[8] = {
            {-hfx, floorY, -hz}, {hfx, floorY, -hz}, {hrx, floorY, hz}, {-hrx, floorY, hz},
            {-hfx, frontCeilY, -hz}, {hfx, frontCeilY, -hz}, {hrx, rearCeilY, hz}, {-hrx, rearCeilY, hz},
        };
        IPLTriangle triangles[12] = {
            {{0, 1, 2}}, {{0, 2, 3}},
            {{4, 6, 5}}, {{4, 7, 6}},
            {{0, 5, 1}}, {{0, 4, 5}},
            {{2, 7, 3}}, {{2, 6, 7}},
            {{3, 4, 0}}, {{3, 7, 4}},
            {{1, 6, 2}}, {{1, 5, 6}},
        };
        IPLint32 materialIndices[12] = {1, 1, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0};
        IPLMaterial materials[3] = {spec.wallMaterial, spec.floorMaterial, spec.ceilingMaterial};

        IPLStaticMeshSettings meshSettings{};
        meshSettings.numVertices = 8;
        meshSettings.numTriangles = 12;
        meshSettings.numMaterials = 3;
        meshSettings.vertices = vertices;
        meshSettings.triangles = triangles;
        meshSettings.materialIndices = materialIndices;
        meshSettings.materials = materials;

        if (iplStaticMeshCreate(scene_, &meshSettings, &roomMesh_) != IPL_STATUS_SUCCESS) {
            std::lock_guard<std::mutex> lock(audioMutex_);
            hasValidRoomIr_ = false;
            return;
        }
        iplStaticMeshAdd(roomMesh_, scene_);
        iplSceneCommit(scene_);
        iplSimulatorSetScene(simulator_, scene_);

        const int clampedOrder = std::max(1, std::min(3, p.hoaOrder));
        IPLSimulationSharedInputs shared{};
        shared.listener.right = IPLVector3{1.0f, 0.0f, 0.0f};
        shared.listener.up = IPLVector3{0.0f, 1.0f, 0.0f};
        shared.listener.ahead = IPLVector3{0.0f, 0.0f, -1.0f};
        shared.listener.origin = IPLVector3{0.0f, 0.0f, 0.0f};
        shared.numRays = clampedOrder >= 3 ? 2048 : 1024;
        shared.numBounces = 8;
        shared.duration = spec.irDurationSec;
        shared.order = clampedOrder;
        shared.irradianceMinDistance = 1.0f;
        iplSimulatorSetSharedInputs(simulator_, IPL_SIMULATIONFLAGS_REFLECTIONS, &shared);

        const float widthNorm = clampFinite(p.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float halfAngleDeg = std::min(85.0f, 48.0f * widthNorm);
        const float clampedDist = std::min(p.distanceM, std::min(hfx, hz) * 0.85f);
        const float maxCeilY = std::min(frontCeilY, rearCeilY) - 0.2f;

        auto configureSpeakerSource = [&](IPLSource src, float azDeg) {
            const IPLVector3 dir = directionFromAngles(azDeg, p.elevationDeg);
            IPLSimulationInputs srcInputs{};
            srcInputs.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
            srcInputs.source.right = IPLVector3{1.0f, 0.0f, 0.0f};
            srcInputs.source.up = IPLVector3{0.0f, 1.0f, 0.0f};
            srcInputs.source.ahead = IPLVector3{0.0f, 0.0f, -1.0f};
            srcInputs.source.origin = IPLVector3{
                dir.x * clampedDist,
                std::max(floorY + 0.2f, std::min(maxCeilY, dir.y * clampedDist)),
                dir.z * clampedDist,
            };
            srcInputs.reverbScale[0] = 1.0f;
            srcInputs.reverbScale[1] = 1.0f;
            srcInputs.reverbScale[2] = 0.88f;
            srcInputs.hybridReverbTransitionTime = 0.5f;
            srcInputs.hybridReverbOverlapPercent = 0.25f;
            srcInputs.baked = IPL_FALSE;
            iplSourceSetInputs(src, IPL_SIMULATIONFLAGS_REFLECTIONS, &srcInputs);
        };

        configureSpeakerSource(roomSourceL_, p.azimuthDeg - halfAngleDeg);
        configureSpeakerSource(roomSourceR_, p.azimuthDeg + halfAngleDeg);
        iplSimulatorCommit(simulator_);
        iplSimulatorRunReflections(simulator_);

        const int hoaChannels = (clampedOrder + 1) * (clampedOrder + 1);
        IPLSimulationOutputs outL{};
        IPLSimulationOutputs outR{};
        iplSourceGetOutputs(roomSourceL_, IPL_SIMULATIONFLAGS_REFLECTIONS, &outL);
        iplSourceGetOutputs(roomSourceR_, IPL_SIMULATIONFLAGS_REFLECTIONS, &outR);

        outL.reflections.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        outL.reflections.numChannels = hoaChannels;
        outR.reflections.type = IPL_REFLECTIONEFFECTTYPE_HYBRID;
        outR.reflections.numChannels = hoaChannels;

        // Brief microsecond swap into audio thread.
        std::lock_guard<std::mutex> lock(audioMutex_);
        lastReflectionParamsL_ = outL.reflections;
        lastReflectionParamsR_ = outR.reflections;
        lastHoaOrder_ = clampedOrder;
        hasValidRoomIr_ = true;
    }

    void processBlockLocked(const float* inInterleaved, float* outInterleaved, int count) {
        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));

        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float sideGain = widthNorm <= 1.0f ? widthNorm : (1.0f + (widthNorm - 1.0f) * 1.6f);
        const float distM = clampFinite(params_.distanceM, 0.5f, 4.0f, 1.5f);
        const float distExcess = std::max(0.0f, distM - 1.0f);
        const float distAtten = 1.0f / (1.0f + 0.28f * distExcess);
        // 1-pole high-frequency air-absorption low-pass: 18 kHz near -> ~4.5 kHz at 4.0 m.
        const float airCutoffHz = std::max(4500.0f, 18000.0f - distExcess * 4500.0f);
        const float airAlpha = 1.0f - std::exp(-2.0f * kPi * airCutoffHz / static_cast<float>(sampleRate_));
        const bool useBrir = brirConvolver_.isLoaded();

        // Smooth equal-power stereo balance for BRIR mode when user nudges Left/Right slider.
        const float panNorm = clampFinite(params_.azimuthDeg, -90.0f, 90.0f, 0.0f) / 90.0f;
        const float panAngle = (panNorm + 1.0f) * (kPi * 0.25f); // 0..pi/2
        const float brirGainL = useBrir ? std::cos(panAngle) * 1.41421356f : 1.0f;
        const float brirGainR = useBrir ? std::sin(panAngle) * 1.41421356f : 1.0f;

        for (int i = 0; i < frameSize_; ++i) {
            if (i < count) {
                const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                float procL = rawL;
                float procR = rawR;
                if (params_.preserveBass) {
                    float bL = 0.0f, bR = 0.0f;
                    crossoverL_.split(rawL, bL, procL);
                    crossoverR_.split(rawR, bR, procR);
                    bassL_[static_cast<size_t>(i)] = useBrir ? bassDelayL_.process(bL) : bL;
                    bassR_[static_cast<size_t>(i)] = useBrir ? bassDelayR_.process(bR) : bR;
                }
                airStateL_ += airAlpha * (procL - airStateL_);
                airStateR_ += airAlpha * (procR - airStateR_);
                const float filtL = distExcess > 0.05f ? airStateL_ : procL;
                const float filtR = distExcess > 0.05f ? airStateR_ : procR;
                const float mid = 0.5f * (filtL + filtR);
                const float side = 0.5f * (filtL - filtR) * sideGain;
                leftMonoIn_.data[0][i] = (mid + side) * distAtten * brirGainL;
                rightMonoIn_.data[0][i] = (mid - side) * distAtten * brirGainR;
            } else {
                leftMonoIn_.data[0][i] = 0.0f;
                rightMonoIn_.data[0][i] = 0.0f;
            }
        }

        if (useBrir) {
            brirConvolver_.processBlock(
                leftMonoIn_.data[0],
                rightMonoIn_.data[0],
                brirOutL_.data(),
                brirOutR_.data()
            );
            for (int i = 0; i < count; ++i) {
                if (wetMixEnvelope_ < targetWet) {
                    wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
                } else if (wetMixEnvelope_ > targetWet) {
                    wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
                }
                const float dryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float dryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                float spL = brirOutL_[static_cast<size_t>(i)];
                float spR = brirOutR_[static_cast<size_t>(i)];
                if (params_.preserveBass) {
                    spL += bassL_[static_cast<size_t>(i)];
                    spR += bassR_[static_cast<size_t>(i)];
                }
                float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
                float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
                headphoneEq_.processStereo(outL, outR);
                outInterleaved[i * 2] = softLimitSample(outL);
                outInterleaved[i * 2 + 1] = softLimitSample(outR);
            }
            return;
        }

        const float halfAngleDeg = std::min(85.0f, 48.0f * widthNorm);
        IPLBinauralEffectParams leftParams{};
        leftParams.direction = directionFromAngles(params_.azimuthDeg - halfAngleDeg, params_.elevationDeg);
        leftParams.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        leftParams.spatialBlend = 1.0f;
        leftParams.hrtf = hrtf_;
        leftParams.peakDelays = nullptr;

        IPLBinauralEffectParams rightParams = leftParams;
        rightParams.direction = directionFromAngles(params_.azimuthDeg + halfAngleDeg, params_.elevationDeg);

        iplBinauralEffectApply(leftBinaural_, &leftParams, &leftMonoIn_, &leftBinauralOut_);
        iplBinauralEffectApply(rightBinaural_, &rightParams, &rightMonoIn_, &rightBinauralOut_);

        const bool applyRoom = roomSimAvailable_ && params_.roomPreset > 0 && params_.roomWet > 0.001f && hasValidRoomIr_;
        if (applyRoom) {
            iplReflectionEffectApply(reflectionEffectL_, &lastReflectionParamsL_, &leftMonoIn_, &hoaBufferL_, nullptr);
            iplReflectionEffectApply(reflectionEffectR_, &lastReflectionParamsR_, &rightMonoIn_, &hoaBufferR_, nullptr);
            const int hoaCh = (lastHoaOrder_ + 1) * (lastHoaOrder_ + 1);
            for (int c = 0; c < hoaCh; ++c) {
                float* dst = hoaSumBuffer_.data[c];
                const float* srcL = hoaBufferL_.data[c];
                const float* srcR = hoaBufferR_.data[c];
                for (int i = 0; i < frameSize_; ++i) {
                    dst[i] = 0.70710678f * (srcL[i] + srcR[i]);
                }
            }
            IPLAmbisonicsBinauralEffectParams ambiParams{};
            ambiParams.hrtf = hrtf_;
            ambiParams.order = lastHoaOrder_;
            iplAmbisonicsBinauralEffectApply(ambiBinaural_, &ambiParams, &hoaSumBuffer_, &roomBinauralOut_);
        }

        // Physical ray-traced 1/r^2 IRs sit ~18-24 dB below direct sound; apply makeup gain and
        // inverse distance compensation so moving farther away lowers direct-to-reverberant ratio.
        const float distWetBoost = (1.0f / std::max(0.35f, distAtten)) * (1.0f + 0.35f * distExcess);
        const float wetRoomGain = applyRoom ? clampFinite(params_.roomWet, 0.0f, 1.0f, 0.25f) * 4.2f * distWetBoost : 0.0f;
        const float directScale = 0.85f;

        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) {
                wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            } else if (wetMixEnvelope_ > targetWet) {
                wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
            }

            const float dryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float dryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;

            float spL = directScale * (leftBinauralOut_.data[0][i] + rightBinauralOut_.data[0][i]);
            float spR = directScale * (leftBinauralOut_.data[1][i] + rightBinauralOut_.data[1][i]);
            if (applyRoom) {
                spL += wetRoomGain * roomBinauralOut_.data[0][i];
                spR += wetRoomGain * roomBinauralOut_.data[1][i];
            }
            if (params_.preserveBass) {
                spL += bassL_[static_cast<size_t>(i)];
                spR += bassR_[static_cast<size_t>(i)];
            }

            float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
            float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
            headphoneEq_.processStereo(outL, outR);
            outInterleaved[i * 2] = softLimitSample(outL);
            outInterleaved[i * 2 + 1] = softLimitSample(outR);
        }
    }

    void destroy() {
        // Stop background simulation worker BEFORE releasing Steam Audio objects.
        if (simThread_.joinable()) {
            {
                std::lock_guard<std::mutex> lock(simMutex_);
                simStop_ = true;
            }
            simCv_.notify_one();
            simThread_.join();
        }

        std::lock_guard<std::mutex> lock(audioMutex_);
        initialized_ = false;
        hasValidRoomIr_ = false;
        brirConvolver_.clear();
        if (buffersAllocated_ && context_) {
            iplAudioBufferFree(context_, &leftMonoIn_);
            iplAudioBufferFree(context_, &rightMonoIn_);
            iplAudioBufferFree(context_, &leftBinauralOut_);
            iplAudioBufferFree(context_, &rightBinauralOut_);
            iplAudioBufferFree(context_, &hoaBufferL_);
            iplAudioBufferFree(context_, &hoaBufferR_);
            iplAudioBufferFree(context_, &hoaSumBuffer_);
            iplAudioBufferFree(context_, &roomBinauralOut_);
            buffersAllocated_ = false;
        }
        if (roomSourceL_) {
            if (simulator_) iplSourceRemove(roomSourceL_, simulator_);
            iplSourceRelease(&roomSourceL_);
        }
        if (roomSourceR_) {
            if (simulator_) iplSourceRemove(roomSourceR_, simulator_);
            iplSourceRelease(&roomSourceR_);
        }
        if (simulator_) iplSimulatorRelease(&simulator_);
        if (roomMesh_) {
            if (scene_) iplStaticMeshRemove(roomMesh_, scene_);
            iplStaticMeshRelease(&roomMesh_);
        }
        if (scene_) iplSceneRelease(&scene_);
        if (ambiBinaural_) iplAmbisonicsBinauralEffectRelease(&ambiBinaural_);
        if (reflectionEffectL_) iplReflectionEffectRelease(&reflectionEffectL_);
        if (reflectionEffectR_) iplReflectionEffectRelease(&reflectionEffectR_);
        if (rightBinaural_) iplBinauralEffectRelease(&rightBinaural_);
        if (leftBinaural_) iplBinauralEffectRelease(&leftBinaural_);
        if (hrtf_) iplHRTFRelease(&hrtf_);
        if (context_) iplContextRelease(&context_);
    }

    int sampleRate_;
    int frameSize_;
    std::string sofaPath_;
    std::string brirPath_;
    bool asyncSimulation_;

    std::mutex audioMutex_;
    std::mutex simMutex_;
    std::condition_variable simCv_;
    std::thread simThread_;
    bool simDirty_ = false;
    bool simStop_ = false;
    SoundstageParams pendingSimParams_{};

    bool initialized_ = false;
    bool buffersAllocated_ = false;
    bool roomSimAvailable_ = false;
    bool hasValidRoomIr_ = false;
    int lastHoaOrder_ = 2;
    float wetMixEnvelope_ = 1.0f;
    float airStateL_ = 0.0f;
    float airStateR_ = 0.0f;

    SoundstageParams params_{};
    LR4Crossover crossoverL_{};
    LR4Crossover crossoverR_{};
    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};
    FixedDelayLine bassDelayL_{};
    FixedDelayLine bassDelayR_{};
    std::vector<float> bassL_;
    std::vector<float> bassR_;
    TrueStereoBrirConvolver brirConvolver_{};
    std::vector<float> brirOutL_;
    std::vector<float> brirOutR_;

    IPLContext context_ = nullptr;
    IPLAudioSettings audioSettings_{};
    IPLHRTF hrtf_ = nullptr;
    IPLBinauralEffect leftBinaural_ = nullptr;
    IPLBinauralEffect rightBinaural_ = nullptr;
    IPLReflectionEffect reflectionEffectL_ = nullptr;
    IPLReflectionEffect reflectionEffectR_ = nullptr;
    IPLAmbisonicsBinauralEffect ambiBinaural_ = nullptr;
    IPLScene scene_ = nullptr;
    IPLStaticMesh roomMesh_ = nullptr;
    IPLSimulator simulator_ = nullptr;
    IPLSource roomSourceL_ = nullptr;
    IPLSource roomSourceR_ = nullptr;
    IPLReflectionEffectParams lastReflectionParamsL_{};
    IPLReflectionEffectParams lastReflectionParamsR_{};

    IPLAudioBuffer leftMonoIn_{};
    IPLAudioBuffer rightMonoIn_{};
    IPLAudioBuffer leftBinauralOut_{};
    IPLAudioBuffer rightBinauralOut_{};
    IPLAudioBuffer hoaBufferL_{};
    IPLAudioBuffer hoaBufferR_{};
    IPLAudioBuffer hoaSumBuffer_{};
    IPLAudioBuffer roomBinauralOut_{};
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeCreateSession(
    JNIEnv* env,
    jobject,
    jint sampleRate,
    jint frameSize,
    jstring sofaPathJ,
    jstring brirPathJ
) {
    const std::string sofaPath = fromJString(env, sofaPathJ);
    const std::string brirPath = fromJString(env, brirPathJ);
    auto* session = new RealtimeSpatialSession(sampleRate, frameSize, sofaPath, brirPath, /*asyncSimulation=*/true);
    std::string error;
    if (!session->init(error)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "init failed: %s", error.c_str());
        delete session;
        return 0L;
    }
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateParams(
    JNIEnv*,
    jobject,
    jlong handle,
    jboolean enabled,
    jfloat widthPercent,
    jfloat elevationDeg,
    jfloat azimuthDeg,
    jfloat distanceM,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jint hoaOrder
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    SoundstageParams next{};
    next.enabled = (enabled == JNI_TRUE);
    next.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    next.elevationDeg = clampFinite(elevationDeg, -45.0f, 45.0f, 0.0f);
    next.azimuthDeg = clampFinite(azimuthDeg, -90.0f, 90.0f, 0.0f);
    next.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    next.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    next.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    next.preserveBass = (preserveBass == JNI_TRUE);
    next.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    session->updateParams(next);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeProcessInterleaved(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloatArray inputArray,
    jfloatArray outputArray,
    jint numFrames
) {
    if (handle == 0L || !inputArray || !outputArray || numFrames <= 0) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    jfloat* inPtr = env->GetFloatArrayElements(inputArray, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outputArray, nullptr);
    if (inPtr && outPtr) {
        session->processInterleaved(inPtr, outPtr, numFrames);
    }
    if (inPtr) env->ReleaseFloatArrayElements(inputArray, inPtr, JNI_ABORT);
    if (outPtr) env->ReleaseFloatArrayElements(outputArray, outPtr, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeResetSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return;
    reinterpret_cast<RealtimeSpatialSession*>(handle)->reset();
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeDestroySession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return;
    delete reinterpret_cast<RealtimeSpatialSession*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeRenderFile(
    JNIEnv* env,
    jobject,
    jstring inputPathJ,
    jstring outputPathJ,
    jstring sofaPathJ,
    jstring brirPathJ,
    jint sampleRate,
    jint frameSize,
    jboolean enabled,
    jfloat widthPercent,
    jfloat elevationDeg,
    jfloat azimuthDeg,
    jfloat distanceM,
    jint roomPreset,
    jfloat roomWet,
    jboolean preserveBass,
    jint hoaOrder,
    jfloat eqPreampDb,
    jintArray eqTypesJ,
    jfloatArray eqFreqsJ,
    jfloatArray eqGainsJ,
    jfloatArray eqQsJ,
    jboolean flushTail
) {
    const std::string inputPath = fromJString(env, inputPathJ);
    const std::string outputPath = fromJString(env, outputPathJ);
    const std::string sofaPath = fromJString(env, sofaPathJ);
    const std::string brirPath = fromJString(env, brirPathJ);

    RealtimeSpatialSession session(sampleRate, frameSize, sofaPath, brirPath, /*asyncSimulation=*/false);
    std::string error;
    if (!session.init(error)) return JNI_FALSE;

    SoundstageParams params{};
    params.enabled = (enabled == JNI_TRUE);
    params.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    params.elevationDeg = clampFinite(elevationDeg, -45.0f, 45.0f, 0.0f);
    params.azimuthDeg = clampFinite(azimuthDeg, -90.0f, 90.0f, 0.0f);
    params.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    params.roomPreset = std::max(0, std::min(3, static_cast<int>(roomPreset)));
    params.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    params.preserveBass = (preserveBass == JNI_TRUE);
    params.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    session.updateParams(params);
    const int eqCount = eqTypesJ ? std::min<int>(mediatool_spatial::kMaxEqBands, env->GetArrayLength(eqTypesJ)) : 0;
    if (eqCount > 0 && eqFreqsJ && eqGainsJ && eqQsJ) {
        jint* et = env->GetIntArrayElements(eqTypesJ, nullptr);
        jfloat* ef = env->GetFloatArrayElements(eqFreqsJ, nullptr);
        jfloat* eg = env->GetFloatArrayElements(eqGainsJ, nullptr);
        jfloat* eq = env->GetFloatArrayElements(eqQsJ, nullptr);
        if (et && ef && eg && eq) {
            int tb[mediatool_spatial::kMaxEqBands];
            for (int i = 0; i < eqCount; ++i) tb[i] = static_cast<int>(et[i]);
            session.setHeadphoneEq(eqPreampDb, tb, ef, eg, eq, eqCount);
        }
        if (et) env->ReleaseIntArrayElements(eqTypesJ, et, JNI_ABORT);
        if (ef) env->ReleaseFloatArrayElements(eqFreqsJ, ef, JNI_ABORT);
        if (eg) env->ReleaseFloatArrayElements(eqGainsJ, eg, JNI_ABORT);
        if (eq) env->ReleaseFloatArrayElements(eqQsJ, eq, JNI_ABORT);
    }
    session.reset();

    std::ifstream inFile(inputPath, std::ios::binary);
    std::ofstream outFile(outputPath, std::ios::binary | std::ios::trunc);
    if (!inFile || !outFile) return JNI_FALSE;

    const int blockFrames = session.frameSize();
    std::vector<float> inBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);
    std::vector<float> outBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);

    while (inFile.good()) {
        inFile.read(
            reinterpret_cast<char*>(inBuf.data()),
            static_cast<std::streamsize>(inBuf.size() * sizeof(float))
        );
        const std::streamsize bytesRead = inFile.gcount();
        const int framesRead = static_cast<int>(bytesRead / static_cast<std::streamsize>(2 * sizeof(float)));
        if (framesRead <= 0) break;
        if (framesRead < blockFrames) {
            std::fill(inBuf.begin() + static_cast<std::ptrdiff_t>(framesRead * 2), inBuf.end(), 0.0f);
        }
        session.processInterleaved(inBuf.data(), outBuf.data(), framesRead);
        outFile.write(
            reinterpret_cast<const char*>(outBuf.data()),
            static_cast<std::streamsize>(framesRead * 2 * sizeof(float))
        );
        if (!outFile) return JNI_FALSE;
    }

    // Flush natural room/BRIR reverb tail (~0.45s with smooth 0.10s fade-out) for audio-only export.
    if (flushTail == JNI_TRUE && params.enabled && session.hasTail()) {
        std::fill(inBuf.begin(), inBuf.end(), 0.0f);
        const int totalTailFrames = static_cast<int>(std::ceil(0.45f * static_cast<float>(session.sampleRate())));
        const int fadeFrames = static_cast<int>(std::ceil(0.10f * static_cast<float>(session.sampleRate())));
        const int fadeStart = std::max(0, totalTailFrames - fadeFrames);
        int writtenTail = 0;
        while (writtenTail < totalTailFrames) {
            const int step = std::min(blockFrames, totalTailFrames - writtenTail);
            session.processInterleaved(inBuf.data(), outBuf.data(), blockFrames);
            for (int i = 0; i < step; ++i) {
                const int globalTailIdx = writtenTail + i;
                if (globalTailIdx >= fadeStart && fadeFrames > 0) {
                    const float gain = std::max(0.0f, 1.0f - static_cast<float>(globalTailIdx - fadeStart) / static_cast<float>(fadeFrames));
                    outBuf[static_cast<size_t>(i * 2)] *= gain;
                    outBuf[static_cast<size_t>(i * 2 + 1)] *= gain;
                }
            }
            outFile.write(
                reinterpret_cast<const char*>(outBuf.data()),
                static_cast<std::streamsize>(step * 2 * sizeof(float))
            );
            if (!outFile) return JNI_FALSE;
            writtenTail += step;
        }
    }

    outFile.flush();
    return outFile.good() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeSetHeadphoneEq(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloat preampDb,
    jintArray typesJ,
    jfloatArray freqsJ,
    jfloatArray gainsJ,
    jfloatArray qsJ
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    const int count = typesJ ? std::min<int>(mediatool_spatial::kMaxEqBands, env->GetArrayLength(typesJ)) : 0;
    if (count <= 0 || !freqsJ || !gainsJ || !qsJ) {
        session->setHeadphoneEq(0.0f, nullptr, nullptr, nullptr, nullptr, 0);
        return;
    }
    jint* t = env->GetIntArrayElements(typesJ, nullptr);
    jfloat* f = env->GetFloatArrayElements(freqsJ, nullptr);
    jfloat* g = env->GetFloatArrayElements(gainsJ, nullptr);
    jfloat* q = env->GetFloatArrayElements(qsJ, nullptr);
    if (t && f && g && q) {
        int tb[mediatool_spatial::kMaxEqBands];
        for (int i = 0; i < count; ++i) tb[i] = static_cast<int>(t[i]);
        session->setHeadphoneEq(preampDb, tb, f, g, q, count);
    }
    if (t) env->ReleaseIntArrayElements(typesJ, t, JNI_ABORT);
    if (f) env->ReleaseFloatArrayElements(freqsJ, f, JNI_ABORT);
    if (g) env->ReleaseFloatArrayElements(gainsJ, g, JNI_ABORT);
    if (q) env->ReleaseFloatArrayElements(qsJ, q, JNI_ABORT);
}
