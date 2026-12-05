#include <jni.h>
#include <android/log.h>
#include "openal_spatial_common.h"

#include "headphone_eq.h"

#include <algorithm>
#include <atomic>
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

using mediatool_openal::kPi;
using mediatool_openal::kBassCrossoverHz;
using mediatool_openal::clampFinite;
using mediatool_openal::softLimitSample;
using mediatool_openal::directionFromAngles;

constexpr const char* kTag = "MediaToolRealtimeSpatial";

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

        if (pcmData.empty() || sampleRate < 8000 ||
            (numChannels != 2 && numChannels != 4 && numChannels != 14 && numChannels != 16)) {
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

        const int numSpk = (numChannels == 14 || numChannels == 16) ? 7 : 2;
        const int numIr = numSpk * 2;
        std::vector<float> ch[14];
        for (int c = 0; c < numIr; ++c) ch[c].assign(rawFrames, 0.0f);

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
            } else if (numChannels == 14) {
                // HeSuVi 7.1 standard 14-ch order:
                // 0:L0, 1:R1, 2:SL0, 3:SR1, 4:RL0, 5:RR1, 6:CL, 7:R0, 8:L1, 9:SR0, 10:SL1, 11:RR0, 12:RL1, 13:CR
                // Speaker pairs (toLeftEar, toRightEar):
                // 0:FL=(0,1), 1:FR=(8,7), 2:FC=(6,13), 3:SL=(2,3), 4:SR=(10,9), 5:RL=(4,5), 6:RR=(12,11)
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[1][f] = decodeSample(base + 1 * bytesPerSample);
                ch[2][f] = decodeSample(base + 8 * bytesPerSample);
                ch[3][f] = decodeSample(base + 7 * bytesPerSample);
                ch[4][f] = decodeSample(base + 6 * bytesPerSample);
                ch[5][f] = decodeSample(base + 13 * bytesPerSample);
                ch[6][f] = decodeSample(base + 2 * bytesPerSample);
                ch[7][f] = decodeSample(base + 3 * bytesPerSample);
                ch[8][f] = decodeSample(base + 10 * bytesPerSample);
                ch[9][f] = decodeSample(base + 9 * bytesPerSample);
                ch[10][f] = decodeSample(base + 4 * bytesPerSample);
                ch[11][f] = decodeSample(base + 5 * bytesPerSample);
                ch[12][f] = decodeSample(base + 12 * bytesPerSample);
                ch[13][f] = decodeSample(base + 11 * bytesPerSample);
            } else if (numChannels == 16) {
                for (int c = 0; c < 14; ++c) {
                    ch[c][f] = decodeSample(base + c * bytesPerSample);
                }
            } else {
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[3][f] = decodeSample(base + 1 * bytesPerSample);
            }
        }

        if (static_cast<int>(sampleRate) != targetSampleRate) {
            const double ratio = static_cast<double>(targetSampleRate) / static_cast<double>(sampleRate);
            const size_t newFrames = std::max<size_t>(1, static_cast<size_t>(std::llround(rawFrames * ratio)));
            for (int c = 0; c < numIr; ++c) {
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

        const size_t maxFrames = static_cast<size_t>(targetSampleRate) * 4u;
        const size_t irFrames = std::min(ch[0].size(), maxFrames);

        double energyL = 0.0;
        double energyR = 0.0;
        for (size_t i = 0; i < irFrames; ++i) {
            energyL += static_cast<double>(ch[0][i]) * ch[0][i] + static_cast<double>(ch[2][i]) * ch[2][i];
            energyR += static_cast<double>(ch[1][i]) * ch[1][i] + static_cast<double>(ch[3][i]) * ch[3][i];
        }
        const double avgEnergy = std::max(1e-8, 0.5 * (energyL + energyR));
        const float irScale = static_cast<float>(1.0 / std::sqrt(avgEnergy));
        for (int c = 0; c < numIr; ++c) {
            for (size_t i = 0; i < irFrames; ++i) {
                ch[c][i] *= irScale;
            }
        }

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
        halfBins_ = (fftSize_ / 2) + 1;
        fft_.configure(fftSize_);
        irFrames_ = irFrames;

        numPartitions_ = static_cast<int>((irFrames + static_cast<size_t>(blockSize_) - 1u) / static_cast<size_t>(blockSize_));
        if (numPartitions_ <= 0) return false;

        fftTmpRe_.assign(static_cast<size_t>(fftSize_), 0.0f);
        fftTmpIm_.assign(static_cast<size_t>(fftSize_), 0.0f);

        numSpeakers_ = numSpk;
        const size_t partStride = static_cast<size_t>(halfBins_);
        for (int c = 0; c < numIr; ++c) {
            irRe_[c].assign(static_cast<size_t>(numPartitions_) * partStride, 0.0f);
            irIm_[c].assign(static_cast<size_t>(numPartitions_) * partStride, 0.0f);
            for (int p = 0; p < numPartitions_; ++p) {
                std::fill(fftTmpRe_.begin(), fftTmpRe_.end(), 0.0f);
                std::fill(fftTmpIm_.begin(), fftTmpIm_.end(), 0.0f);
                const size_t start = static_cast<size_t>(p) * static_cast<size_t>(blockSize_);
                const size_t copyLen = std::min<size_t>(static_cast<size_t>(blockSize_), irFrames - start);
                for (size_t i = 0; i < copyLen; ++i) fftTmpRe_[i] = ch[c][start + i];
                fft_.transform(fftTmpRe_.data(), fftTmpIm_.data(), false);
                const size_t dstOff = static_cast<size_t>(p) * partStride;
                std::copy(fftTmpRe_.begin(), fftTmpRe_.begin() + static_cast<std::ptrdiff_t>(partStride),
                          irRe_[c].begin() + static_cast<std::ptrdiff_t>(dstOff));
                std::copy(fftTmpIm_.begin(), fftTmpIm_.begin() + static_cast<std::ptrdiff_t>(partStride),
                          irIm_[c].begin() + static_cast<std::ptrdiff_t>(dstOff));
            }
        }

        for (int s = 0; s < numSpeakers_; ++s) {
            fdlRe_[s].assign(static_cast<size_t>(numPartitions_) * partStride, 0.0f);
            fdlIm_[s].assign(static_cast<size_t>(numPartitions_) * partStride, 0.0f);
            upmixBuf_[s].assign(static_cast<size_t>(blockSize_), 0.0f);
            fifoIn_[s].assign(static_cast<size_t>(blockSize_), 0.0f);
        }
        for (int ear = 0; ear < 2; ++ear) {
            overlap_[ear].assign(static_cast<size_t>(blockSize_), 0.0f);
            accumRe_[ear].assign(static_cast<size_t>(fftSize_), 0.0f);
            accumIm_[ear].assign(static_cast<size_t>(fftSize_), 0.0f);
            fifoOut_[ear].assign(static_cast<size_t>(blockSize_) * 2u, 0.0f);
            fifoBlockOut_[ear].assign(static_cast<size_t>(blockSize_), 0.0f);
        }
        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
        sideDelaySamples1_ = std::max(1, targetSampleRate * 12 / 1000);
        sideDelaySamples2_ = std::max(2, targetSampleRate * 22 / 1000);
        sideDelayRing_.assign(static_cast<size_t>(sideDelaySamples2_ + 4), 0.0f);
        sideDelayPos_ = 0;
        fdlPos_ = 0;
        loaded_ = true;
        return true;
    }

    void reset() {
        if (!loaded_) return;
        for (int s = 0; s < numSpeakers_; ++s) {
            std::fill(fdlRe_[s].begin(), fdlRe_[s].end(), 0.0f);
            std::fill(fdlIm_[s].begin(), fdlIm_[s].end(), 0.0f);
            std::fill(fifoIn_[s].begin(), fifoIn_[s].end(), 0.0f);
        }
        for (int ear = 0; ear < 2; ++ear) {
            std::fill(overlap_[ear].begin(), overlap_[ear].end(), 0.0f);
            std::fill(fifoOut_[ear].begin(), fifoOut_[ear].end(), 0.0f);
            std::fill(fifoBlockOut_[ear].begin(), fifoBlockOut_[ear].end(), 0.0f);
        }
        std::fill(sideDelayRing_.begin(), sideDelayRing_.end(), 0.0f);
        sideDelayPos_ = 0;
        fdlPos_ = 0;
        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
    }

    void clear() {
        loaded_ = false;
        numSpeakers_ = 2;
        numPartitions_ = 0;
        halfBins_ = 0;
        irFrames_ = 0;
        fdlPos_ = 0;
        directDelaySamples_ = 0;
        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
        for (int c = 0; c < 14; ++c) {
            std::vector<float>().swap(irRe_[c]);
            std::vector<float>().swap(irIm_[c]);
        }
        for (int s = 0; s < 7; ++s) {
            std::vector<float>().swap(fdlRe_[s]);
            std::vector<float>().swap(fdlIm_[s]);
            std::vector<float>().swap(upmixBuf_[s]);
            std::vector<float>().swap(fifoIn_[s]);
        }
        for (int ear = 0; ear < 2; ++ear) {
            std::vector<float>().swap(overlap_[ear]);
            std::vector<float>().swap(accumRe_[ear]);
            std::vector<float>().swap(accumIm_[ear]);
            std::vector<float>().swap(fifoOut_[ear]);
            std::vector<float>().swap(fifoBlockOut_[ear]);
        }
        std::vector<float>().swap(sideDelayRing_);
        std::vector<float>().swap(fftTmpRe_);
        std::vector<float>().swap(fftTmpIm_);
    }

    bool isLoaded() const { return loaded_; }
    bool isSurround71() const { return loaded_ && numSpeakers_ == 7; }
    int directDelaySamples() const { return directDelaySamples_; }
    int irFrames() const { return static_cast<int>(irFrames_); }

    void processBlockSpeakers(const float* const* inSpk, int activeSpk, float* outL, float* outR) {
        if (!loaded_) {
            std::copy(inSpk[0], inSpk[0] + blockSize_, outL);
            std::copy(inSpk[1], inSpk[1] + blockSize_, outR);
            return;
        }
        const int spkCount = std::min(activeSpk, numSpeakers_);
        const size_t partStride = static_cast<size_t>(halfBins_);
        const size_t slotOff = static_cast<size_t>(fdlPos_) * partStride;

        for (int s = 0; s < spkCount; ++s) {
            std::copy(inSpk[s], inSpk[s] + blockSize_, fftTmpRe_.data());
            std::fill(fftTmpRe_.begin() + blockSize_, fftTmpRe_.end(), 0.0f);
            std::fill(fftTmpIm_.begin(), fftTmpIm_.end(), 0.0f);
            fft_.transform(fftTmpRe_.data(), fftTmpIm_.data(), false);
            std::copy(fftTmpRe_.begin(), fftTmpRe_.begin() + static_cast<std::ptrdiff_t>(partStride),
                      fdlRe_[s].begin() + static_cast<std::ptrdiff_t>(slotOff));
            std::copy(fftTmpIm_.begin(), fftTmpIm_.begin() + static_cast<std::ptrdiff_t>(partStride),
                      fdlIm_[s].begin() + static_cast<std::ptrdiff_t>(slotOff));
        }
        for (int s = spkCount; s < numSpeakers_; ++s) {
            float* curRe = fdlRe_[s].data() + slotOff;
            float* curIm = fdlIm_[s].data() + slotOff;
            std::fill(curRe, curRe + partStride, 0.0f);
            std::fill(curIm, curIm + partStride, 0.0f);
        }

        std::fill(accumRe_[0].begin(), accumRe_[0].end(), 0.0f);
        std::fill(accumIm_[0].begin(), accumIm_[0].end(), 0.0f);
        std::fill(accumRe_[1].begin(), accumRe_[1].end(), 0.0f);
        std::fill(accumIm_[1].begin(), accumIm_[1].end(), 0.0f);

        float* yLRe = accumRe_[0].data();
        float* yLIm = accumIm_[0].data();
        float* yRRe = accumRe_[1].data();
        float* yRIm = accumIm_[1].data();

        for (int p = 0; p < numPartitions_; ++p) {
            int fdlIdx = fdlPos_ - p;
            if (fdlIdx < 0) fdlIdx += numPartitions_;
            const size_t fOff = static_cast<size_t>(fdlIdx) * partStride;
            const size_t hOff = static_cast<size_t>(p) * partStride;

            for (int s = 0; s < spkCount; ++s) {
                const float* xRe = fdlRe_[s].data() + fOff;
                const float* xIm = fdlIm_[s].data() + fOff;
                const float* hLRe = irRe_[s * 2].data() + hOff;
                const float* hLIm = irIm_[s * 2].data() + hOff;
                const float* hRRe = irRe_[s * 2 + 1].data() + hOff;
                const float* hRIm = irIm_[s * 2 + 1].data() + hOff;
                for (int k = 0; k < halfBins_; ++k) {
                    const float xR = xRe[k], xI = xIm[k];
                    yLRe[k] += (xR * hLRe[k] - xI * hLIm[k]);
                    yLIm[k] += (xR * hLIm[k] + xI * hLRe[k]);
                    yRRe[k] += (xR * hRRe[k] - xI * hRIm[k]);
                    yRIm[k] += (xR * hRIm[k] + xI * hRRe[k]);
                }
            }
        }

        for (int k = 1; k < fftSize_ / 2; ++k) {
            const int mirror = fftSize_ - k;
            accumRe_[0][static_cast<size_t>(mirror)] = accumRe_[0][static_cast<size_t>(k)];
            accumIm_[0][static_cast<size_t>(mirror)] = -accumIm_[0][static_cast<size_t>(k)];
            accumRe_[1][static_cast<size_t>(mirror)] = accumRe_[1][static_cast<size_t>(k)];
            accumIm_[1][static_cast<size_t>(mirror)] = -accumIm_[1][static_cast<size_t>(k)];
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

    void processBlock(const float* inL, const float* inR, float* outL, float* outR, bool upmix71 = false) {
        if (!loaded_) {
            std::copy(inL, inL + blockSize_, outL);
            std::copy(inR, inR + blockSize_, outR);
            return;
        }
        if (numSpeakers_ == 7 && upmix71) {
            const size_t ringLen = sideDelayRing_.size();
            for (int i = 0; i < blockSize_; ++i) {
                const float l = inL[i];
                const float r = inR[i];
                const float mid = 0.5f * (l + r);
                const float side = 0.5f * (l - r);
                sideDelayRing_[sideDelayPos_] = side;
                const size_t idx1 = (sideDelayPos_ + ringLen - static_cast<size_t>(sideDelaySamples1_)) % ringLen;
                const size_t idx2 = (sideDelayPos_ + ringLen - static_cast<size_t>(sideDelaySamples2_)) % ringLen;
                const float s1 = sideDelayRing_[idx1];
                const float s2 = sideDelayRing_[idx2];
                sideDelayPos_ = (sideDelayPos_ + 1u) % ringLen;

                upmixBuf_[0][static_cast<size_t>(i)] = l * 0.85f;
                upmixBuf_[1][static_cast<size_t>(i)] = r * 0.85f;
                upmixBuf_[2][static_cast<size_t>(i)] = mid * 0.42f;
                upmixBuf_[3][static_cast<size_t>(i)] = s1 * 0.52f;
                upmixBuf_[4][static_cast<size_t>(i)] = -s1 * 0.52f;
                upmixBuf_[5][static_cast<size_t>(i)] = s2 * 0.38f;
                upmixBuf_[6][static_cast<size_t>(i)] = -s2 * 0.38f;
            }
            const float* ptrs[7] = {
                upmixBuf_[0].data(), upmixBuf_[1].data(), upmixBuf_[2].data(),
                upmixBuf_[3].data(), upmixBuf_[4].data(), upmixBuf_[5].data(), upmixBuf_[6].data()
            };
            processBlockSpeakers(ptrs, 7, outL, outR);
            return;
        }
        const float* ptrs[2] = {inL, inR};
        processBlockSpeakers(ptrs, 2, outL, outR);
    }

    // Arbitrary-length streaming wrapper preventing OLA corruption when numFrames != blockSize_.
    void processStreamSpeakers(const float* const* inSpk, int activeSpk, float* outL, float* outR, int numFrames) {
        if (numFrames <= 0) return;
        if (!loaded_) {
            std::copy(inSpk[0], inSpk[0] + numFrames, outL);
            std::copy(inSpk[1], inSpk[1] + numFrames, outR);
            return;
        }
        if (numFrames == blockSize_ && fifoInPos_ == 0 && fifoOutCount_ == 0) {
            processBlockSpeakers(inSpk, activeSpk, outL, outR);
            return;
        }
        const int spkCount = std::min(activeSpk, numSpeakers_);
        const int outCap = static_cast<int>(fifoOut_[0].size());
        int inOff = 0;
        int outOff = 0;
        while (inOff < numFrames) {
            const int take = std::min(blockSize_ - fifoInPos_, numFrames - inOff);
            for (int s = 0; s < spkCount; ++s) {
                std::copy(inSpk[s] + inOff, inSpk[s] + inOff + take, fifoIn_[s].data() + fifoInPos_);
            }
            for (int s = spkCount; s < numSpeakers_; ++s) {
                std::fill(fifoIn_[s].data() + fifoInPos_, fifoIn_[s].data() + fifoInPos_ + take, 0.0f);
            }
            fifoInPos_ += take;
            inOff += take;

            if (fifoInPos_ == blockSize_) {
                const float* ptrs[7] = {
                    fifoIn_[0].data(), fifoIn_[1].data(), fifoIn_[2].data(),
                    fifoIn_[3].data(), fifoIn_[4].data(), fifoIn_[5].data(), fifoIn_[6].data()
                };
                processBlockSpeakers(ptrs, numSpeakers_, fifoBlockOut_[0].data(), fifoBlockOut_[1].data());
                for (int i = 0; i < blockSize_; ++i) {
                    const int w = (fifoOutRead_ + fifoOutCount_) % outCap;
                    fifoOut_[0][static_cast<size_t>(w)] = fifoBlockOut_[0][static_cast<size_t>(i)];
                    fifoOut_[1][static_cast<size_t>(w)] = fifoBlockOut_[1][static_cast<size_t>(i)];
                    if (fifoOutCount_ < outCap) {
                        ++fifoOutCount_;
                    } else {
                        fifoOutRead_ = (fifoOutRead_ + 1) % outCap;
                    }
                }
                fifoInPos_ = 0;
            }
        }
        while (outOff < numFrames && fifoOutCount_ > 0) {
            outL[outOff] = fifoOut_[0][static_cast<size_t>(fifoOutRead_)];
            outR[outOff] = fifoOut_[1][static_cast<size_t>(fifoOutRead_)];
            fifoOutRead_ = (fifoOutRead_ + 1) % outCap;
            --fifoOutCount_;
            ++outOff;
        }
        while (outOff < numFrames) {
            outL[outOff] = 0.0f;
            outR[outOff] = 0.0f;
            ++outOff;
        }
    }

    void processStream(const float* inL, const float* inR, float* outL, float* outR, int numFrames, bool upmix71 = false) {
        if (numFrames <= 0) return;
        if (!loaded_) {
            std::copy(inL, inL + numFrames, outL);
            std::copy(inR, inR + numFrames, outR);
            return;
        }
        if (numFrames == blockSize_ && fifoInPos_ == 0 && fifoOutCount_ == 0) {
            processBlock(inL, inR, outL, outR, upmix71);
            return;
        }
        const int outCap = static_cast<int>(fifoOut_[0].size());
        int inOff = 0;
        int outOff = 0;
        while (inOff < numFrames) {
            const int take = std::min(blockSize_ - fifoInPos_, numFrames - inOff);
            std::copy(inL + inOff, inL + inOff + take, fifoIn_[0].data() + fifoInPos_);
            std::copy(inR + inOff, inR + inOff + take, fifoIn_[1].data() + fifoInPos_);
            fifoInPos_ += take;
            inOff += take;

            if (fifoInPos_ == blockSize_) {
                processBlock(fifoIn_[0].data(), fifoIn_[1].data(), fifoBlockOut_[0].data(), fifoBlockOut_[1].data(), upmix71);
                for (int i = 0; i < blockSize_; ++i) {
                    const int w = (fifoOutRead_ + fifoOutCount_) % outCap;
                    fifoOut_[0][static_cast<size_t>(w)] = fifoBlockOut_[0][static_cast<size_t>(i)];
                    fifoOut_[1][static_cast<size_t>(w)] = fifoBlockOut_[1][static_cast<size_t>(i)];
                    if (fifoOutCount_ < outCap) {
                        ++fifoOutCount_;
                    } else {
                        fifoOutRead_ = (fifoOutRead_ + 1) % outCap;
                    }
                }
                fifoInPos_ = 0;
            }
        }
        while (outOff < numFrames && fifoOutCount_ > 0) {
            outL[outOff] = fifoOut_[0][static_cast<size_t>(fifoOutRead_)];
            outR[outOff] = fifoOut_[1][static_cast<size_t>(fifoOutRead_)];
            fifoOutRead_ = (fifoOutRead_ + 1) % outCap;
            --fifoOutCount_;
            ++outOff;
        }
        while (outOff < numFrames) {
            outL[outOff] = 0.0f;
            outR[outOff] = 0.0f;
            ++outOff;
        }
    }

private:
    bool loaded_ = false;
    int numSpeakers_ = 2;
    int blockSize_ = 512;
    int fftSize_ = 1024;
    int halfBins_ = 513;
    size_t irFrames_ = 0;
    int numPartitions_ = 0;
    int fdlPos_ = 0;
    int directDelaySamples_ = 0;
    int sideDelaySamples1_ = 576;
    int sideDelaySamples2_ = 1056;
    size_t sideDelayPos_ = 0;
    int fifoInPos_ = 0;
    int fifoOutRead_ = 0;
    int fifoOutCount_ = 0;
    Radix2Fft fft_;
    std::vector<float> fftTmpRe_;
    std::vector<float> fftTmpIm_;
    std::vector<float> irRe_[14];
    std::vector<float> irIm_[14];
    std::vector<float> fdlRe_[7];
    std::vector<float> fdlIm_[7];
    std::vector<float> upmixBuf_[7];
    std::vector<float> fifoIn_[7];
    std::vector<float> fifoOut_[2];
    std::vector<float> fifoBlockOut_[2];
    std::vector<float> sideDelayRing_;
    std::vector<float> overlap_[2];
    std::vector<float> accumRe_[2];
    std::vector<float> accumIm_[2];
};

std::string fromJString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* raw = env->GetStringUTFChars(value, nullptr);
    if (!raw) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(value, raw);
    return out;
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
    float sourceRadiusM = 0.35f;
    float reverbDecayScale = 1.0f;
    float reverbBrightness = 1.0f;
    int motionMode = 0;
    float motionSpeedHz = 0.08f;
    float externalization = 0.5f;
    int auxEffect = 0;
    float auxEffectMix = 0.25f;
    bool brirSurroundUpmix = true;
};

class RealtimeSpatialSession {
public:
    RealtimeSpatialSession(
        int sampleRate,
        int frameSize,
        const std::string& sofaPath,
        const std::string& brirPath,
        bool /*asyncSimulation*/
    )
        : sampleRate_(std::max(8000, sampleRate)),
          frameSize_(std::max(128, frameSize)),
          sofaPath_(sofaPath),
          brirPath_(brirPath) {}

    ~RealtimeSpatialSession() { destroy(); }

    bool init(std::string& errorOut) {
        device_ = alcLoopbackOpenDeviceSOFT(nullptr);
        if (!device_) {
            errorOut = "Không mở được OpenAL Soft loopback device";
            return false;
        }

        const ALCint attrs[] = {
            ALC_FORMAT_CHANNELS_SOFT, ALC_STEREO_SOFT,
            ALC_FORMAT_TYPE_SOFT, ALC_FLOAT_SOFT,
            ALC_FREQUENCY, sampleRate_,
            ALC_HRTF_SOFT, ALC_TRUE,
            ALC_MAX_AUXILIARY_SENDS, 2,
            0
        };
        context_ = alcCreateContext(device_, attrs);
        if (!context_) {
            errorOut = "Không tạo được OpenAL Soft HRTF context";
            destroy();
            return false;
        }

        mediatool_openal::ScopedThreadContext ctxGuard(context_);
        alDistanceModel(AL_INVERSE_DISTANCE_CLAMPED);
        alDopplerFactor(0.22f);

        alGenBuffers(2, buffers_);
        alGenSources(2, sources_);
        if (alGetError() != AL_NO_ERROR) {
            errorOut = "Không cấp phát được OpenAL sources/buffers";
            destroy();
            return false;
        }

        ringL_.resetWithLookahead();
        ringR_.resetWithLookahead();
        alBufferCallbackSOFT(buffers_[0], AL_FORMAT_MONO_FLOAT32, sampleRate_, &mediatool_openal::MonoRingBuffer::alCallback, &ringL_);
        alBufferCallbackSOFT(buffers_[1], AL_FORMAT_MONO_FLOAT32, sampleRate_, &mediatool_openal::MonoRingBuffer::alCallback, &ringR_);

        for (int i = 0; i < 2; ++i) {
            alSourcei(sources_[i], AL_BUFFER, static_cast<ALint>(buffers_[i]));
            alSourcei(sources_[i], AL_SOURCE_RELATIVE, AL_TRUE);
            alSourcei(sources_[i], AL_DIRECT_CHANNELS_SOFT, AL_FALSE);
            alSourcei(sources_[i], AL_SOURCE_SPATIALIZE_SOFT, AL_TRUE);
            alSourcef(sources_[i], AL_GAIN, 0.78f);
            alSourcef(sources_[i], AL_REFERENCE_DISTANCE, 1.0f);
            alSourcef(sources_[i], AL_MAX_DISTANCE, 12.0f);
            alSourcef(sources_[i], AL_ROLLOFF_FACTOR, 0.85f);
            alSourcef(sources_[i], AL_AIR_ABSORPTION_FACTOR, 1.5f);
        }

        // EFX EAX Reverb slot + optional secondary spatial FX slot + rear-head direct filters.
        if (alcIsExtensionPresent(device_, "ALC_EXT_EFX") == ALC_TRUE) {
            alGenAuxiliaryEffectSlots(1, &effectSlot_);
            alGenEffects(1, &reverbEffect_);
            alGenAuxiliaryEffectSlots(1, &auxEffectSlot_);
            alGenEffects(1, &auxEffect_);
            alGenFilters(2, directFilters_);
            if (alGetError() == AL_NO_ERROR && effectSlot_ && reverbEffect_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                }
                for (int i = 0; i < 2; ++i) {
                    if (directFilters_[i]) {
                        alFilteri(directFilters_[i], AL_FILTER_TYPE, AL_FILTER_LOWPASS);
                        alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 1.0f);
                        alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 1.0f);
                    }
                }
                efxAvailable_ = true;
            } else {
                __android_log_print(ANDROID_LOG_WARN, kTag, "OpenAL EFX Reverb unavailable");
            }
        }

        crossoverL_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        crossoverR_.configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        bassL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        bassR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        renderOut_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
        brirInL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        brirInR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        brirOutL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        brirOutR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        for (int s = 0; s < 7; ++s) {
            multiSpk_[s].assign(static_cast<size_t>(frameSize_), 0.0f);
        }
        multiLfe_.assign(static_cast<size_t>(frameSize_), 0.0f);
        multiDryL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        multiDryR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        downmixBuf_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
        lfeLowpass_.configureLowpass(static_cast<float>(sampleRate_), kBassCrossoverHz);

        bool brirLoaded = false;
        if (!brirPath_.empty()) {
            if (brirConvolver_.loadWav(brirPath_, sampleRate_, frameSize_)) {
                bassDelayL_.configure(brirConvolver_.directDelaySamples());
                bassDelayR_.configure(brirConvolver_.directDelaySamples());
                lfeDelay_.configure(brirConvolver_.directDelaySamples());
                brirLoaded = true;
            } else {
                __android_log_print(ANDROID_LOG_WARN, kTag, "BRIR load failed, falling back to OpenAL Soft 3D");
            }
        }
        if (!brirLoaded) {
            const int calibratedDelay = mediatool_openal::measureOpenAlDirectDelaySamples(device_, sources_[0], ringL_);
            __android_log_print(ANDROID_LOG_INFO, kTag, "Calibrated OpenAL Soft direct delay: %d samples", calibratedDelay);
            bassDelayL_.configure(calibratedDelay);
            bassDelayR_.configure(calibratedDelay);
            lfeDelay_.configure(calibratedDelay);
            alSourcef(sources_[0], AL_GAIN, 0.78f);
            ringL_.resetWithLookahead();
            ringR_.resetWithLookahead();
        }

        applyOpenAlParamsLocked();
        alSourcePlayv(2, sources_);

        initialized_ = true;
        updateHasTailCacheLocked();
        return true;
    }

    void updateParams(const SoundstageParams& next) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        const bool roomChanged =
            next.roomPreset != params_.roomPreset ||
            std::fabs(next.roomWet - params_.roomWet) > 0.005f ||
            std::fabs(next.reverbDecayScale - params_.reverbDecayScale) > 0.01f ||
            std::fabs(next.reverbBrightness - params_.reverbBrightness) > 0.01f ||
            std::fabs(next.externalization - params_.externalization) > 0.01f ||
            next.auxEffect != params_.auxEffect ||
            std::fabs(next.auxEffectMix - params_.auxEffectMix) > 0.005f;
        const bool poseChanged =
            std::fabs(next.widthPercent - params_.widthPercent) > 0.25f ||
            std::fabs(next.elevationDeg - params_.elevationDeg) > 0.25f ||
            std::fabs(next.azimuthDeg - params_.azimuthDeg) > 0.25f ||
            std::fabs(next.distanceM - params_.distanceM) > 0.01f ||
            std::fabs(next.sourceRadiusM - params_.sourceRadiusM) > 0.01f ||
            next.motionMode != params_.motionMode;
        const bool motionReset = next.motionMode != params_.motionMode;
        params_ = next;
        if (motionReset) {
            motionPhaseRad_ = 0.0;
            if (params_.motionMode != 3) {
                listenerYawDeg_ = 0.0f;
                listenerPitchDeg_ = 0.0f;
            }
        }
        updateHasTailCacheLocked();
        if (initialized_ && (roomChanged || poseChanged)) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            if (motionReset && params_.motionMode != 3) {
                mediatool_openal::applyListenerOrientation(0.0f, 0.0f);
            }
            applyOpenAlParamsLocked();
        }
    }

    void updateListenerOrientation(float yawDeg, float pitchDeg) {
        pendingYawDeg_.store(clampFinite(yawDeg, -180.0f, 180.0f, 0.0f), std::memory_order_relaxed);
        pendingPitchDeg_.store(clampFinite(pitchDeg, -60.0f, 60.0f, 0.0f), std::memory_order_relaxed);
        hasPendingOrientation_.store(true, std::memory_order_release);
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
        lfeLowpass_.reset();
        lfeDelay_.reset();
        brirConvolver_.reset();
        if (initialized_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            alSourceStopv(2, sources_);
            ringL_.resetWithLookahead();
            ringR_.resetWithLookahead();
            if (efxAvailable_ && effectSlot_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                lastAppliedRoomPreset_ = -1;
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                    lastAppliedAuxEffect_ = -1;
                }
                applyOpenAlParamsLocked();
            }
            alSourcePlayv(2, sources_);
        }
        motionPhaseRad_ = 0.0;
        wetMixEnvelope_ = params_.enabled ? 1.0f : 0.0f;
    }

    void processInterleavedMultiCh(const float* inInterleaved, int inChannels, float* outInterleaved, int numFrames) {
        if (inChannels <= 2) {
            processInterleaved(inInterleaved, outInterleaved, numFrames);
            return;
        }
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || !inInterleaved || !outInterleaved || numFrames <= 0) return;

        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        auto safe = [](float v) { return std::isfinite(v) ? v : 0.0f; };

        if (brirConvolver_.isSurround71() && (inChannels == 6 || inChannels == 8)) {
            int offset = 0;
            while (offset < numFrames) {
                const int count = std::min(frameSize_, numFrames - offset);
                const float* inChunk = inInterleaved + static_cast<size_t>(offset) * static_cast<size_t>(inChannels);
                float* outChunk = outInterleaved + static_cast<size_t>(offset) * 2u;

                for (int i = 0; i < count; ++i) {
                    const float* fr = inChunk + static_cast<size_t>(i) * static_cast<size_t>(inChannels);
                    const float fl = safe(fr[0]);
                    const float frCh = safe(fr[1]);
                    const float fc = safe(fr[2]);
                    const float lfe = safe(fr[3]);
                    const float bl = safe(fr[4]);
                    const float br = safe(fr[5]);
                    // 5.1 maps surround pair cleanly to SL/SR only (avoids 4-filter comb-filtering).
                    const float sl = (inChannels == 8) ? safe(fr[6]) : bl;
                    const float sr = (inChannels == 8) ? safe(fr[7]) : br;
                    const float rl = (inChannels == 8) ? bl : 0.0f;
                    const float rr = (inChannels == 8) ? br : 0.0f;

                    multiSpk_[0][static_cast<size_t>(i)] = fl;
                    multiSpk_[1][static_cast<size_t>(i)] = frCh;
                    multiSpk_[2][static_cast<size_t>(i)] = fc;
                    multiSpk_[3][static_cast<size_t>(i)] = sl;
                    multiSpk_[4][static_cast<size_t>(i)] = sr;
                    multiSpk_[5][static_cast<size_t>(i)] = rl;
                    multiSpk_[6][static_cast<size_t>(i)] = rr;
                    const float lfeFilt = lfeLowpass_.process(lfe * 0.50f);
                    multiLfe_[static_cast<size_t>(i)] = lfeDelay_.process(lfeFilt);
                    multiDryL_[static_cast<size_t>(i)] = (fl + 0.7071f * fc + 0.5f * lfe + 0.7071f * sl + 0.5f * rl) * 0.72f;
                    multiDryR_[static_cast<size_t>(i)] = (frCh + 0.7071f * fc + 0.5f * lfe + 0.7071f * sr + 0.5f * rr) * 0.72f;
                }
                const float* ptrs[7] = {
                    multiSpk_[0].data(), multiSpk_[1].data(), multiSpk_[2].data(),
                    multiSpk_[3].data(), multiSpk_[4].data(), multiSpk_[5].data(), multiSpk_[6].data()
                };
                brirConvolver_.processStreamSpeakers(ptrs, 7, brirOutL_.data(), brirOutR_.data(), count);
                for (int i = 0; i < count; ++i) {
                    if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
                    else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
                    float spL = brirOutL_[static_cast<size_t>(i)] + multiLfe_[static_cast<size_t>(i)];
                    float spR = brirOutR_[static_cast<size_t>(i)] + multiLfe_[static_cast<size_t>(i)];
                    float outL = multiDryL_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
                    float outR = multiDryR_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
                    headphoneEq_.processStereo(outL, outR);
                    outChunk[i * 2] = softLimitSample(outL);
                    outChunk[i * 2 + 1] = softLimitSample(outR);
                }
                offset += count;
            }
            return;
        }

        mediatool_openal::ScopedThreadContext ctxGuard(context_);
        int offset = 0;
        while (offset < numFrames) {
            const int count = std::min(frameSize_, numFrames - offset);
            const float* inChunk = inInterleaved + static_cast<size_t>(offset) * static_cast<size_t>(inChannels);
            float* outChunk = outInterleaved + static_cast<size_t>(offset) * 2u;
            for (int i = 0; i < count; ++i) {
                const float* fr = inChunk + static_cast<size_t>(i) * static_cast<size_t>(inChannels);
                float l = safe(fr[0]);
                float r = safe(fr[1]);
                if (inChannels >= 6) {
                    const float fc = safe(fr[2]) * 0.7071f;
                    const float lfe = safe(fr[3]) * 0.50f;
                    const float bl = safe(fr[4]) * 0.7071f;
                    const float br = safe(fr[5]) * 0.7071f;
                    l += fc + lfe + bl;
                    r += fc + lfe + br;
                    if (inChannels >= 8) {
                        l += safe(fr[6]) * 0.7071f;
                        r += safe(fr[7]) * 0.7071f;
                    }
                    l *= 0.70f;
                    r *= 0.70f;
                }
                downmixBuf_[static_cast<size_t>(i * 2)] = l;
                downmixBuf_[static_cast<size_t>(i * 2 + 1)] = r;
            }
            processBlockLocked(downmixBuf_.data(), outChunk, count);
            offset += count;
        }
    }

    void processInterleaved(const float* input, float* output, int numFrames) {
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || numFrames <= 0) {
            if (input && output && numFrames > 0) {
                std::copy(input, input + static_cast<size_t>(numFrames) * 2u, output);
            }
            return;
        }

        mediatool_openal::ScopedThreadContext ctxGuard(context_);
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
    bool hasTail() const {
        return hasTailCached_.load(std::memory_order_acquire);
    }
    int brirTailFrames() const {
        return brirConvolver_.isLoaded() ? brirConvolver_.irFrames() : 0;
    }

private:
    void applySourcePositionsLocked(float azimuthOffsetDeg, float angularVelRadPerSec = 0.0f) {
        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float halfAngleDeg = std::min(85.0f, 48.0f * widthNorm);
        const float distM = clampFinite(params_.distanceM, 0.5f, 5.0f, 1.5f);
        const float centerAz = params_.azimuthDeg + azimuthOffsetDeg;
        const float azL = centerAz - halfAngleDeg;
        const float azR = centerAz + halfAngleDeg;

        const auto posL = directionFromAngles(azL, params_.elevationDeg);
        const auto posR = directionFromAngles(azR, params_.elevationDeg);
        alSource3f(sources_[0], AL_POSITION, posL.x * distM, posL.y * distM, posL.z * distM);
        alSource3f(sources_[1], AL_POSITION, posR.x * distM, posR.y * distM, posR.z * distM);
        mediatool_openal::applySourceVelocityForOrbit(sources_[0], azL, params_.elevationDeg, distM, angularVelRadPerSec);
        mediatool_openal::applySourceVelocityForOrbit(sources_[1], azR, params_.elevationDeg, distM, angularVelRadPerSec);
        mediatool_openal::applySourceRadius(sources_[0], params_.sourceRadiusM);
        mediatool_openal::applySourceRadius(sources_[1], params_.sourceRadiusM);
        if (efxAvailable_) {
            mediatool_openal::applyRearHeadDirectFilter(sources_[0], directFilters_[0], posL, listenerYawDeg_, listenerPitchDeg_);
            mediatool_openal::applyRearHeadDirectFilter(sources_[1], directFilters_[1], posR, listenerYawDeg_, listenerPitchDeg_);
        }
    }

    void applyOpenAlParamsLocked() {
        if (!context_) return;
        const float azOffset = mediatool_openal::computeMotionAzimuthOffsetDeg(params_.motionMode, motionPhaseRad_);
        const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(params_.motionMode, motionPhaseRad_, params_.motionSpeedHz);
        applySourcePositionsLocked(azOffset, angVel);

        const float airAbs = mediatool_openal::airAbsorptionForRoom(params_.roomPreset);
        alSourcef(sources_[0], AL_AIR_ABSORPTION_FACTOR, airAbs);
        alSourcef(sources_[1], AL_AIR_ABSORPTION_FACTOR, airAbs);

        if (efxAvailable_ && effectSlot_ && reverbEffect_) {
            const bool wantRoom = params_.roomPreset > 0 && params_.roomWet > 0.001f;
            if (wantRoom) {
                const bool reverbDirty =
                    lastAppliedRoomPreset_ != params_.roomPreset ||
                    std::fabs(lastAppliedDecayScale_ - params_.reverbDecayScale) > 0.01f ||
                    std::fabs(lastAppliedBrightness_ - params_.reverbBrightness) > 0.01f ||
                    std::fabs(lastAppliedExternalization_ - params_.externalization) > 0.01f;
                if (reverbDirty) {
                    mediatool_openal::applyEaxReverbPreset(
                        reverbEffect_,
                        params_.roomPreset,
                        params_.reverbDecayScale,
                        params_.reverbBrightness,
                        params_.externalization
                    );
                    alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, static_cast<ALint>(reverbEffect_));
                    lastAppliedRoomPreset_ = params_.roomPreset;
                    lastAppliedDecayScale_ = params_.reverbDecayScale;
                    lastAppliedBrightness_ = params_.reverbBrightness;
                    lastAppliedExternalization_ = params_.externalization;
                }
                const float wetGain = clampFinite(params_.roomWet, 0.0f, 1.0f, 0.25f);
                alAuxiliaryEffectSlotf(effectSlot_, AL_EFFECTSLOT_GAIN, wetGain);
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(effectSlot_), 0, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(effectSlot_), 0, AL_FILTER_NULL);
            } else {
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
            }
        }

        if (efxAvailable_ && auxEffectSlot_ && auxEffect_) {
            const bool wantAux = params_.auxEffect > 0 && params_.auxEffectMix > 0.001f;
            if (wantAux) {
                if (lastAppliedAuxEffect_ != params_.auxEffect) {
                    mediatool_openal::applySpatialAuxEffect(auxEffect_, params_.auxEffect);
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, static_cast<ALint>(auxEffect_));
                    lastAppliedAuxEffect_ = params_.auxEffect;
                }
                const float mixGain = clampFinite(params_.auxEffectMix, 0.0f, 0.8f, 0.25f);
                alAuxiliaryEffectSlotf(auxEffectSlot_, AL_EFFECTSLOT_GAIN, mixGain);
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(auxEffectSlot_), 1, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(auxEffectSlot_), 1, AL_FILTER_NULL);
            } else {
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
            }
        }
    }

    void updateHasTailCacheLocked() {
        const bool tail = brirConvolver_.isLoaded() ||
            (efxAvailable_ && ((params_.roomPreset > 0 && params_.roomWet > 0.001f) || (params_.auxEffect > 0 && params_.auxEffectMix > 0.001f)));
        hasTailCached_.store(tail, std::memory_order_release);
    }

    void consumePendingOrientationLocked() {
        if (hasPendingOrientation_.exchange(false, std::memory_order_acquire)) {
            listenerYawDeg_ = pendingYawDeg_.load(std::memory_order_relaxed);
            listenerPitchDeg_ = pendingPitchDeg_.load(std::memory_order_relaxed);
            if (initialized_ && params_.motionMode == 3) {
                mediatool_openal::applyListenerOrientation(listenerYawDeg_, listenerPitchDeg_);
                applySourcePositionsLocked(0.0f, 0.0f);
            }
        }
    }

    void processBlockLocked(const float* inInterleaved, float* outInterleaved, int count) {
        consumePendingOrientationLocked();
        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float sideGain = widthNorm <= 1.0f ? widthNorm : (1.0f + (widthNorm - 1.0f) * 1.4f);
        const bool useBrir = brirConvolver_.isLoaded();

        if (useBrir) {
            const float distExcess = std::max(0.0f, clampFinite(params_.distanceM, 0.5f, 5.0f, 1.5f) - 1.0f);
            const float distAtten = 1.0f / (1.0f + 0.20f * distExcess);
            const float panNorm = clampFinite(params_.azimuthDeg, -90.0f, 90.0f, 0.0f) / 90.0f;
            const float panAngle = (panNorm + 1.0f) * (kPi * 0.25f);
            const float brirGainL = std::cos(panAngle) * 1.41421356f;
            const float brirGainR = std::sin(panAngle) * 1.41421356f;

            for (int i = 0; i < count; ++i) {
                const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                float procL = rawL, procR = rawR;
                if (params_.preserveBass) {
                    float bL = 0.0f, bR = 0.0f;
                    crossoverL_.split(rawL, bL, procL);
                    crossoverR_.split(rawR, bR, procR);
                    bassL_[static_cast<size_t>(i)] = bassDelayL_.process(bL);
                    bassR_[static_cast<size_t>(i)] = bassDelayR_.process(bR);
                }
                const float mid = 0.5f * (procL + procR);
                const float side = 0.5f * (procL - procR) * sideGain;
                brirInL_[static_cast<size_t>(i)] = (mid + side) * distAtten * brirGainL;
                brirInR_[static_cast<size_t>(i)] = (mid - side) * distAtten * brirGainR;
            }
            brirConvolver_.processStream(brirInL_.data(), brirInR_.data(), brirOutL_.data(), brirOutR_.data(), count, params_.brirSurroundUpmix);
            for (int i = 0; i < count; ++i) {
                if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
                else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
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

        // OpenAL Soft 3D Binaural + EFX EAX Reverb path
        if (params_.motionMode == 1 || params_.motionMode == 2) {
            const double speed = static_cast<double>(clampFinite(params_.motionSpeedHz, 0.02f, 0.35f, 0.08f));
            motionPhaseRad_ += 2.0 * static_cast<double>(kPi) * speed * (static_cast<double>(count) / static_cast<double>(sampleRate_));
            if (motionPhaseRad_ > 2.0 * static_cast<double>(kPi) * 1000.0) {
                motionPhaseRad_ = std::fmod(motionPhaseRad_, 2.0 * static_cast<double>(kPi));
            }
            const float azOffset = mediatool_openal::computeMotionAzimuthOffsetDeg(params_.motionMode, motionPhaseRad_);
            const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(params_.motionMode, motionPhaseRad_, params_.motionSpeedHz);
            applySourcePositionsLocked(azOffset, angVel);
        }
        for (int i = 0; i < count; ++i) {
            const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
            float procL = rawL, procR = rawR;
            if (params_.preserveBass) {
                float bL = 0.0f, bR = 0.0f;
                crossoverL_.split(rawL, bL, procL);
                crossoverR_.split(rawR, bR, procR);
                bassL_[static_cast<size_t>(i)] = bassDelayL_.process(bL);
                bassR_[static_cast<size_t>(i)] = bassDelayR_.process(bR);
            }
            const float mid = 0.5f * (procL + procR);
            const float side = 0.5f * (procL - procR) * sideGain;
            ringL_.pushSample(mid + side);
            ringR_.pushSample(mid - side);
        }

        for (int s = 0; s < 2; ++s) {
            ALint state = AL_INITIAL;
            alGetSourcei(sources_[s], AL_SOURCE_STATE, &state);
            if (state != AL_PLAYING) {
                alSourcePlay(sources_[s]);
            }
        }

        alcRenderSamplesSOFT(device_, renderOut_.data(), count);

        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);

            const float dryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float dryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
            float spL = renderOut_[static_cast<size_t>(i * 2)];
            float spR = renderOut_[static_cast<size_t>(i * 2 + 1)];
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
        std::lock_guard<std::mutex> lock(audioMutex_);
        initialized_ = false;
        hasTailCached_.store(false, std::memory_order_release);
        brirConvolver_.clear();
        if (context_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            if (sources_[0] || sources_[1]) {
                alSourceStopv(2, sources_);
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
                alSource3i(sources_[0], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                alSource3i(sources_[1], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                alSourcei(sources_[0], AL_DIRECT_FILTER, AL_FILTER_NULL);
                alSourcei(sources_[1], AL_DIRECT_FILTER, AL_FILTER_NULL);
                alDeleteSources(2, sources_);
                sources_[0] = 0;
                sources_[1] = 0;
            }
            if (buffers_[0] || buffers_[1]) {
                alDeleteBuffers(2, buffers_);
                buffers_[0] = 0;
                buffers_[1] = 0;
            }
            if (effectSlot_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                alDeleteAuxiliaryEffectSlots(1, &effectSlot_);
                effectSlot_ = 0;
            }
            if (reverbEffect_) {
                alDeleteEffects(1, &reverbEffect_);
                reverbEffect_ = 0;
            }
            if (auxEffectSlot_) {
                alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                alDeleteAuxiliaryEffectSlots(1, &auxEffectSlot_);
                auxEffectSlot_ = 0;
            }
            if (auxEffect_) {
                alDeleteEffects(1, &auxEffect_);
                auxEffect_ = 0;
            }
            if (directFilters_[0] || directFilters_[1]) {
                alDeleteFilters(2, directFilters_);
                directFilters_[0] = 0;
                directFilters_[1] = 0;
            }
        }
        if (alcGetCurrentContext() == context_) {
            alcMakeContextCurrent(nullptr);
        }
        if (context_) {
            alcDestroyContext(context_);
            context_ = nullptr;
        }
        if (device_) {
            alcCloseDevice(device_);
            device_ = nullptr;
        }
    }

    int sampleRate_;
    int frameSize_;
    std::string sofaPath_;
    std::string brirPath_;

    std::mutex audioMutex_;
    bool initialized_ = false;
    bool efxAvailable_ = false;
    int lastAppliedRoomPreset_ = -1;
    float lastAppliedDecayScale_ = -1.0f;
    float lastAppliedBrightness_ = -1.0f;
    float lastAppliedExternalization_ = -1.0f;
    int lastAppliedAuxEffect_ = -1;
    double motionPhaseRad_ = 0.0;
    float listenerYawDeg_ = 0.0f;
    float listenerPitchDeg_ = 0.0f;
    float wetMixEnvelope_ = 1.0f;

    SoundstageParams params_{};
    mediatool_openal::LR4Crossover crossoverL_{};
    mediatool_openal::LR4Crossover crossoverR_{};
    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};
    mediatool_openal::FixedDelayLine bassDelayL_{};
    mediatool_openal::FixedDelayLine bassDelayR_{};
    std::vector<float> bassL_;
    std::vector<float> bassR_;
    std::vector<float> renderOut_;

    TrueStereoBrirConvolver brirConvolver_{};
    std::vector<float> brirInL_;
    std::vector<float> brirInR_;
    std::vector<float> brirOutL_;
    std::vector<float> brirOutR_;
    std::vector<float> multiSpk_[7];
    std::vector<float> multiLfe_;
    std::vector<float> multiDryL_;
    std::vector<float> multiDryR_;
    std::vector<float> downmixBuf_;
    mediatool_openal::BiquadFilter lfeLowpass_{};
    mediatool_openal::FixedDelayLine lfeDelay_{};
    std::atomic<bool> hasPendingOrientation_{false};
    std::atomic<float> pendingYawDeg_{0.0f};
    std::atomic<float> pendingPitchDeg_{0.0f};
    std::atomic<bool> hasTailCached_{false};

    ALCdevice* device_ = nullptr;
    ALCcontext* context_ = nullptr;
    ALuint buffers_[2]{0, 0};
    ALuint sources_[2]{0, 0};
    ALuint effectSlot_ = 0;
    ALuint reverbEffect_ = 0;
    ALuint auxEffectSlot_ = 0;
    ALuint auxEffect_ = 0;
    ALuint directFilters_[2]{0, 0};
    mediatool_openal::MonoRingBuffer ringL_{};
    mediatool_openal::MonoRingBuffer ringR_{};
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
    jint hoaOrder,
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix,
    jboolean brirSurroundUpmix
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    SoundstageParams next{};
    next.enabled = (enabled == JNI_TRUE);
    next.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    next.elevationDeg = clampFinite(elevationDeg, -45.0f, 45.0f, 0.0f);
    next.azimuthDeg = clampFinite(azimuthDeg, -90.0f, 90.0f, 0.0f);
    next.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    next.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    next.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    next.preserveBass = (preserveBass == JNI_TRUE);
    next.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    next.sourceRadiusM = clampFinite(sourceRadiusM, 0.0f, 1.5f, 0.35f);
    next.reverbDecayScale = clampFinite(reverbDecayScale, 0.4f, 2.0f, 1.0f);
    next.reverbBrightness = clampFinite(reverbBrightness, 0.2f, 1.5f, 1.0f);
    next.motionMode = std::max(0, std::min(3, static_cast<int>(motionMode)));
    next.motionSpeedHz = clampFinite(motionSpeedHz, 0.02f, 0.35f, 0.08f);
    next.externalization = clampFinite(externalization, 0.0f, 1.0f, 0.5f);
    next.auxEffect = std::max(0, std::min(2, static_cast<int>(auxEffect)));
    next.auxEffectMix = clampFinite(auxEffectMix, 0.0f, 0.8f, 0.25f);
    next.brirSurroundUpmix = (brirSurroundUpmix == JNI_TRUE);
    session->updateParams(next);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeUpdateListenerOrientation(
    JNIEnv*,
    jobject,
    jlong handle,
    jfloat yawDeg,
    jfloat pitchDeg
) {
    if (handle == 0L) return;
    reinterpret_cast<RealtimeSpatialSession*>(handle)->updateListenerOrientation(yawDeg, pitchDeg);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeProcessInterleaved(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloatArray inputArray,
    jint inputChannels,
    jfloatArray outputArray,
    jint numFrames
) {
    if (handle == 0L || !inputArray || !outputArray || numFrames <= 0) return;
    const int safeCh = std::max(1, static_cast<int>(inputChannels));
    const jsize inLen = env->GetArrayLength(inputArray);
    const jsize outLen = env->GetArrayLength(outputArray);
    const int64_t needIn = static_cast<int64_t>(numFrames) * static_cast<int64_t>(safeCh);
    const int64_t needOut = static_cast<int64_t>(numFrames) * 2LL;
    if (inLen < needIn || outLen < needOut) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    jfloat* inPtr = env->GetFloatArrayElements(inputArray, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outputArray, nullptr);
    if (inPtr && outPtr) {
        session->processInterleavedMultiCh(inPtr, safeCh, outPtr, numFrames);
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
    jint inputChannels,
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
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix,
    jboolean brirSurroundUpmix,
    jfloat eqPreampDb,
    jintArray eqTypesJ,
    jfloatArray eqFreqsJ,
    jfloatArray eqGainsJ,
    jfloatArray eqQsJ,
    jboolean flushTail
) {
    mediatool_openal::ScopedRenderCancelReset cancelGuard;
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
    params.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    params.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    params.preserveBass = (preserveBass == JNI_TRUE);
    params.hoaOrder = (hoaOrder >= 3) ? 3 : 2;
    params.sourceRadiusM = clampFinite(sourceRadiusM, 0.0f, 1.5f, 0.35f);
    params.reverbDecayScale = clampFinite(reverbDecayScale, 0.4f, 2.0f, 1.0f);
    params.reverbBrightness = clampFinite(reverbBrightness, 0.2f, 1.5f, 1.0f);
    // Offline export keeps head-tracking (3) static while rendering orbit/sway (1, 2).
    params.motionMode = (motionMode == 1 || motionMode == 2) ? static_cast<int>(motionMode) : 0;
    params.motionSpeedHz = clampFinite(motionSpeedHz, 0.02f, 0.35f, 0.08f);
    params.externalization = clampFinite(externalization, 0.0f, 1.0f, 0.5f);
    params.auxEffect = std::max(0, std::min(2, static_cast<int>(auxEffect)));
    params.auxEffectMix = clampFinite(auxEffectMix, 0.0f, 0.8f, 0.25f);
    params.brirSurroundUpmix = (brirSurroundUpmix == JNI_TRUE);
    session.updateParams(params);
    int eqCount = 0;
    if (eqTypesJ && eqFreqsJ && eqGainsJ && eqQsJ) {
        eqCount = std::min<int>(
            mediatool_spatial::kMaxEqBands,
            std::min<int>(
                std::min<int>(env->GetArrayLength(eqTypesJ), env->GetArrayLength(eqFreqsJ)),
                std::min<int>(env->GetArrayLength(eqGainsJ), env->GetArrayLength(eqQsJ))
            )
        );
    }
    if (eqCount > 0) {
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

    const int inCh = (inputChannels == 6 || inputChannels == 8) ? static_cast<int>(inputChannels) : 2;
    const int blockFrames = session.frameSize();
    std::vector<float> inBuf(static_cast<size_t>(blockFrames) * static_cast<size_t>(inCh), 0.0f);
    std::vector<float> outBuf(static_cast<size_t>(blockFrames) * 2u, 0.0f);

    while (inFile.good()) {
        if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
        inFile.read(
            reinterpret_cast<char*>(inBuf.data()),
            static_cast<std::streamsize>(inBuf.size() * sizeof(float))
        );
        const std::streamsize bytesRead = inFile.gcount();
        const int framesRead = static_cast<int>(bytesRead / static_cast<std::streamsize>(inCh * static_cast<int>(sizeof(float))));
        if (framesRead <= 0) break;
        if (framesRead < blockFrames) {
            std::fill(inBuf.begin() + static_cast<std::ptrdiff_t>(framesRead * inCh), inBuf.end(), 0.0f);
        }
        session.processInterleavedMultiCh(inBuf.data(), inCh, outBuf.data(), framesRead);
        outFile.write(
            reinterpret_cast<const char*>(outBuf.data()),
            static_cast<std::streamsize>(framesRead * 2 * sizeof(float))
        );
        if (!outFile) return JNI_FALSE;
    }

    // Flush natural room/BRIR reverb tail dynamically (matches BRIR IR length up to 4.0s, min 0.45s).
    if (flushTail == JNI_TRUE && params.enabled && session.hasTail()) {
        std::fill(inBuf.begin(), inBuf.end(), 0.0f);
        const int minTailFrames = static_cast<int>(std::ceil(0.45f * static_cast<float>(session.sampleRate())));
        const int maxTailFrames = session.sampleRate() * 4;
        const int brirTail = session.brirTailFrames();
        const int totalTailFrames = std::min(maxTailFrames, std::max(minTailFrames, brirTail));
        const int fadeFrames = std::min(totalTailFrames / 3, static_cast<int>(std::ceil(0.20f * static_cast<float>(session.sampleRate()))));
        const int fadeStart = std::max(0, totalTailFrames - fadeFrames);
        int writtenTail = 0;
        while (writtenTail < totalTailFrames) {
            if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
            const int step = std::min(blockFrames, totalTailFrames - writtenTail);
            session.processInterleavedMultiCh(inBuf.data(), inCh, outBuf.data(), blockFrames);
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
    int count = 0;
    if (typesJ && freqsJ && gainsJ && qsJ) {
        count = std::min<int>(
            mediatool_spatial::kMaxEqBands,
            std::min<int>(
                std::min<int>(env->GetArrayLength(typesJ), env->GetArrayLength(freqsJ)),
                std::min<int>(env->GetArrayLength(gainsJ), env->GetArrayLength(qsJ))
            )
        );
    }
    if (count <= 0) {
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

extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeSetRenderCancelled(
    JNIEnv*,
    jobject,
    jboolean cancelled
) {
    mediatool_openal::setRenderCancelled(cancelled == JNI_TRUE);
}
