#include <jni.h>
#include <android/log.h>
#include "openal_spatial_common.h"
#include "spatial_response.h"
#include "steam_sofa_binaural.h"

#include "headphone_eq.h"
#include <new>
#include "pffft.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace {

using mediatool_openal::kPi;
using mediatool_openal::kBassCrossoverHz;
using mediatool_openal::clampFinite;
using mediatool_openal::softLimitSample;
using mediatool_openal::directionFromAngles;

constexpr const char* kTag = "MediaToolRealtimeSpatial";

// SIMD-accelerated Real-FFT powered by PFFFT (ARM NEON on arm64/armv7, SSE on x86_64).
class RealFft {
public:
    RealFft() = default;
    ~RealFft() { release(); }
    RealFft(const RealFft&) = delete;
    RealFft& operator=(const RealFft&) = delete;

    bool configure(int n) {
        release();
        n_ = n;
        half_ = n / 2;
        invN_ = 1.0f / static_cast<float>(n_);
        setup_ = pffft_new_setup(n_, PFFFT_REAL);
        inBuf_ = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(n_) * sizeof(float)));
        outBuf_ = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(n_) * sizeof(float)));
        workBuf_ = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(n_) * sizeof(float)));
        if (!setup_ || !inBuf_ || !outBuf_ || !workBuf_) { release(); return false; }
        return true;
    }

    void release() {
        if (setup_) { pffft_destroy_setup(setup_); setup_ = nullptr; }
        if (inBuf_) { pffft_aligned_free(inBuf_); inBuf_ = nullptr; }
        if (outBuf_) { pffft_aligned_free(outBuf_); outBuf_ = nullptr; }
        if (workBuf_) { pffft_aligned_free(workBuf_); workBuf_ = nullptr; }
        n_ = 0;
        half_ = 0;
    }

    // timeIn: N real samples -> outRe, outIm: N/2 + 1 complex bins
    void forward(const float* timeIn, float* outRe, float* outIm) {
        if (!setup_ || !inBuf_ || !outBuf_) return;
        std::memcpy(inBuf_, timeIn, static_cast<size_t>(n_) * sizeof(float));
        pffft_transform_ordered(setup_, inBuf_, outBuf_, workBuf_, PFFFT_FORWARD);
        // PFFFT ordered real format: out[0]=DC, out[1]=Nyquist, out[2k]=Re(k), out[2k+1]=Im(k)
        outRe[0] = outBuf_[0];
        outIm[0] = 0.0f;
        outRe[half_] = outBuf_[1];
        outIm[half_] = 0.0f;
        for (int k = 1; k < half_; ++k) {
            outRe[k] = outBuf_[2 * k];
            outIm[k] = outBuf_[2 * k + 1];
        }
    }

    // inRe, inIm: N/2 + 1 complex bins -> timeOut: N real samples (scaled by 1/N)
    void inverse(const float* inRe, const float* inIm, float* timeOut) {
        if (!setup_ || !inBuf_ || !outBuf_) return;
        inBuf_[0] = inRe[0];
        inBuf_[1] = inRe[half_];
        for (int k = 1; k < half_; ++k) {
            inBuf_[2 * k] = inRe[k];
            inBuf_[2 * k + 1] = inIm[k];
        }
        pffft_transform_ordered(setup_, inBuf_, outBuf_, workBuf_, PFFFT_BACKWARD);
        for (int i = 0; i < n_; ++i) {
            timeOut[i] = outBuf_[i] * invN_;
        }
    }

    int size() const { return n_; }
    int halfBins() const { return half_ + 1; }

private:
    int n_ = 0;
    int half_ = 0;
    float invN_ = 1.0f;
    PFFFT_Setup* setup_ = nullptr;
    float* inBuf_ = nullptr;
    float* outBuf_ = nullptr;
    float* workBuf_ = nullptr;
};

// ARM NEON-accelerated complex spectrum multiply-accumulate (L & R ears simultaneously).
inline void accumulateComplexSpectrum(
    const float* xRe,
    const float* xIm,
    const float* hLRe,
    const float* hLIm,
    const float* hRRe,
    const float* hRIm,
    float* yLRe,
    float* yLIm,
    float* yRRe,
    float* yRIm,
    int count
) {
    int k = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    const int vecEnd = count & ~3;
    for (; k < vecEnd; k += 4) {
        const float32x4_t xr = vld1q_f32(xRe + k);
        const float32x4_t xi = vld1q_f32(xIm + k);

        const float32x4_t hlr = vld1q_f32(hLRe + k);
        const float32x4_t hli = vld1q_f32(hLIm + k);
        float32x4_t ylr = vld1q_f32(yLRe + k);
        float32x4_t yli = vld1q_f32(yLIm + k);
        ylr = vmlaq_f32(ylr, xr, hlr);
        ylr = vmlsq_f32(ylr, xi, hli);
        yli = vmlaq_f32(yli, xr, hli);
        yli = vmlaq_f32(yli, xi, hlr);
        vst1q_f32(yLRe + k, ylr);
        vst1q_f32(yLIm + k, yli);

        const float32x4_t hrr = vld1q_f32(hRRe + k);
        const float32x4_t hri = vld1q_f32(hRIm + k);
        float32x4_t yrr = vld1q_f32(yRRe + k);
        float32x4_t yri = vld1q_f32(yRIm + k);
        yrr = vmlaq_f32(yrr, xr, hrr);
        yrr = vmlsq_f32(yrr, xi, hri);
        yri = vmlaq_f32(yri, xr, hri);
        yri = vmlaq_f32(yri, xi, hrr);
        vst1q_f32(yRRe + k, yrr);
        vst1q_f32(yRIm + k, yri);
    }
#endif
    for (; k < count; ++k) {
        const float xR = xRe[k], xI = xIm[k];
        yLRe[k] += (xR * hLRe[k] - xI * hLIm[k]);
        yLIm[k] += (xR * hLIm[k] + xI * hLRe[k]);
        yRRe[k] += (xR * hRRe[k] - xI * hRIm[k]);
        yRIm[k] += (xR * hRIm[k] + xI * hRRe[k]);
    }
}

// Schroeder/Moorer All-Pass filter for flat-magnitude surround decorrelation (no comb-filtering).
struct AllPassFilter {
    void configure(int delaySamples, float feedback) {
        delay_ = std::max(1, delaySamples);
        g_ = clampFinite(feedback, -0.85f, 0.85f, 0.55f);
        buf_.assign(static_cast<size_t>(delay_), 0.0f);
        pos_ = 0;
    }

    void reset() {
        std::fill(buf_.begin(), buf_.end(), 0.0f);
        pos_ = 0;
    }

    void release() {
        std::vector<float>().swap(buf_);
        delay_ = 1;
        pos_ = 0;
    }

    inline float process(float x) {
        if (buf_.empty()) return x;
        const float delayed = buf_[pos_];
        const float y = -g_ * x + delayed;
        buf_[pos_] = x + g_ * y;
        if (++pos_ >= buf_.size()) pos_ = 0;
        return y;
    }

private:
    int delay_ = 1;
    float g_ = 0.55f;
    size_t pos_ = 0;
    std::vector<float> buf_;
};

// 2-Stage Non-Uniform Partitioned Real-FFT + NEON True-Stereo / 7.1 (14-filter) BRIR Convolver.
// Short stage (blockSize_) covers the first 4 blocks (~42.7 ms @ 48 kHz) at zero extra latency;
// Long stage (4 * blockSize_) covers the complete admitted measured IR.
class TrueStereoBrirConvolver {
public:
    static constexpr int kShortPartitionsMax = 4;
    static constexpr int kLongBlockFactor = 4;

    bool loadWav(const std::string& path, int targetSampleRate, int blockSize, bool cancellable) {
        clear();
        if (path.empty() || blockSize <= 0) return false;

        std::ifstream file(path, std::ios::binary);
        if (!file) return false;
        file.seekg(0, std::ios::end);
        const std::streampos fileEnd = file.tellg();
        if (fileEnd < std::streampos(12)) return false;
        file.seekg(0, std::ios::beg);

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
            const std::streampos chunkStart = file.tellg();
            if (chunkStart < std::streampos(0) || chunkStart > fileEnd ||
                static_cast<uint64_t>(fileEnd - chunkStart) < chunkSize) return false;

            if (std::memcmp(chunkId, "fmt ", 4) == 0 && chunkSize >= 16) {
                // Only the standard/extensible fields are needed; never allocate from an untrusted chunk size.
                const uint32_t fmtBytes = std::min<uint32_t>(chunkSize, 40u);
                std::vector<uint8_t> fmt(fmtBytes);
                file.read(reinterpret_cast<char*>(fmt.data()), static_cast<std::streamsize>(fmtBytes));
                if (!file) return false;
                std::memcpy(&audioFormat, fmt.data() + 0, 2);
                std::memcpy(&numChannels, fmt.data() + 2, 2);
                std::memcpy(&sampleRate, fmt.data() + 4, 4);
                std::memcpy(&bitsPerSample, fmt.data() + 14, 2);
                if (audioFormat == 0xFFFE) {
                    if (fmtBytes < 40) return false;
                    std::memcpy(&audioFormat, fmt.data() + 24, 2);
                }
                file.seekg(chunkStart + static_cast<std::streamoff>(chunkSize));
            } else if (std::memcmp(chunkId, "data", 4) == 0) {
                const bool supportedFormat = (audioFormat == 1 &&
                    (bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32)) ||
                    (audioFormat == 3 && bitsPerSample == 32);
                if (!supportedFormat || sampleRate < 8000 || sampleRate > 192000 ||
                    targetSampleRate < 8000 || targetSampleRate > 192000 ||
                    (numChannels != 2 && numChannels != 4 && numChannels != 14 && numChannels != 16)) return false;
                const uint32_t stride = numChannels * (bitsPerSample / 8u);
                if (chunkSize == 0 || chunkSize % stride != 0) return false;
                // All-or-nothing admission. Never shorten the measured response.
                if (chunkSize > 16u * 1024u * 1024u) return false;
                const uint64_t rawFrames = chunkSize / stride;
                const uint64_t targetFrames = std::max<uint64_t>(1,
                    (rawFrames * static_cast<uint64_t>(targetSampleRate) + sampleRate - 1) / sampleRate);
                const uint64_t speakers = (numChannels >= 14) ? 7u : 2u;
                const uint64_t filters = speakers * 2u;
                // Conservative bound: decoded/resampled IR plus both FFT banks and
                // input spectra, rounding overhead and working space. Mirrored in BrirWavInfo.
                const uint64_t peakBytes = 32ull * 1024u * 1024u + chunkSize
                    + 4u * filters * (rawFrames + targetFrames)
                    + 16u * (filters + speakers) * (targetFrames + 8u * static_cast<uint64_t>(blockSize)) + 20u * targetFrames;
                if (peakBytes > 256ull * 1024u * 1024u) return false;
                pcmData.resize(chunkSize);
                file.read(reinterpret_cast<char*>(pcmData.data()), static_cast<std::streamsize>(chunkSize));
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
                int32_t s = static_cast<int32_t>(p[0]) |
                            (static_cast<int32_t>(p[1]) << 8) |
                            (static_cast<int32_t>(p[2]) << 16);
                if (s & 0x800000) s -= 0x1000000;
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
            if (cancellable && (f & 4095u) == 0 && mediatool_openal::isRenderCancelled()) return false;
            const uint8_t* base = pcmData.data() + f * frameStride;
            if (numChannels == 4) {
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[1][f] = decodeSample(base + 1 * bytesPerSample);
                ch[2][f] = decodeSample(base + 2 * bytesPerSample);
                ch[3][f] = decodeSample(base + 3 * bytesPerSample);
            } else if (numChannels == 14 || numChannels == 16) {
                // HeSuVi 7.1 standard 14-ch order (16-ch HeSuVi WAVs carry 14-ch HeSuVi + 2 aux channels):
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
            } else {
                ch[0][f] = decodeSample(base + 0 * bytesPerSample);
                ch[3][f] = decodeSample(base + 1 * bytesPerSample);
            }
        }

        std::vector<uint8_t>().swap(pcmData); // Release raw bytes before allocating resampled channels.

        // Energy normalization across front AND surround speakers for 7.1 BRIR headroom safety.
        double frontEnergyL = 0.0;
        double frontEnergyR = 0.0;
        for (size_t i = 0; i < rawFrames; ++i) {
            frontEnergyL += static_cast<double>(ch[0][i]) * ch[0][i] + static_cast<double>(ch[2][i]) * ch[2][i];
            frontEnergyR += static_cast<double>(ch[1][i]) * ch[1][i] + static_cast<double>(ch[3][i]) * ch[3][i];
        }
        double refEnergy = 0.5 * (frontEnergyL + frontEnergyR);
        if (numSpk == 7) {
            double totalEnergyL = frontEnergyL;
            double totalEnergyR = frontEnergyR;
            for (int s = 2; s < 7; ++s) {
                for (size_t i = 0; i < rawFrames; ++i) {
                    const double eL = static_cast<double>(ch[s * 2][i]);
                    const double eR = static_cast<double>(ch[s * 2 + 1][i]);
                    totalEnergyL += eL * eL;
                    totalEnergyR += eR * eR;
                }
            }
            // Weighted blend between stereo-front energy and 7-speaker average energy so
            // both 2-ch and 5.1/7.1 sources stay well within headroom without sounding quiet.
            const double avgAll = 0.5 * (totalEnergyL + totalEnergyR) * (2.0 / 7.0);
            refEnergy = std::max(refEnergy, avgAll * 1.15);
        }

        const bool rateChanged = static_cast<int>(sampleRate) != targetSampleRate;
        const int cutoffHz = std::min(6000, std::min(static_cast<int>(sampleRate), targetSampleRate) / 4);
        const double before = rateChanged ? mediatool_spatial::frontBandEnergy(ch, sampleRate, cutoffHz) : 0;
        // Blackman-windowed 16-tap sinc resampler with anti-aliasing cutoff (preserves HF pinna cues).
        if (static_cast<int>(sampleRate) != targetSampleRate) {
            const double ratio = static_cast<double>(targetSampleRate) / static_cast<double>(sampleRate);
            const size_t newFrames = std::max<size_t>(1, static_cast<size_t>(std::llround(rawFrames * ratio)));
            const double cutoff = std::min(1.0, ratio);
            constexpr int kHalfTaps = 16;
            const double invHalfTaps = 1.0 / static_cast<double>(kHalfTaps);
            for (int c = 0; c < numIr; ++c) {
                std::vector<float> resampled(newFrames, 0.0f);
                const float* src = ch[c].data();
                const int64_t srcLen = static_cast<int64_t>(rawFrames);
                for (size_t i = 0; i < newFrames; ++i) {
                    if (cancellable && (i & 1023u) == 0 && mediatool_openal::isRenderCancelled()) return false;
                    const double srcPos = static_cast<double>(i) / ratio;
                    const int64_t center = static_cast<int64_t>(std::floor(srcPos));
                    double acc = 0.0;
                    double wSum = 0.0;
                    for (int t = -kHalfTaps + 1; t <= kHalfTaps; ++t) {
                        const int64_t idx = center + t;
                        if (idx < 0 || idx >= srcLen) continue;
                        const double dx = srcPos - static_cast<double>(idx);
                        const double absDx = std::fabs(dx);
                        if (absDx >= static_cast<double>(kHalfTaps)) continue;
                        const double u = kPi * cutoff * dx;
                        const double sincVal = (std::fabs(u) < 1e-8) ? 1.0 : (std::sin(u) / u);
                        // Blackman window centered at 0 over [-kHalfTaps, +kHalfTaps]
                        const double wn = 0.5 * (dx * invHalfTaps + 1.0);
                        const double win = 0.42 - 0.5 * std::cos(2.0 * kPi * wn) + 0.08 * std::cos(4.0 * kPi * wn);
                        const double w = cutoff * sincVal * win;
                        acc += static_cast<double>(src[idx]) * w;
                        wSum += w;
                    }
                    resampled[i] = (std::fabs(wSum) > 1e-9) ? static_cast<float>(acc / wSum) : 0.0f;
                }
                ch[c].swap(resampled);
            }
        }

        // Preserve every resampled frame, including late reflections and trailing zeros.
        const size_t irFrames = ch[0].size();
        if (irFrames == 0) return false;

        float irScale = static_cast<float>(1.0 / std::sqrt(std::max(1e-8, refEnergy)));
        if (rateChanged) {
            const double after = mediatool_spatial::frontBandEnergy(ch, targetSampleRate, cutoffHz);
            const double ratio = static_cast<double>(targetSampleRate) / sampleRate;
            irScale *= static_cast<float>(mediatool_spatial::kernelGain(before, after, ratio));
        }
        for (int c = 0; c < numIr; ++c) {
            for (size_t i = 0; i < irFrames; ++i) {
                ch[c][i] *= irScale;
            }
        }

        // Locate the first significant direct arrival, then its local peak.
        // A louder late reflection must not move the dry/bass timeline.
        directDelaySamples_ = mediatool_spatial::estimateBrirFrontDelay(
            ch[0].data(), ch[3].data(), irFrames, targetSampleRate);

        blockSize_ = blockSize;
        fftSize_ = 1;
        while (fftSize_ < blockSize_ * 2) fftSize_ <<= 1;
        halfBins_ = (fftSize_ / 2) + 1;
        if (!realFft_.configure(fftSize_)) { clear(); return false; }
        irFrames_ = irFrames;
        numSpeakers_ = numSpk;

        const size_t shortLimitSamples = static_cast<size_t>(kShortPartitionsMax) * static_cast<size_t>(blockSize_);
        const size_t shortSamples = std::min(irFrames, shortLimitSamples);
        numShortPartitions_ = static_cast<int>((shortSamples + static_cast<size_t>(blockSize_) - 1u) / static_cast<size_t>(blockSize_));
        if (numShortPartitions_ <= 0) return false;

        timeTmp_.assign(static_cast<size_t>(fftSize_), 0.0f);
        const size_t shortStride = static_cast<size_t>(halfBins_);
        for (int c = 0; c < numIr; ++c) {
            irRe_[c].assign(static_cast<size_t>(numShortPartitions_) * shortStride, 0.0f);
            irIm_[c].assign(static_cast<size_t>(numShortPartitions_) * shortStride, 0.0f);
            for (int p = 0; p < numShortPartitions_; ++p) {
                std::fill(timeTmp_.begin(), timeTmp_.end(), 0.0f);
                const size_t start = static_cast<size_t>(p) * static_cast<size_t>(blockSize_);
                const size_t copyLen = std::min<size_t>(static_cast<size_t>(blockSize_), shortSamples - start);
                for (size_t i = 0; i < copyLen; ++i) timeTmp_[i] = ch[c][start + i];
                const size_t dstOff = static_cast<size_t>(p) * shortStride;
                realFft_.forward(timeTmp_.data(), irRe_[c].data() + dstOff, irIm_[c].data() + dstOff);
            }
        }

        // Long stage for reverb tail beyond 4 * blockSize_ (~42.7 ms @ 48 kHz)
        longBlockSize_ = blockSize_ * kLongBlockFactor;
        longFftSize_ = fftSize_ * kLongBlockFactor;
        longHalfBins_ = (longFftSize_ / 2) + 1;
        if (irFrames > shortLimitSamples) {
            const size_t tailSamples = irFrames - shortLimitSamples;
            numLongPartitions_ = static_cast<int>((tailSamples + static_cast<size_t>(longBlockSize_) - 1u) / static_cast<size_t>(longBlockSize_));
            if (!longFft_.configure(longFftSize_)) { clear(); return false; }
            longTimeTmp_.assign(static_cast<size_t>(longFftSize_), 0.0f);
            const size_t longStride = static_cast<size_t>(longHalfBins_);
            for (int c = 0; c < numIr; ++c) {
                longIrRe_[c].assign(static_cast<size_t>(numLongPartitions_) * longStride, 0.0f);
                longIrIm_[c].assign(static_cast<size_t>(numLongPartitions_) * longStride, 0.0f);
                for (int p = 0; p < numLongPartitions_; ++p) {
                    if (cancellable && mediatool_openal::isRenderCancelled()) return false;
                    std::fill(longTimeTmp_.begin(), longTimeTmp_.end(), 0.0f);
                    const size_t start = shortLimitSamples + static_cast<size_t>(p) * static_cast<size_t>(longBlockSize_);
                    const size_t copyLen = std::min<size_t>(static_cast<size_t>(longBlockSize_), irFrames - start);
                    for (size_t i = 0; i < copyLen; ++i) longTimeTmp_[i] = ch[c][start + i];
                    const size_t dstOff = static_cast<size_t>(p) * longStride;
                    longFft_.forward(longTimeTmp_.data(), longIrRe_[c].data() + dstOff, longIrIm_[c].data() + dstOff);
                }
            }
            for (int s = 0; s < numSpeakers_; ++s) {
                longFdlRe_[s].assign(static_cast<size_t>(numLongPartitions_) * longStride, 0.0f);
                longFdlIm_[s].assign(static_cast<size_t>(numLongPartitions_) * longStride, 0.0f);
                longInBuf_[s].assign(static_cast<size_t>(longBlockSize_), 0.0f);
            }
            for (int ear = 0; ear < 2; ++ear) {
                longOverlap_[ear].assign(static_cast<size_t>(longBlockSize_), 0.0f);
                longOut_[ear].assign(static_cast<size_t>(longBlockSize_), 0.0f);
                longAccumRe_[ear].assign(longStride, 0.0f);
                longAccumIm_[ear].assign(longStride, 0.0f);
            }
        } else {
            numLongPartitions_ = 0;
        }

        for (int s = 0; s < numSpeakers_; ++s) {
            fdlRe_[s].assign(static_cast<size_t>(numShortPartitions_) * shortStride, 0.0f);
            fdlIm_[s].assign(static_cast<size_t>(numShortPartitions_) * shortStride, 0.0f);
            upmixBuf_[s].assign(static_cast<size_t>(blockSize_), 0.0f);
            fifoIn_[s].assign(static_cast<size_t>(blockSize_), 0.0f);
        }
        for (int ear = 0; ear < 2; ++ear) {
            overlap_[ear].assign(static_cast<size_t>(blockSize_), 0.0f);
            accumRe_[ear].assign(shortStride, 0.0f);
            accumIm_[ear].assign(shortStride, 0.0f);
            fifoOut_[ear].assign(static_cast<size_t>(blockSize_) * 2u, 0.0f);
            fifoBlockOut_[ear].assign(static_cast<size_t>(blockSize_), 0.0f);
        }

        // Configure 2-stage Schroeder All-Pass decorrelators for Stereo -> 7.1 surround channels.
        apSide1_.configure(std::max(17, targetSampleRate * 73 / 10000), 0.58f);  // ~7.3 ms
        apSide2_.configure(std::max(29, targetSampleRate * 119 / 10000), 0.54f); // ~11.9 ms
        apRear1_.configure(std::max(37, targetSampleRate * 137 / 10000), 0.58f); // ~13.7 ms
        apRear2_.configure(std::max(53, targetSampleRate * 193 / 10000), 0.54f); // ~19.3 ms

        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
        fdlPos_ = 0;
        longFdlPos_ = 0;
        longSubIdx_ = 0;
        loaded_ = true;
        return true;
    }

    void reset() {
        if (!loaded_) return;
        for (int s = 0; s < numSpeakers_; ++s) {
            std::fill(fdlRe_[s].begin(), fdlRe_[s].end(), 0.0f);
            std::fill(fdlIm_[s].begin(), fdlIm_[s].end(), 0.0f);
            std::fill(fifoIn_[s].begin(), fifoIn_[s].end(), 0.0f);
            if (numLongPartitions_ > 0) {
                std::fill(longFdlRe_[s].begin(), longFdlRe_[s].end(), 0.0f);
                std::fill(longFdlIm_[s].begin(), longFdlIm_[s].end(), 0.0f);
                std::fill(longInBuf_[s].begin(), longInBuf_[s].end(), 0.0f);
            }
        }
        for (int ear = 0; ear < 2; ++ear) {
            std::fill(overlap_[ear].begin(), overlap_[ear].end(), 0.0f);
            std::fill(fifoOut_[ear].begin(), fifoOut_[ear].end(), 0.0f);
            std::fill(fifoBlockOut_[ear].begin(), fifoBlockOut_[ear].end(), 0.0f);
            if (numLongPartitions_ > 0) {
                std::fill(longOverlap_[ear].begin(), longOverlap_[ear].end(), 0.0f);
                std::fill(longOut_[ear].begin(), longOut_[ear].end(), 0.0f);
            }
        }
        apSide1_.reset();
        apSide2_.reset();
        apRear1_.reset();
        apRear2_.reset();
        fdlPos_ = 0;
        longFdlPos_ = 0;
        longSubIdx_ = 0;
        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
    }

    void clear() {
        loaded_ = false;
        numSpeakers_ = 2;
        numShortPartitions_ = 0;
        numLongPartitions_ = 0;
        halfBins_ = 0;
        longHalfBins_ = 0;
        irFrames_ = 0;
        fdlPos_ = 0;
        longFdlPos_ = 0;
        longSubIdx_ = 0;
        directDelaySamples_ = 0;
        fifoInPos_ = 0;
        fifoOutRead_ = 0;
        fifoOutCount_ = 0;
        for (int c = 0; c < 14; ++c) {
            std::vector<float>().swap(irRe_[c]);
            std::vector<float>().swap(irIm_[c]);
            std::vector<float>().swap(longIrRe_[c]);
            std::vector<float>().swap(longIrIm_[c]);
        }
        for (int s = 0; s < 7; ++s) {
            std::vector<float>().swap(fdlRe_[s]);
            std::vector<float>().swap(fdlIm_[s]);
            std::vector<float>().swap(longFdlRe_[s]);
            std::vector<float>().swap(longFdlIm_[s]);
            std::vector<float>().swap(longInBuf_[s]);
            std::vector<float>().swap(upmixBuf_[s]);
            std::vector<float>().swap(fifoIn_[s]);
        }
        for (int ear = 0; ear < 2; ++ear) {
            std::vector<float>().swap(overlap_[ear]);
            std::vector<float>().swap(accumRe_[ear]);
            std::vector<float>().swap(accumIm_[ear]);
            std::vector<float>().swap(longOverlap_[ear]);
            std::vector<float>().swap(longOut_[ear]);
            std::vector<float>().swap(longAccumRe_[ear]);
            std::vector<float>().swap(longAccumIm_[ear]);
            std::vector<float>().swap(fifoOut_[ear]);
            std::vector<float>().swap(fifoBlockOut_[ear]);
        }
        std::vector<float>().swap(timeTmp_);
        std::vector<float>().swap(longTimeTmp_);
        realFft_.release();
        longFft_.release();
        apSide1_.release();
        apSide2_.release();
        apRear1_.release();
        apRear2_.release();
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
        const size_t shortStride = static_cast<size_t>(halfBins_);
        const size_t slotOff = static_cast<size_t>(fdlPos_) * shortStride;

        for (int s = 0; s < spkCount; ++s) {
            std::copy(inSpk[s], inSpk[s] + blockSize_, timeTmp_.data());
            std::fill(timeTmp_.begin() + blockSize_, timeTmp_.end(), 0.0f);
            realFft_.forward(timeTmp_.data(), fdlRe_[s].data() + slotOff, fdlIm_[s].data() + slotOff);
        }
        for (int s = spkCount; s < numSpeakers_; ++s) {
            float* curRe = fdlRe_[s].data() + slotOff;
            float* curIm = fdlIm_[s].data() + slotOff;
            std::fill(curRe, curRe + shortStride, 0.0f);
            std::fill(curIm, curIm + shortStride, 0.0f);
        }

        std::fill(accumRe_[0].begin(), accumRe_[0].end(), 0.0f);
        std::fill(accumIm_[0].begin(), accumIm_[0].end(), 0.0f);
        std::fill(accumRe_[1].begin(), accumRe_[1].end(), 0.0f);
        std::fill(accumIm_[1].begin(), accumIm_[1].end(), 0.0f);

        for (int p = 0; p < numShortPartitions_; ++p) {
            int fdlIdx = fdlPos_ - p;
            if (fdlIdx < 0) fdlIdx += numShortPartitions_;
            const size_t fOff = static_cast<size_t>(fdlIdx) * shortStride;
            const size_t hOff = static_cast<size_t>(p) * shortStride;

            for (int s = 0; s < spkCount; ++s) {
                accumulateComplexSpectrum(
                    fdlRe_[s].data() + fOff, fdlIm_[s].data() + fOff,
                    irRe_[s * 2].data() + hOff, irIm_[s * 2].data() + hOff,
                    irRe_[s * 2 + 1].data() + hOff, irIm_[s * 2 + 1].data() + hOff,
                    accumRe_[0].data(), accumIm_[0].data(),
                    accumRe_[1].data(), accumIm_[1].data(),
                    halfBins_
                );
            }
        }

        realFft_.inverse(accumRe_[0].data(), accumIm_[0].data(), timeTmp_.data());
        for (int i = 0; i < blockSize_; ++i) {
            outL[i] = timeTmp_[static_cast<size_t>(i)] + overlap_[0][static_cast<size_t>(i)];
            overlap_[0][static_cast<size_t>(i)] = timeTmp_[static_cast<size_t>(i + blockSize_)];
        }

        realFft_.inverse(accumRe_[1].data(), accumIm_[1].data(), timeTmp_.data());
        for (int i = 0; i < blockSize_; ++i) {
            outR[i] = timeTmp_[static_cast<size_t>(i)] + overlap_[1][static_cast<size_t>(i)];
            overlap_[1][static_cast<size_t>(i)] = timeTmp_[static_cast<size_t>(i + blockSize_)];
        }

        fdlPos_ = (fdlPos_ + 1) % numShortPartitions_;

        // Long stage: add pre-computed tail slice for this sub-block, accumulate input,
        // and trigger long-block FFT once every 4 short blocks (bit-exact alignment at 4*B).
        if (numLongPartitions_ > 0) {
            const size_t subOff = static_cast<size_t>(longSubIdx_) * static_cast<size_t>(blockSize_);
            for (int i = 0; i < blockSize_; ++i) {
                outL[i] += longOut_[0][subOff + static_cast<size_t>(i)];
                outR[i] += longOut_[1][subOff + static_cast<size_t>(i)];
            }
            for (int s = 0; s < spkCount; ++s) {
                std::copy(inSpk[s], inSpk[s] + blockSize_, longInBuf_[s].data() + subOff);
            }
            for (int s = spkCount; s < numSpeakers_; ++s) {
                std::fill(longInBuf_[s].data() + subOff, longInBuf_[s].data() + subOff + blockSize_, 0.0f);
            }

            ++longSubIdx_;
            if (longSubIdx_ == kLongBlockFactor) {
                longSubIdx_ = 0;
                processLongStage(spkCount);
            }
        }
    }

    void processBlock(const float* inL, const float* inR, float* outL, float* outR, bool upmix71 = false) {
        if (!loaded_) {
            std::copy(inL, inL + blockSize_, outL);
            std::copy(inR, inR + blockSize_, outR);
            return;
        }
        if (numSpeakers_ == 7 && upmix71) {
            // Balanced Mid/Side matrix (avoids Mid buildup across FL/FR/FC) + 2-stage All-Pass decorrelators.
            for (int i = 0; i < blockSize_; ++i) {
                const float l = inL[i];
                const float r = inR[i];
                const float mid = 0.5f * (l + r);
                const float side = 0.5f * (l - r);
                const float apSide = apSide2_.process(apSide1_.process(side));
                const float apRear = apRear2_.process(apRear1_.process(side));

                upmixBuf_[0][static_cast<size_t>(i)] = 0.72f * mid + 0.90f * side;
                upmixBuf_[1][static_cast<size_t>(i)] = 0.72f * mid - 0.90f * side;
                upmixBuf_[2][static_cast<size_t>(i)] = 0.40f * mid;
                upmixBuf_[3][static_cast<size_t>(i)] = 0.48f * apSide;
                upmixBuf_[4][static_cast<size_t>(i)] = -0.48f * apSide;
                upmixBuf_[5][static_cast<size_t>(i)] = 0.36f * apRear;
                upmixBuf_[6][static_cast<size_t>(i)] = -0.36f * apRear;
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
    void processLongStage(int spkCount) {
        const size_t longStride = static_cast<size_t>(longHalfBins_);
        const size_t slotOff = static_cast<size_t>(longFdlPos_) * longStride;
        for (int s = 0; s < spkCount; ++s) {
            std::copy(longInBuf_[s].begin(), longInBuf_[s].end(), longTimeTmp_.begin());
            std::fill(longTimeTmp_.begin() + longBlockSize_, longTimeTmp_.end(), 0.0f);
            longFft_.forward(longTimeTmp_.data(), longFdlRe_[s].data() + slotOff, longFdlIm_[s].data() + slotOff);
        }
        for (int s = spkCount; s < numSpeakers_; ++s) {
            float* curRe = longFdlRe_[s].data() + slotOff;
            float* curIm = longFdlIm_[s].data() + slotOff;
            std::fill(curRe, curRe + longStride, 0.0f);
            std::fill(curIm, curIm + longStride, 0.0f);
        }

        std::fill(longAccumRe_[0].begin(), longAccumRe_[0].end(), 0.0f);
        std::fill(longAccumIm_[0].begin(), longAccumIm_[0].end(), 0.0f);
        std::fill(longAccumRe_[1].begin(), longAccumRe_[1].end(), 0.0f);
        std::fill(longAccumIm_[1].begin(), longAccumIm_[1].end(), 0.0f);

        for (int p = 0; p < numLongPartitions_; ++p) {
            int fdlIdx = longFdlPos_ - p;
            if (fdlIdx < 0) fdlIdx += numLongPartitions_;
            const size_t fOff = static_cast<size_t>(fdlIdx) * longStride;
            const size_t hOff = static_cast<size_t>(p) * longStride;

            for (int s = 0; s < spkCount; ++s) {
                accumulateComplexSpectrum(
                    longFdlRe_[s].data() + fOff, longFdlIm_[s].data() + fOff,
                    longIrRe_[s * 2].data() + hOff, longIrIm_[s * 2].data() + hOff,
                    longIrRe_[s * 2 + 1].data() + hOff, longIrIm_[s * 2 + 1].data() + hOff,
                    longAccumRe_[0].data(), longAccumIm_[0].data(),
                    longAccumRe_[1].data(), longAccumIm_[1].data(),
                    longHalfBins_
                );
            }
        }

        longFft_.inverse(longAccumRe_[0].data(), longAccumIm_[0].data(), longTimeTmp_.data());
        for (int i = 0; i < longBlockSize_; ++i) {
            longOut_[0][static_cast<size_t>(i)] = longTimeTmp_[static_cast<size_t>(i)] + longOverlap_[0][static_cast<size_t>(i)];
            longOverlap_[0][static_cast<size_t>(i)] = longTimeTmp_[static_cast<size_t>(i + longBlockSize_)];
        }

        longFft_.inverse(longAccumRe_[1].data(), longAccumIm_[1].data(), longTimeTmp_.data());
        for (int i = 0; i < longBlockSize_; ++i) {
            longOut_[1][static_cast<size_t>(i)] = longTimeTmp_[static_cast<size_t>(i)] + longOverlap_[1][static_cast<size_t>(i)];
            longOverlap_[1][static_cast<size_t>(i)] = longTimeTmp_[static_cast<size_t>(i + longBlockSize_)];
        }

        longFdlPos_ = (longFdlPos_ + 1) % numLongPartitions_;
    }

    bool loaded_ = false;
    int numSpeakers_ = 2;
    int blockSize_ = 512;
    int fftSize_ = 1024;
    int halfBins_ = 513;
    int longBlockSize_ = 2048;
    int longFftSize_ = 4096;
    int longHalfBins_ = 2049;
    size_t irFrames_ = 0;
    int numShortPartitions_ = 0;
    int numLongPartitions_ = 0;
    int fdlPos_ = 0;
    int longFdlPos_ = 0;
    int longSubIdx_ = 0;
    int directDelaySamples_ = 0;
    int fifoInPos_ = 0;
    int fifoOutRead_ = 0;
    int fifoOutCount_ = 0;

    RealFft realFft_;
    RealFft longFft_;
    std::vector<float> timeTmp_;
    std::vector<float> longTimeTmp_;

    std::vector<float> irRe_[14];
    std::vector<float> irIm_[14];
    std::vector<float> fdlRe_[7];
    std::vector<float> fdlIm_[7];
    std::vector<float> overlap_[2];
    std::vector<float> accumRe_[2];
    std::vector<float> accumIm_[2];

    std::vector<float> longIrRe_[14];
    std::vector<float> longIrIm_[14];
    std::vector<float> longFdlRe_[7];
    std::vector<float> longFdlIm_[7];
    std::vector<float> longInBuf_[7];
    std::vector<float> longOverlap_[2];
    std::vector<float> longOut_[2];
    std::vector<float> longAccumRe_[2];
    std::vector<float> longAccumIm_[2];

    std::vector<float> upmixBuf_[7];
    std::vector<float> fifoIn_[7];
    std::vector<float> fifoOut_[2];
    std::vector<float> fifoBlockOut_[2];
    AllPassFilter apSide1_;
    AllPassFilter apSide2_;
    AllPassFilter apRear1_;
    AllPassFilter apRear2_;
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
    float sourceRadiusM = 0.35f;
    float reverbDecayScale = 1.0f;
    float reverbBrightness = 1.0f;
    int motionMode = 0;
    float motionSpeedHz = 0.08f;
    float externalization = 0.5f;
    int auxEffect = 0;
    float auxEffectMix = 0.25f;
    bool brirSurroundUpmix = true;
    float brirWet = 1.0f;
};

class RealtimeSpatialSession {
public:
    RealtimeSpatialSession(
        int sampleRate,
        int frameSize,
        const std::string& brirPath,
        const std::string& sofaPath,
        bool asyncSimulation, int channelMask
    )
        : sampleRate_(std::max(8000, sampleRate)),
          frameSize_(std::max(128, frameSize)),
          brirPath_(brirPath),
          sofaPath_(sofaPath),
          exportMode_(!asyncSimulation), channelMask_(channelMask),
          sourceCount_(brirPath.empty() && channelMask == 0x18FC ? 7 :
              (brirPath.empty() && (channelMask == 0xFC || channelMask == 0x183C) ? 5 : 2)) {}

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

        // A context handle alone does not prove that the requested sample rate
        // and binaural renderer were admitted. Reject silent native substitutions.
        ALCint actualRate = 0;
        alcGetIntegerv(device_, ALC_FREQUENCY, 1, &actualRate);
        if (alcGetError(device_) != ALC_NO_ERROR || actualRate != sampleRate_) {
            errorOut = "OpenAL loopback sample rate mismatch";
            return false;
        }
        if (brirPath_.empty()) {
            ALCint hrtfEnabled = ALC_FALSE;
            alcGetIntegerv(device_, ALC_HRTF_SOFT, 1, &hrtfEnabled);
            if (alcGetError(device_) != ALC_NO_ERROR || hrtfEnabled != ALC_TRUE) {
                errorOut = "OpenAL HRTF was not enabled";
                return false;
            }
        }

        mediatool_openal::ScopedThreadContext ctxGuard(context_);
        alDistanceModel(AL_INVERSE_DISTANCE_CLAMPED);
        alDopplerFactor(0.22f);

        if (channelMask_ != 0 && channelMask_ != 0xFC && channelMask_ != 0x183C && channelMask_ != 0x18FC) {
            errorOut = "Unknown surround layout";
            return false;
        }
        rings_ = std::make_unique<mediatool_openal::MonoRingBuffer[]>(sourceCount_);
        alGenBuffers(sourceCount_, buffers_);
        alGenSources(sourceCount_, sources_);
        if (alGetError() != AL_NO_ERROR) {
            errorOut = "Không cấp phát được OpenAL sources/buffers";
            destroy();
            return false;
        }

        for (int i = 0; i < sourceCount_; ++i) {
            rings_[i].resetWithLookahead();
            alBufferCallbackSOFT(buffers_[i], AL_FORMAT_MONO_FLOAT32, sampleRate_,
                &mediatool_openal::MonoRingBuffer::alCallback, &rings_[i]);
            alSourcei(sources_[i], AL_BUFFER, static_cast<ALint>(buffers_[i]));
            // Surround speakers are room-fixed: listener rotation must rotate the
            // perceived bed, not move the sources with the listener.
            alSourcei(sources_[i], AL_SOURCE_RELATIVE, AL_FALSE);
            alSourcei(sources_[i], AL_DIRECT_CHANNELS_SOFT, AL_FALSE);
            alSourcei(sources_[i], AL_SOURCE_SPATIALIZE_SOFT, AL_TRUE);
            alSourcef(sources_[i], AL_GAIN, 0.78f);
            alSourcef(sources_[i], AL_REFERENCE_DISTANCE, 1.0f);
            alSourcef(sources_[i], AL_MAX_DISTANCE, 12.0f);
            alSourcef(sources_[i], AL_ROLLOFF_FACTOR, 0.85f);
            alSourcef(sources_[i], AL_AIR_ABSORPTION_FACTOR, 1.5f);
        }

        if (sourceCount_ > 2 && alGetError() != AL_NO_ERROR) {
            errorOut = "Could not bind all independent surround sources";
            return false;
        }

        // EFX EAX Reverb slot + optional secondary spatial FX slot + rear-head direct filters.
        if (alcIsExtensionPresent(device_, "ALC_EXT_EFX") == ALC_TRUE) {
            alGenAuxiliaryEffectSlots(1, &effectSlot_);
            alGenEffects(1, &reverbEffect_);
            alGenAuxiliaryEffectSlots(1, &auxEffectSlot_);
            alGenEffects(1, &auxEffect_);
            alGenFilters(sourceCount_, directFilters_);
            if (alGetError() == AL_NO_ERROR && effectSlot_ && reverbEffect_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_AUXILIARY_SEND_AUTO, AL_TRUE);
                }
                for (int i = 0; i < sourceCount_; ++i) {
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
            multiCross_[s].configure(static_cast<float>(sampleRate_), kBassCrossoverHz);
        }
        multiLfe_.assign(static_cast<size_t>(frameSize_), 0.0f);
        multiDryL_.assign(static_cast<size_t>(frameSize_), 0.0f);
        multiDryR_.assign(static_cast<size_t>(frameSize_), 0.0f);
        downmixBuf_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
        lfeLowpass_.configureLowpass(static_cast<float>(sampleRate_), kBassCrossoverHz);
        limiter_.configure(sampleRate_, exportMode_);

        bool brirLoaded = false;
        if (!brirPath_.empty()) {
            bool loaded = false;
            try { loaded = brirConvolver_.loadWav(brirPath_, sampleRate_, frameSize_, exportMode_); }
            catch (const std::bad_alloc&) { errorOut = "Insufficient memory for full BRIR"; return false; }
            if (loaded) {
                try {
                    bassDelayL_.configure(brirConvolver_.directDelaySamples());
                    bassDelayR_.configure(brirConvolver_.directDelaySamples());
                    dryDelayL_.configure(brirConvolver_.directDelaySamples());
                    dryDelayR_.configure(brirConvolver_.directDelaySamples());
                    lfeDelay_.configure(brirConvolver_.directDelaySamples());
                } catch (const std::bad_alloc&) {
                    errorOut = "Insufficient memory for measured BRIR arrival alignment";
                    return false;
                }
                brirLoaded = true;
            } else {
                errorOut = "Full-length BRIR admission or load failed";
                return false;
            }
        }
        if (!brirLoaded) {
            bool sofaLoaded = false;
            if (!sofaPath_.empty()) {
                if (sofaBank_.init(sampleRate_, frameSize_, sourceCount_, sofaPath_)) {
                    sofaInL_.assign(static_cast<size_t>(frameSize_), 0.0f);
                    sofaInR_.assign(static_cast<size_t>(frameSize_), 0.0f);
                    sofaOut_.assign(static_cast<size_t>(frameSize_) * 2u, 0.0f);
                    const int sofaDelay = sofaBank_.directDelaySamples();
                    __android_log_print(ANDROID_LOG_INFO, kTag, "Loaded SOFA HRTF for Mode 1 (delay: %d samples)", sofaDelay);
                    // Both paths share the same calibrated front-reference arrival.
                    // Shift only the earlier stereo path; preserve ITD and room-relative delays.
                    const int openAlDelay = mediatool_openal::measureOpenAlDirectDelaySamples(
                        device_, sources_[0], rings_[0], std::clamp(sampleRate_ / 50, 512, 4096));
                    const auto alignment = mediatool_spatial::alignHybridPaths(sofaDelay, openAlDelay);
                    alSourcef(sources_[0], AL_GAIN, 0.78f);
                    sofaAlignL_.configure(alignment.directExtra);
                    sofaAlignR_.configure(alignment.directExtra);
                    openAlAlignL_.configure(alignment.wetExtra);
                    openAlAlignR_.configure(alignment.wetExtra);
                    bassDelayL_.configure(alignment.common);
                    bassDelayR_.configure(alignment.common);
                    dryDelayL_.configure(alignment.common);
                    dryDelayR_.configure(alignment.common);
                    lfeDelay_.configure(alignment.common);
                    __android_log_print(ANDROID_LOG_INFO, kTag, "Hybrid alignment direct=%d wet=%d common=%d",
                        sofaDelay, openAlDelay, alignment.common);
                    if (efxAvailable_) {
                        for (int i = 0; i < sourceCount_; ++i) {
                            if (directFilters_[i]) {
                                alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 0.0f);
                                alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 0.0f);
                                alSourcei(sources_[i], AL_DIRECT_FILTER, static_cast<ALint>(directFilters_[i]));
                            }
                        }
                    }
                    sofaLoaded = true;
                } else {
                    errorOut = "Requested HRTF load failed";
                    return false;
                }
            }
            if (!sofaLoaded) {
                const int calibratedDelay = mediatool_openal::measureOpenAlDirectDelaySamples(device_, sources_[0], rings_[0], std::clamp(sampleRate_ / 50, 512, 4096));
                __android_log_print(ANDROID_LOG_INFO, kTag, "Calibrated OpenAL Soft direct delay: %d samples", calibratedDelay);
                bassDelayL_.configure(calibratedDelay);
                bassDelayR_.configure(calibratedDelay);
                dryDelayL_.configure(calibratedDelay);
                dryDelayR_.configure(calibratedDelay);
                lfeDelay_.configure(calibratedDelay);
                alSourcef(sources_[0], AL_GAIN, 0.78f);
                for (int i = 0; i < sourceCount_; ++i) rings_[i].resetWithLookahead();
            }
        }

        applyOpenAlParamsLocked();
        alSourcePlayv(sourceCount_, sources_);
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
            next.distanceM != params_.distanceM ||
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
        if (initialized_ && !brirConvolver_.isLoaded() && (roomChanged || poseChanged)) {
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
        limiter_.reset();
        crossoverL_.reset();
        crossoverR_.reset();
        for (auto& cross : multiCross_) cross.reset();
        bassDelayL_.reset();
        bassDelayR_.reset();
        sofaAlignL_.reset();
        sofaAlignR_.reset();
        openAlAlignL_.reset();
        openAlAlignR_.reset();
        dryDelayL_.reset();
        dryDelayR_.reset();
        lfeLowpass_.reset();
        lfeDelay_.reset();
        brirConvolver_.reset();
        sofaBank_.reset();
        if (initialized_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            alSourceStopv(sourceCount_, sources_);
            for (int i = 0; i < sourceCount_; ++i) rings_[i].resetWithLookahead();
            if (efxAvailable_ && effectSlot_) {
                alAuxiliaryEffectSloti(effectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                lastAppliedRoomPreset_ = -1;
                if (auxEffectSlot_) {
                    alAuxiliaryEffectSloti(auxEffectSlot_, AL_EFFECTSLOT_EFFECT, AL_EFFECT_NULL);
                    lastAppliedAuxEffect_ = -1;
                }
                applyOpenAlParamsLocked();
            }
            alSourcePlayv(sourceCount_, sources_);
        }
        motionPhaseRad_ = 0.0;
        wetMixEnvelope_ = params_.enabled ? (brirConvolver_.isLoaded() ? clampFinite(params_.brirWet, 0.0f, 1.0f, 1.0f) : 1.0f) : 0.0f;
        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        smoothSideGain_ = std::min(widthNorm, 1.0f);
        bassGain_ = mediatool_spatial::bassDistance(params_.distanceM);
        bassPreserveEnv_ = params_.preserveBass ? 1.0f : 0.0f;
    }

    void processInterleavedMultiCh(const float* inInterleaved, int inChannels, float* outInterleaved, int numFrames) {
        if (inChannels <= 2) {
            processInterleaved(inInterleaved, outInterleaved, numFrames);
            return;
        }
        std::lock_guard<std::mutex> lock(audioMutex_);
        if (!initialized_ || !inInterleaved || !outInterleaved || numFrames <= 0) return;

        const float targetWet = params_.enabled
            ? (brirConvolver_.isSurround71() ? clampFinite(params_.brirWet, 0.0f, 1.0f, 1.0f) : 1.0f)
            : 0.0f;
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
                    const auto [sl, sr, rl, rr] = mediatool_spatial::brirSurround(
                        inChannels, channelMask_, bl, br,
                        inChannels == 8 ? safe(fr[6]) : 0.0f,
                        inChannels == 8 ? safe(fr[7]) : 0.0f);

                    // Keep the same smoothly switchable bass preservation as the stereo BRIR path.
                    const float targetBass = params_.preserveBass ? 1.0f : 0.0f;
                    if (bassPreserveEnv_ < targetBass) bassPreserveEnv_ = std::min(targetBass, bassPreserveEnv_ + smoothStep);
                    else if (bassPreserveEnv_ > targetBass) bassPreserveEnv_ = std::max(targetBass, bassPreserveEnv_ - smoothStep);
                    const float raw[7] = {fl, frCh, fc, sl, sr, rl, rr};
                    float lows[7]{};
                    for (int s = 0; s < 7; ++s) {
                        float hi = 0.0f;
                        multiCross_[s].split(raw[s], lows[s], hi);
                        multiSpk_[s][static_cast<size_t>(i)] =
                            raw[s] * (1.0f - bassPreserveEnv_) + hi * bassPreserveEnv_;
                    }
                    const float lowL = (lows[0] + 0.7071f * lows[2] + 0.7071f * lows[3] + 0.5f * lows[5]) * 0.72f;
                    const float lowR = (lows[1] + 0.7071f * lows[2] + 0.7071f * lows[4] + 0.5f * lows[6]) * 0.72f;
                    bassL_[static_cast<size_t>(i)] = bassDelayL_.process(lowL) * bassPreserveEnv_;
                    bassR_[static_cast<size_t>(i)] = bassDelayR_.process(lowR) * bassPreserveEnv_;
                    const float lfeFilt = lfeLowpass_.process(lfe * 0.50f);
                    multiLfe_[static_cast<size_t>(i)] = lfeDelay_.process(lfeFilt);
                    multiDryL_[static_cast<size_t>(i)] = dryDelayL_.process((fl + 0.7071f * fc + 0.5f * lfe + 0.7071f * sl + 0.5f * rl) * 0.72f);
                    multiDryR_[static_cast<size_t>(i)] = dryDelayR_.process((frCh + 0.7071f * fc + 0.5f * lfe + 0.7071f * sr + 0.5f * rr) * 0.72f);
                }
                const float* ptrs[7] = {
                    multiSpk_[0].data(), multiSpk_[1].data(), multiSpk_[2].data(),
                    multiSpk_[3].data(), multiSpk_[4].data(), multiSpk_[5].data(), multiSpk_[6].data()
                };
                brirConvolver_.processStreamSpeakers(ptrs, 7, brirOutL_.data(), brirOutR_.data(), count);
                for (int i = 0; i < count; ++i) {
                    if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
                    else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);
                    float spL = brirOutL_[static_cast<size_t>(i)] + multiLfe_[static_cast<size_t>(i)] + bassL_[static_cast<size_t>(i)];
                    float spR = brirOutR_[static_cast<size_t>(i)] + multiLfe_[static_cast<size_t>(i)] + bassR_[static_cast<size_t>(i)];
                    float outL = multiDryL_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
                    float outR = multiDryR_[static_cast<size_t>(i)] * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
                    headphoneEq_.processStereo(outL, outR);
                    limiter_.processStereo(outL, outR);
                    outChunk[i * 2] = outL;
                    outChunk[i * 2 + 1] = outR;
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
            if (sourceCount_ > 2) {
                if (inChannels != sourceCount_ + 1) std::fill(outChunk, outChunk + count * 2, 0.0f);
                else processSurroundBlockLocked(inChunk, outChunk, count, inChannels);
                offset += count;
                continue;
            }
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
    int limiterLatencyFrames() const { return limiter_.latencySamples(); }
    int directLatencyFrames() const { return dryDelayL_.delaySamples(); }
    int hrtfTailFrames() const {
        // Preserve the decaying 120 Hz LFE / LR4 state at audio EOF even at
        // high sample rates, where a single 512-frame block is too short.
        return std::max(sofaBank_.tailFrames(), sourceCount_ > 2 ? sampleRate_ * 6 / 100 : 0);
    }
    int latencyFrames() const { return limiterLatencyFrames() + directLatencyFrames(); }
    int drainFrames() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        int acoustic = 0;
        if (params_.enabled && hasTail()) {
            const float sec = mediatool_openal::estimateEfxTailSeconds(
                params_.roomPreset, params_.roomWet, params_.reverbDecayScale, params_.auxEffect, params_.auxEffectMix);
            acoustic = brirConvolver_.isLoaded()
                ? ((params_.brirWet > 0.0f || wetMixEnvelope_ > 0.0f) ? brirTailFrames() : 0)
                : std::min(sampleRate_ * mediatool_openal::kMaxAcousticTailSeconds,
                    static_cast<int>(std::ceil(sec * sampleRate_)));
        }
        const int hrtfBudget = std::max(hrtfTailFrames(), sofaBank_.tailCapacityFrames());
        return latencyFrames() + frameSize_ + std::max(hrtfBudget, acoustic);
    }
    bool hasTail() const {
        return hasTailCached_.load(std::memory_order_acquire);
    }
    bool isBrirLoaded() const {
        return brirConvolver_.isLoaded();
    }
    bool isSofaLoaded() const {
        return sofaBank_.isLoaded();
    }
    int brirTailFrames() const {
        return brirConvolver_.isLoaded() ? brirConvolver_.irFrames() : 0;
    }

private:
    // Canonical PCM order FL FR FC LFE BL/SL BR/SR SL SR.
    float surroundAzimuth(int source, float offset) const {
        const float angles[7] = {-30.0f,30.0f,0.0f,-150.0f,150.0f,-90.0f,90.0f};
        float angle = angles[source];
        if (sourceCount_ == 5 && source >= 3) {
            const float rear = channelMask_ == 0x183C ? 110.0f : 135.0f;
            angle = source == 3 ? -rear : rear;
        }
        // Width is a stereo control; preserve the discrete speaker bed.
        return params_.azimuthDeg + offset + angle;
    }
    void applySourcePositionsLocked(float azimuthOffsetDeg, float angularVelRadPerSec = 0.0f) {
        if (sourceCount_ > 2) {
            const float dist = clampFinite(params_.distanceM, 0.5f, 5.0f, 1.5f);
            for (int i = 0; i < sourceCount_; ++i) {
                const float az = surroundAzimuth(i, azimuthOffsetDeg);
                const auto pos = directionFromAngles(az, params_.elevationDeg);
                alSource3f(sources_[i], AL_POSITION, pos.x*dist, pos.y*dist, pos.z*dist);
                mediatool_openal::applySourceVelocityForOrbit(sources_[i], az, params_.elevationDeg, dist, angularVelRadPerSec);
                mediatool_openal::applySourceRadius(sources_[i], params_.sourceRadiusM);
                if (efxAvailable_ && directFilters_[i] && sofaBank_.isLoaded()) {
                    alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 0.0f);
                    alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 0.0f);
                    alSourcei(sources_[i], AL_DIRECT_FILTER, static_cast<ALint>(directFilters_[i]));
                }
            }
            return;
        }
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
            if (sofaBank_.isLoaded()) {
                for (int i = 0; i < sourceCount_; ++i) {
                    if (directFilters_[i]) {
                        alFilterf(directFilters_[i], AL_LOWPASS_GAIN, 0.0f);
                        alFilterf(directFilters_[i], AL_LOWPASS_GAINHF, 0.0f);
                        alSourcei(sources_[i], AL_DIRECT_FILTER, static_cast<ALint>(directFilters_[i]));
                    }
                }
            } else {
                mediatool_openal::applyRearHeadDirectFilter(sources_[0], directFilters_[0], posL, listenerYawDeg_, listenerPitchDeg_);
                mediatool_openal::applyRearHeadDirectFilter(sources_[1], directFilters_[1], posR, listenerYawDeg_, listenerPitchDeg_);
            }
        }
    }

    void applyOpenAlParamsLocked() {
        if (!context_) return;
        const float azOffset = mediatool_openal::computeMotionAzimuthOffsetDeg(params_.motionMode, motionPhaseRad_);
        const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(params_.motionMode, motionPhaseRad_, params_.motionSpeedHz);
        applySourcePositionsLocked(azOffset, angVel);

        const float airAbs = mediatool_openal::airAbsorptionForRoom(params_.roomPreset);
        for (int i=0; i<sourceCount_; ++i) alSourcef(sources_[i], AL_AIR_ABSORPTION_FACTOR, airAbs);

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
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(effectSlot_), 0, AL_FILTER_NULL);
            } else {
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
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
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, static_cast<ALint>(auxEffectSlot_), 1, AL_FILTER_NULL);
            } else {
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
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

    void processSurroundBlockLocked(const float* in, float* out, int count, int channels) {
        consumePendingOrientationLocked();
        const float step = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float targetBass = params_.preserveBass ? 1.0f : 0.0f;
        float offset = 0.0f;
        if (params_.motionMode == 1 || params_.motionMode == 2) {
            const double speed = clampFinite(params_.motionSpeedHz,0.02f,0.35f,0.08f);
            motionPhaseRad_ = std::fmod(motionPhaseRad_ + 2.0*kPi*speed*count/sampleRate_, 2.0*kPi*1000.0);
            offset = mediatool_openal::computeMotionAzimuthOffsetDeg(params_.motionMode,motionPhaseRad_);
            applySourcePositionsLocked(offset,mediatool_openal::computeMotionAngularVelRadPerSec(
                params_.motionMode,motionPhaseRad_,params_.motionSpeedHz));
        }
        const float targetBassGain = mediatool_spatial::bassDistance(params_.distanceM);
        const float dryGainL[7]={1,0,.70710678f,.70710678f,0,.70710678f,0};
        const float dryGainR[7]={0,1,.70710678f,0,.70710678f,0,.70710678f};
        auto safe=[](float v){return std::isfinite(v)?v:0.0f;};
        for(int i=0;i<count;++i){
            const float* fr=in+static_cast<size_t>(i)*channels;
            if(bassPreserveEnv_<targetBass) bassPreserveEnv_=std::min(targetBass,bassPreserveEnv_+step);
            else if(bassPreserveEnv_>targetBass) bassPreserveEnv_=std::max(targetBass,bassPreserveEnv_-step);
            float dryL=0,dryR=0,lowL=0,lowR=0;
            for(int s=0;s<sourceCount_;++s){
                const float raw=safe(fr[s<3?s:s+1]);
                float low=0,high=raw;
                multiCross_[s].split(raw,low,high);
                const float signal=raw*(1-bassPreserveEnv_)+high*bassPreserveEnv_;
                multiSpk_[s][i]=signal;
                rings_[s].pushSample(signal);
                dryL+=raw*dryGainL[s]; dryR+=raw*dryGainR[s];
                lowL+=low*dryGainL[s]; lowR+=low*dryGainR[s];
            }
            // LFE is a separate 120 Hz low-pass path, centered and time-aligned.
            multiLfe_[i]=lfeDelay_.process(lfeLowpass_.process(safe(fr[3])*.5f));
            multiDryL_[i]=dryDelayL_.process(dryL*.70f)+multiLfe_[i];
            multiDryR_[i]=dryDelayR_.process(dryR*.70f)+multiLfe_[i];
            bassGain_ = mediatool_spatial::moveGain(bassGain_, targetBassGain, step);
            bassL_[i]=bassDelayL_.process(lowL*.70f*bassGain_)*bassPreserveEnv_;
            bassR_[i]=bassDelayR_.process(lowR*.70f*bassGain_)*bassPreserveEnv_;
        }
        for(int s=0;s<sourceCount_;++s){
            ALint state=AL_INITIAL; alGetSourcei(sources_[s],AL_SOURCE_STATE,&state);
            if(state!=AL_PLAYING) alSourcePlay(sources_[s]);
        }
        alcRenderSamplesSOFT(device_,renderOut_.data(),count);
        const bool useSofa=sofaBank_.isLoaded();
        const bool needWet=!useSofa||(efxAvailable_&&((params_.roomPreset>0&&params_.roomWet>.001f)||
            (params_.auxEffect>0&&params_.auxEffectMix>.001f)));
        if(useSofa){
            const float* inputs[7]{};
            float az[7]{},el[7]{},dist[7]{};
            for(int s=0;s<sourceCount_;++s){
                inputs[s]=multiSpk_[s].data(); az[s]=surroundAzimuth(s,offset);
                el[s]=params_.elevationDeg; dist[s]=clampFinite(params_.distanceM,.5f,5.0f,1.5f);
            }
            sofaBank_.processSources(inputs,az,el,dist,.78f,listenerYawDeg_,listenerPitchDeg_,sofaOut_.data(),count);
        }
        for(int i=0;i<count;++i){
            if(wetMixEnvelope_<targetWet) wetMixEnvelope_=std::min(targetWet,wetMixEnvelope_+step);
            else if(wetMixEnvelope_>targetWet) wetMixEnvelope_=std::max(targetWet,wetMixEnvelope_-step);
            const float wl=openAlAlignL_.process(renderOut_[2*i]),wr=openAlAlignR_.process(renderOut_[2*i+1]);
            const float dl=useSofa?sofaAlignL_.process(sofaOut_[2*i])+(needWet?wl:0):wl;
            const float dr=useSofa?sofaAlignR_.process(sofaOut_[2*i+1])+(needWet?wr:0):wr;
            float l=multiDryL_[i]*(1-wetMixEnvelope_)+(dl+bassL_[i]+multiLfe_[i])*wetMixEnvelope_;
            float r=multiDryR_[i]*(1-wetMixEnvelope_)+(dr+bassR_[i]+multiLfe_[i])*wetMixEnvelope_;
            headphoneEq_.processStereo(l,r); limiter_.processStereo(l,r);
            out[2*i]=l;out[2*i+1]=r;
        }
    }

    void processBlockLocked(const float* inInterleaved, float* outInterleaved, int count) {
        consumePendingOrientationLocked();
        const float targetWet = params_.enabled ? 1.0f : 0.0f;
        const float targetBassPreserve = params_.preserveBass ? 1.0f : 0.0f;
        const float smoothStep = 1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_));
        const float coeff1Pole = 1.0f - std::exp(-1.0f / std::max(1.0f, 0.015f * static_cast<float>(sampleRate_)));
        const float widthNorm = clampFinite(params_.widthPercent, 0.0f, 150.0f, 100.0f) / 100.0f;
        const float targetSideGain = std::min(widthNorm, 1.0f);
        const bool useBrir = brirConvolver_.isLoaded();

        if (useBrir) {
            // BRIR Real Room mode is acoustically self-contained: never bleed 3D OpenAL
            // azimuth/distance/width controls into measured virtual speaker positions.
            for (int i = 0; i < count; ++i) {
                if (bassPreserveEnv_ < targetBassPreserve) bassPreserveEnv_ = std::min(targetBassPreserve, bassPreserveEnv_ + smoothStep);
                else if (bassPreserveEnv_ > targetBassPreserve) bassPreserveEnv_ = std::max(targetBassPreserve, bassPreserveEnv_ - smoothStep);

                const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                float bL = 0.0f, bR = 0.0f, hiL = rawL, hiR = rawR;
                crossoverL_.split(rawL, bL, hiL);
                crossoverR_.split(rawR, bR, hiR);
                bassL_[static_cast<size_t>(i)] = bassDelayL_.process(bL) * bassPreserveEnv_;
                bassR_[static_cast<size_t>(i)] = bassDelayR_.process(bR) * bassPreserveEnv_;
                brirInL_[static_cast<size_t>(i)] = rawL * (1.0f - bassPreserveEnv_) + hiL * bassPreserveEnv_;
                brirInR_[static_cast<size_t>(i)] = rawR * (1.0f - bassPreserveEnv_) + hiR * bassPreserveEnv_;
            }
            brirConvolver_.processStream(brirInL_.data(), brirInR_.data(), brirOutL_.data(), brirOutR_.data(), count, params_.brirSurroundUpmix);
            const float targetBrirWet = params_.enabled ? clampFinite(params_.brirWet, 0.0f, 1.0f, 1.0f) : 0.0f;
            for (int i = 0; i < count; ++i) {
                if (wetMixEnvelope_ < targetBrirWet) wetMixEnvelope_ = std::min(targetBrirWet, wetMixEnvelope_ + smoothStep);
                else if (wetMixEnvelope_ > targetBrirWet) wetMixEnvelope_ = std::max(targetBrirWet, wetMixEnvelope_ - smoothStep);
                const float rawDryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
                const float rawDryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
                const float dryL = dryDelayL_.process(rawDryL);
                const float dryR = dryDelayR_.process(rawDryR);
                const float spL = brirOutL_[static_cast<size_t>(i)] + bassL_[static_cast<size_t>(i)];
                const float spR = brirOutR_[static_cast<size_t>(i)] + bassR_[static_cast<size_t>(i)];
                float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
                float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
                headphoneEq_.processStereo(outL, outR);
                limiter_.processStereo(outL, outR);
                outInterleaved[i * 2] = outL;
                outInterleaved[i * 2 + 1] = outR;
            }
            return;
        }

        // OpenAL Soft 3D Binaural (or Steam Audio SOFA HRTF direct + OpenAL EFX wet) path
        float curAzOffset = 0.0f;
        if (params_.motionMode == 1 || params_.motionMode == 2) {
            const double speed = static_cast<double>(clampFinite(params_.motionSpeedHz, 0.02f, 0.35f, 0.08f));
            motionPhaseRad_ += 2.0 * static_cast<double>(kPi) * speed * (static_cast<double>(count) / static_cast<double>(sampleRate_));
            if (motionPhaseRad_ > 2.0 * static_cast<double>(kPi) * 1000.0) {
                motionPhaseRad_ = std::fmod(motionPhaseRad_, 2.0 * static_cast<double>(kPi));
            }
            curAzOffset = mediatool_openal::computeMotionAzimuthOffsetDeg(params_.motionMode, motionPhaseRad_);
            const float angVel = mediatool_openal::computeMotionAngularVelRadPerSec(params_.motionMode, motionPhaseRad_, params_.motionSpeedHz);
            applySourcePositionsLocked(curAzOffset, angVel);
        }
        const bool useSofa = sofaBank_.isLoaded();
        const float targetBassGain = mediatool_spatial::bassDistance(params_.distanceM);
        for (int i = 0; i < count; ++i) {
            bassGain_ = mediatool_spatial::moveGain(bassGain_, targetBassGain, smoothStep);
            smoothSideGain_ += coeff1Pole * (targetSideGain - smoothSideGain_);
            if (bassPreserveEnv_ < targetBassPreserve) bassPreserveEnv_ = std::min(targetBassPreserve, bassPreserveEnv_ + smoothStep);
            else if (bassPreserveEnv_ > targetBassPreserve) bassPreserveEnv_ = std::max(targetBassPreserve, bassPreserveEnv_ - smoothStep);

            const float rawL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float rawR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
            float bL = 0.0f, bR = 0.0f, hiL = rawL, hiR = rawR;
            crossoverL_.split(rawL, bL, hiL);
            crossoverR_.split(rawR, bR, hiR);
            bassL_[static_cast<size_t>(i)] = bassDelayL_.process(bL * bassGain_) * bassPreserveEnv_;
            bassR_[static_cast<size_t>(i)] = bassDelayR_.process(bR * bassGain_) * bassPreserveEnv_;
            const float procL = rawL * (1.0f - bassPreserveEnv_) + hiL * bassPreserveEnv_;
            const float procR = rawR * (1.0f - bassPreserveEnv_) + hiR * bassPreserveEnv_;

            const float mid = 0.5f * (procL + procR);
            const float side = 0.5f * (procL - procR) * smoothSideGain_;
            const float sL = mid + side;
            const float sR = mid - side;
            rings_[0].pushSample(sL);
            rings_[1].pushSample(sR);
            if (useSofa) {
                sofaInL_[static_cast<size_t>(i)] = sL;
                sofaInR_[static_cast<size_t>(i)] = sR;
            }
        }

        const bool needOpenAlWet = !useSofa || (efxAvailable_ &&
            ((params_.roomPreset > 0 && params_.roomWet > 0.001f) || (params_.auxEffect > 0 && params_.auxEffectMix > 0.001f)));
        // The callback rings are fed every block. Advance OpenAL even with SOFA wet disabled
        // so re-enabling EFX cannot replay buffered samples from an earlier time.
        // Its output is still mixed only when needOpenAlWet is true.
        {
            for (int s = 0; s < 2; ++s) {
                ALint state = AL_INITIAL;
                alGetSourcei(sources_[s], AL_SOURCE_STATE, &state);
                if (state != AL_PLAYING) {
                    alSourcePlay(sources_[s]);
                }
            }
            alcRenderSamplesSOFT(device_, renderOut_.data(), count);
        }

        if (useSofa) {
            const float halfAngleDeg = std::min(85.0f, 48.0f * widthNorm);
            const float distM = clampFinite(params_.distanceM, 0.5f, 5.0f, 1.5f);
            const float centerAz = params_.azimuthDeg + curAzOffset;
            const float* monoPtrs[2] = { sofaInL_.data(), sofaInR_.data() };
            const float azs[2] = { centerAz - halfAngleDeg, centerAz + halfAngleDeg };
            const float els[2] = { params_.elevationDeg, params_.elevationDeg };
            const float dists[2] = { distM, distM };
            sofaBank_.processSources(
                monoPtrs, azs, els, dists, 0.78f, listenerYawDeg_, listenerPitchDeg_, sofaOut_.data(), count
            );
        }

        for (int i = 0; i < count; ++i) {
            if (wetMixEnvelope_ < targetWet) wetMixEnvelope_ = std::min(targetWet, wetMixEnvelope_ + smoothStep);
            else if (wetMixEnvelope_ > targetWet) wetMixEnvelope_ = std::max(targetWet, wetMixEnvelope_ - smoothStep);

            const float rawDryL = std::isfinite(inInterleaved[i * 2]) ? inInterleaved[i * 2] : 0.0f;
            const float rawDryR = std::isfinite(inInterleaved[i * 2 + 1]) ? inInterleaved[i * 2 + 1] : 0.0f;
            const float dryL = dryDelayL_.process(rawDryL);
            const float dryR = dryDelayR_.process(rawDryR);
            // Advance both delay lines even with reverb muted, so enabling
            // reverb does not change timing or replay old delayed samples.
            const float wetL = openAlAlignL_.process(renderOut_[static_cast<size_t>(i * 2)]);
            const float wetR = openAlAlignR_.process(renderOut_[static_cast<size_t>(i * 2 + 1)]);
            const float directWetL = useSofa
                ? (sofaAlignL_.process(sofaOut_[static_cast<size_t>(i * 2)]) + (needOpenAlWet ? wetL : 0.0f))
                : wetL;
            const float directWetR = useSofa
                ? (sofaAlignR_.process(sofaOut_[static_cast<size_t>(i * 2 + 1)]) + (needOpenAlWet ? wetR : 0.0f))
                : wetR;
            const float spL = directWetL + bassL_[static_cast<size_t>(i)];
            const float spR = directWetR + bassR_[static_cast<size_t>(i)];
            float outL = dryL * (1.0f - wetMixEnvelope_) + spL * wetMixEnvelope_;
            float outR = dryR * (1.0f - wetMixEnvelope_) + spR * wetMixEnvelope_;
            headphoneEq_.processStereo(outL, outR);
            limiter_.processStereo(outL, outR);
            outInterleaved[i * 2] = outL;
            outInterleaved[i * 2 + 1] = outR;
        }
    }

    void destroy() {
        std::lock_guard<std::mutex> lock(audioMutex_);
        initialized_ = false;
        hasTailCached_.store(false, std::memory_order_release);
        brirConvolver_.clear();
        sofaBank_.clear();
        if (context_) {
            mediatool_openal::ScopedThreadContext ctxGuard(context_);
            if (sources_[0] || sources_[1]) {
                alSourceStopv(sourceCount_, sources_);
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
                for (int i = 0; i < sourceCount_; ++i) alSource3i(sources_[i], AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 1, AL_FILTER_NULL);
                for(int i=0;i<sourceCount_;++i) alSourcei(sources_[i], AL_DIRECT_FILTER, AL_FILTER_NULL);
                alDeleteSources(sourceCount_, sources_);
                std::fill(sources_, sources_+7, 0);
            }
            if (buffers_[0] || buffers_[1]) {
                alDeleteBuffers(sourceCount_, buffers_);
                std::fill(buffers_, buffers_+7, 0);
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
                alDeleteFilters(sourceCount_, directFilters_);
                std::fill(directFilters_, directFilters_+7, 0);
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
    std::string brirPath_;
    std::string sofaPath_;
    bool exportMode_ = false;
    int channelMask_ = 0;
    int sourceCount_ = 2;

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
    float smoothSideGain_ = 1.0f;
    float bassGain_ = 1.0f;
    float bassPreserveEnv_ = 1.0f;

    SoundstageParams params_{};
    mediatool_openal::LR4Crossover crossoverL_{};
    mediatool_openal::LR4Crossover crossoverR_{};
    mediatool_spatial::HeadphoneParametricEq headphoneEq_{};
    mediatool_openal::LookaheadLimiter limiter_{};
    mediatool_openal::FixedDelayLine sofaAlignL_{}, sofaAlignR_{};
    mediatool_openal::FixedDelayLine openAlAlignL_{}, openAlAlignR_{};
    mediatool_openal::FixedDelayLine bassDelayL_{};
    mediatool_openal::FixedDelayLine bassDelayR_{};
    mediatool_openal::FixedDelayLine dryDelayL_{};
    mediatool_openal::FixedDelayLine dryDelayR_{};
    std::vector<float> bassL_;
    std::vector<float> bassR_;
    std::vector<float> renderOut_;

    TrueStereoBrirConvolver brirConvolver_{};
    mediatool_openal::SteamSofaBinauralBank sofaBank_{};
    std::vector<float> sofaInL_, sofaInR_, sofaOut_;
    std::vector<float> brirInL_;
    std::vector<float> brirInR_;
    std::vector<float> brirOutL_;
    std::vector<float> brirOutR_;
    std::vector<float> multiSpk_[7];
    mediatool_openal::LR4Crossover multiCross_[7]{};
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
    ALuint buffers_[7]{};
    ALuint sources_[7]{};
    ALuint effectSlot_ = 0;
    ALuint reverbEffect_ = 0;
    ALuint auxEffectSlot_ = 0;
    ALuint auxEffect_ = 0;
    ALuint directFilters_[7]{};
    std::unique_ptr<mediatool_openal::MonoRingBuffer[]> rings_;
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeCreateSession(
    JNIEnv* env,
    jobject,
    jint sampleRate,
    jint frameSize,
    jstring brirPathJ,
    jstring sofaPathJ,
    jint channelMask
) {
    const std::string brirPath = fromJString(env, brirPathJ);
    const std::string sofaPath = fromJString(env, sofaPathJ);
    auto* session = new RealtimeSpatialSession(sampleRate, frameSize, brirPath, sofaPath, /*asyncSimulation=*/true, channelMask);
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
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix,
    jboolean brirSurroundUpmix,
    jfloat brirWet
) {
    if (handle == 0L) return;
    auto* session = reinterpret_cast<RealtimeSpatialSession*>(handle);
    SoundstageParams next{};
    next.enabled = (enabled == JNI_TRUE);
    next.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    next.elevationDeg = clampFinite(elevationDeg, -60.0f, 90.0f, 0.0f);
    next.azimuthDeg = clampFinite(azimuthDeg, -180.0f, 180.0f, 0.0f);
    next.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    next.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    next.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    next.preserveBass = (preserveBass == JNI_TRUE);
    next.sourceRadiusM = clampFinite(sourceRadiusM, 0.0f, 1.5f, 0.35f);
    next.reverbDecayScale = clampFinite(reverbDecayScale, 0.4f, 2.0f, 1.0f);
    next.reverbBrightness = clampFinite(reverbBrightness, 0.2f, 1.5f, 1.0f);
    next.motionMode = std::max(0, std::min(3, static_cast<int>(motionMode)));
    next.motionSpeedHz = clampFinite(motionSpeedHz, 0.02f, 0.35f, 0.08f);
    next.externalization = clampFinite(externalization, 0.0f, 1.0f, 0.5f);
    next.auxEffect = std::max(0, std::min(2, static_cast<int>(auxEffect)));
    next.auxEffectMix = clampFinite(auxEffectMix, 0.0f, 0.8f, 0.25f);
    next.brirSurroundUpmix = (brirSurroundUpmix == JNI_TRUE);
    next.brirWet = clampFinite(brirWet, 0.0f, 1.0f, 1.0f);
    session->updateParams(next);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeIsBrirLoaded(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    return reinterpret_cast<RealtimeSpatialSession*>(handle)->isBrirLoaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeIsSofaLoaded(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    return reinterpret_cast<RealtimeSpatialSession*>(handle)->isSofaLoaded() ? JNI_TRUE : JNI_FALSE;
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
    jstring brirPathJ,
    jstring sofaPathJ,
    jint inputChannels,
    jint channelMask,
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
    jfloat sourceRadiusM,
    jfloat reverbDecayScale,
    jfloat reverbBrightness,
    jint motionMode,
    jfloat motionSpeedHz,
    jfloat externalization,
    jint auxEffect,
    jfloat auxEffectMix,
    jboolean brirSurroundUpmix,
    jfloat brirWet,
    jfloat eqPreampDb,
    jintArray eqTypesJ,
    jfloatArray eqFreqsJ,
    jfloatArray eqGainsJ,
    jfloatArray eqQsJ,
    jboolean flushTail
) {
    mediatool_openal::ScopedRenderCancelReset cancelGuard;
    if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
    const std::string inputPath = fromJString(env, inputPathJ);
    const std::string outputPath = fromJString(env, outputPathJ);
    const std::string brirPath = fromJString(env, brirPathJ);
    const std::string sofaPath = fromJString(env, sofaPathJ);

    RealtimeSpatialSession session(sampleRate, frameSize, brirPath, sofaPath, /*asyncSimulation=*/false, channelMask);
    std::string error;
    if (!session.init(error)) return JNI_FALSE;
    if (!brirPath.empty() && !session.isBrirLoaded()) return JNI_FALSE;
    if (brirPath.empty() && !sofaPath.empty() && !session.isSofaLoaded()) return JNI_FALSE;

    SoundstageParams params{};
    params.enabled = (enabled == JNI_TRUE);
    params.widthPercent = clampFinite(widthPercent, 0.0f, 150.0f, 100.0f);
    params.elevationDeg = clampFinite(elevationDeg, -60.0f, 90.0f, 0.0f);
    params.azimuthDeg = clampFinite(azimuthDeg, -180.0f, 180.0f, 0.0f);
    params.distanceM = clampFinite(distanceM, 0.8f, 5.0f, 1.5f);
    params.roomPreset = std::max(0, std::min(5, static_cast<int>(roomPreset)));
    params.roomWet = clampFinite(roomWet, 0.0f, 1.0f, 0.25f);
    params.preserveBass = (preserveBass == JNI_TRUE);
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
    params.brirWet = clampFinite(brirWet, 0.0f, 1.0f, 1.0f);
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

    // Skip limiter delay. For video, also align the measured direct arrival.
    int skipFrames = flushTail == JNI_TRUE ? session.limiterLatencyFrames() : session.latencyFrames();
    int64_t writtenFrames = 0;
    auto writeFrames = [&](const float* samples, int count, int64_t limit) -> bool {
        const int skip = std::min(skipFrames, count);
        skipFrames -= skip;
        samples += static_cast<size_t>(skip) * 2u;
        count -= skip;
        count = static_cast<int>(std::min<int64_t>(count, std::max<int64_t>(0, limit - writtenFrames)));
        if (count > 0) {
            for (int i = 0; i < count * 2; ++i) {
                if (!std::isfinite(samples[i]) || std::fabs(samples[i]) > 1.000001f) return false;
            }
            outFile.write(reinterpret_cast<const char*>(samples),
                static_cast<std::streamsize>(count) * 2 * sizeof(float));
            writtenFrames += count;
        }
        return outFile.good();
    };
    int64_t inputFrames = 0;
    int lastBlockFrames = 0;
    while (inFile.good()) {
        if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
        inFile.read(reinterpret_cast<char*>(inBuf.data()), static_cast<std::streamsize>(inBuf.size() * sizeof(float)));
        const std::streamsize bytesRead = inFile.gcount();
        const int frameBytes = inCh * static_cast<int>(sizeof(float));
        if (bytesRead % frameBytes != 0 || inFile.bad()) return JNI_FALSE;
        const int framesRead = static_cast<int>(bytesRead / frameBytes);
        if (framesRead <= 0) break;
        for (int i = 0; i < framesRead * inCh; ++i) {
            if (!std::isfinite(inBuf[static_cast<size_t>(i)])) return JNI_FALSE;
        }
        std::fill(inBuf.begin() + static_cast<std::ptrdiff_t>(framesRead * inCh), inBuf.end(), 0.0f);
        session.processInterleavedMultiCh(inBuf.data(), inCh, outBuf.data(), blockFrames);
        inputFrames += framesRead;
        lastBlockFrames = framesRead;
        if (!writeFrames(outBuf.data(), framesRead, inputFrames)) return JNI_FALSE;
    }
    if (inputFrames == 0) return JNI_FALSE;
    int acousticTail = 0;
    if (flushTail == JNI_TRUE && params.enabled && session.hasTail()) {
        const float efxTailSec = mediatool_openal::estimateEfxTailSeconds(
            params.roomPreset, params.roomWet, params.reverbDecayScale, params.auxEffect, params.auxEffectMix);
        // Measured BRIR is self-contained; neither cap it at the synthetic EFX
        // maximum nor extend it with an unrelated estimated reverb.
        acousticTail = session.isBrirLoaded()
            ? (params.brirWet > 0.0f ? session.brirTailFrames() : 0)
            : std::min(session.sampleRate() * mediatool_openal::kMaxAcousticTailSeconds,
                static_cast<int>(std::ceil(efxTailSec * session.sampleRate())));
    }
    const int hrtfTail = flushTail == JNI_TRUE ? session.hrtfTailFrames() : 0;
    const bool hrtfDominates = hrtfTail >= acousticTail;
    acousticTail = std::max(acousticTail, hrtfTail);
    // The padded end of the last DSP block is valid audio; consume it before advancing the engine.
    const int64_t targetFrames = inputFrames + acousticTail +
        (flushTail == JNI_TRUE ? session.directLatencyFrames() + session.frameSize() : 0);
    const int fadeFrames = (session.isBrirLoaded() || hrtfDominates) ? 0 : std::min(acousticTail / 3, session.sampleRate() / 50);
    auto writeTail = [&](float* samples, int count) -> bool {
        const int skip = std::min(skipFrames, count);
        for (int i = skip; i < count; ++i) {
            const int64_t frame = writtenFrames + i - skip;
            if (fadeFrames > 0 && frame >= targetFrames - fadeFrames) {
                const float gain = std::max(0.0f, static_cast<float>(targetFrames - 1 - frame) / std::max(1, fadeFrames - 1));
                samples[2 * i] *= gain;
                samples[2 * i + 1] *= gain;
            }
        }
        return writeFrames(samples, count, targetFrames);
    };
    if (lastBlockFrames < blockFrames && !writeTail(outBuf.data() + 2 * lastBlockFrames, blockFrames - lastBlockFrames)) return JNI_FALSE;
    std::fill(inBuf.begin(), inBuf.end(), 0.0f);
    while (writtenFrames < targetFrames) {
        if (mediatool_openal::isRenderCancelled()) return JNI_FALSE;
        session.processInterleavedMultiCh(inBuf.data(), inCh, outBuf.data(), blockFrames);
        if (!writeTail(outBuf.data(), blockFrames)) return JNI_FALSE;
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

extern "C" JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeLatencyFrames(JNIEnv*, jobject, jlong handle) {
    return handle ? reinterpret_cast<RealtimeSpatialSession*>(handle)->latencyFrames() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aistudio_mediatool_core_spatial_RealtimeSpatialBridge_nativeDrainFrames(JNIEnv*, jobject, jlong handle) {
    return handle ? reinterpret_cast<RealtimeSpatialSession*>(handle)->drainFrames() : 0;
}
