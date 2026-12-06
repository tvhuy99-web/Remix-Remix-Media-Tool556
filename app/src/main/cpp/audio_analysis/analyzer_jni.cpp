#include <jni.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <memory>
#include <vector>
#include <ebur128.h>
#include <pffft.h>

namespace {
constexpr int N=4096, BANDS=64, BLOCK_VALUES=8+BANDS+2, FINAL_VALUES=13+BANDS+4;
constexpr double PI=3.14159265358979323846;
constexpr double NaN=std::numeric_limits<double>::quiet_NaN();

struct Analysis {
    int rate, channels, integerBits;
    uint64_t frames=0, fullScale=0, overScale=0, peakFrame=0, nextShortTerm=0;
    double globalPeak=0, lastShortTerm=NaN;
    std::array<double,3> broadBands{};
    std::array<double,2> sum{}, square{}, peak{};
    double cross=0;
    ebur128_state* loud=nullptr;
    PFFFT_Setup* fft=nullptr;
    float *input=nullptr,*output=nullptr,*work=nullptr;
    bool finished=false;
    std::array<double,BANDS> spectrum{};
    std::array<double,N> hann{};
    std::array<int,N/2+1> bandIndex{};
    double spectrumWeight=0;
    Analysis(int sr,int ch,int bits):rate(sr),channels(ch),integerBits(bits){}
    bool init(){
        loud=ebur128_init(channels,rate,EBUR128_MODE_I|EBUR128_MODE_LRA|EBUR128_MODE_TRUE_PEAK|EBUR128_MODE_HISTOGRAM);
        fft=pffft_new_setup(N,PFFFT_REAL);
        input=static_cast<float*>(pffft_aligned_malloc(N*sizeof(float)));
        output=static_cast<float*>(pffft_aligned_malloc(N*sizeof(float)));
        work=static_cast<float*>(pffft_aligned_malloc(N*sizeof(float)));
        if(loud && channels==1 && ebur128_set_channel(loud,0,EBUR128_CENTER)!=EBUR128_SUCCESS) return false;
        for(int i=0;i<N;i++) hann[i]=0.5-0.5*std::cos(2*PI*i/(N-1));
        for(int k=1;k<=N/2;k++){
            const double hz=k*static_cast<double>(rate)/N;
            bandIndex[k]=std::clamp(static_cast<int>(std::log(std::max(20.0,hz)/20.0)/std::log(rate/40.0)*BANDS),0,BANDS-1);
        }
        return loud && fft && input && output && work;
    }
    ~Analysis(){
        if(loud) ebur128_destroy(&loud);
        if(fft) pffft_destroy_setup(fft);
        if(input) pffft_aligned_free(input);
        if(output) pffft_aligned_free(output);
        if(work) pffft_aligned_free(work);
    }
    bool process(const double* pcm,int count,double* result){
        if(finished || count<=0 || count>N) return false;
        double lo=std::numeric_limits<double>::infinity(),hi=-lo,sq=0,p=0;
        double localLeft=0,localRight=0,localCross=0;
        uint64_t hits=0,overs=0;
        int firstHit=-1,lastHit=-1;
        const double positiveLimit=integerBits>0?1.0-std::ldexp(1.0,1-integerBits):1.0;
        for(int i=0;i<count;i++){
            for(int c=0;c<channels;c++){
                const double x=pcm[i*channels+c],a=std::abs(x);
                if(!std::isfinite(x)||!std::isfinite(x*x)) return false;
                sum[c]+=x; square[c]+=x*x; peak[c]=std::max(peak[c],a);
                lo=std::min(lo,x); hi=std::max(hi,x); sq+=x*x; p=std::max(p,a);
                if(a>globalPeak){globalPeak=a;peakFrame=frames+i;}
                if(x>=positiveLimit||x<=-1.0){
                    hits++;
                    if(firstHit<0) firstHit=i;
                    lastHit=i;
                }
                if(a>1.0) overs++;
            }
            if(channels==2){
                const double l=pcm[2*i],r=pcm[2*i+1];
                cross+=l*r; localCross+=l*r; localLeft+=l*l; localRight+=r*r;
            }
        }
        if(ebur128_add_frames_double(loud,pcm,count)!=EBUR128_SUCCESS) return false;
        frames+=count;fullScale+=hits;overScale+=overs;
        result[0]=lo;result[1]=hi;result[2]=sq/(count*channels);result[3]=p;
        result[4]=static_cast<double>(hits);result[5]=static_cast<double>(overs);
        result[6]=channels==2&&localLeft>0&&localRight>0?std::clamp(localCross/std::sqrt(localLeft*localRight),-1.0,1.0):NaN;
        // A library short-term query scans a three-second window. Query at
        // approximately one-second intervals, not once per FFT block.
        if(frames>=static_cast<uint64_t>(rate)*3 && frames>=nextShortTerm){
            double st=NaN;
            lastShortTerm=ebur128_loudness_shortterm(loud,&st)==EBUR128_SUCCESS&&std::isfinite(st)?st:NaN;
            nextShortTerm=frames+rate;
        }
        result[7]=lastShortTerm;
        result[8+BANDS]=firstHit;
        result[9+BANDS]=lastHit;
        // The FFT itself is performed by PFFFT. All exact waveform statistics
        // above consume every sample independently of graph resolution.
        std::array<double,BANDS> powers{};
        std::array<double,3> broad{};
        if(count>=32){
            double windowPower=0;
            for(int i=0;i<count;i++){
                const double w=count==N?hann[i]:0.5-0.5*std::cos(2*PI*i/(count-1));
                windowPower+=w*w;
            }
            for(int c=0;c<channels;c++){
                std::fill(input,input+N,0.0f);
                for(int i=0;i<count;i++){
                    const double w=count==N?hann[i]:0.5-0.5*std::cos(2*PI*i/(count-1));
                    input[i]=static_cast<float>(pcm[i*channels+c]*w);
                    if(!std::isfinite(input[i]))return false;
                }
                pffft_transform_ordered(fft,input,output,work,PFFFT_FORWARD);
                for(int k=1;k<=N/2;k++){
                    const double re=k==N/2?output[1]:output[2*k];
                    const double im=k==N/2?0.0:output[2*k+1];
                    const double e=(re*re+im*im)*(k==N/2?1.0:2.0)/(N*windowPower*channels);
                    if(!std::isfinite(e))return false;
                    powers[bandIndex[k]]+=e;
                    const double hz=k*static_cast<double>(rate)/N;
                    broad[hz<250?0:hz<2000?1:2]+=e;
                }
            }
            for(int j=0;j<BANDS;j++)spectrum[j]+=powers[j]*count;
            for(int j=0;j<3;j++) broadBands[j]+=broad[j]*count;
            spectrumWeight+=count;
        }
        for(int j=0;j<BANDS;j++)result[8+j]=powers[j];
        return true;
    }
    bool finish(double* result){
        if(finished||frames==0)return false;
        finished=true;
        double integrated=NaN,range=NaN;
        if(frames>=static_cast<uint64_t>(rate)*4/10&&ebur128_loudness_global(loud,&integrated)!=EBUR128_SUCCESS)return false;
        if(frames>=static_cast<uint64_t>(rate)*3&&std::isfinite(integrated)&&ebur128_loudness_range(loud,&range)!=EBUR128_SUCCESS)return false;
        // Read integrated loudness first. Flush the interpolation tail for true
        // peak without including padding in the displayed source statistics.
        std::vector<double> zeros(static_cast<size_t>(rate/10+1)*channels,0);
        if(ebur128_add_frames_double(loud,zeros.data(),zeros.size()/channels)!=EBUR128_SUCCESS)return false;
        double tp=0;
        for(int c=0;c<channels;c++){
            double cp=0;
            if(ebur128_true_peak(loud,c,&cp)!=EBUR128_SUCCESS)return false;
            tp=std::max(tp,cp);
        }
        result[0]=integrated;result[1]=range;
        result[2]=std::max(tp,*std::max_element(peak.begin(),peak.end()));
        result[3]=*std::max_element(peak.begin(),peak.end());
        result[4]=(square[0]+square[1])/(static_cast<double>(frames)*channels);
        result[5]=static_cast<double>(frames);result[6]=static_cast<double>(fullScale);result[7]=static_cast<double>(overScale);
        result[8]=square[0]/frames;result[9]=channels==2?square[1]/frames:NaN;
        result[10]=sum[0]/frames;result[11]=channels==2?sum[1]/frames:NaN;
        result[12]=channels==2&&square[0]>0&&square[1]>0?std::clamp(cross/std::sqrt(square[0]*square[1]),-1.0,1.0):NaN;
        for(int j=0;j<BANDS;j++)result[13+j]=spectrumWeight>0?spectrum[j]/spectrumWeight:0;
        for(int j=0;j<3;j++) result[13+BANDS+j]=spectrumWeight>0?broadBands[j]/spectrumWeight:0;
        result[16+BANDS]=static_cast<double>(peakFrame);
        return true;
    }
};
Analysis* ptr(jlong h){return reinterpret_cast<Analysis*>(static_cast<intptr_t>(h));}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_aistudio_mediatool_core_analysis_NativeAudioAnalyzer_nativeCreate(JNIEnv*,jobject,jint rate,jint channels,jint bits){
    if(rate<8000||rate>192000||channels<1||channels>2||bits<0||bits>32)return 0;
    try{auto state=std::make_unique<Analysis>(rate,channels,bits);if(!state->init())return 0;
        return static_cast<jlong>(reinterpret_cast<intptr_t>(state.release()));}catch(...){return 0;}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_analysis_NativeAudioAnalyzer_nativeProcess(JNIEnv* env,jobject,jlong handle,jobject buffer,jint count,jdoubleArray out){
    auto* state=ptr(handle);
    if(!state||!buffer||!out||count<=0||count>N||env->GetArrayLength(out)!=BLOCK_VALUES)return JNI_FALSE;
    auto* pcm=static_cast<const double*>(env->GetDirectBufferAddress(buffer));
    if(!pcm||env->GetDirectBufferCapacity(buffer)<static_cast<jlong>(count)*state->channels*static_cast<jlong>(sizeof(double)))return JNI_FALSE;
    std::array<double,BLOCK_VALUES> data{};
    try{if(!state->process(pcm,count,data.data()))return JNI_FALSE;
        env->SetDoubleArrayRegion(out,0,BLOCK_VALUES,data.data());return env->ExceptionCheck()?JNI_FALSE:JNI_TRUE;}catch(...){return JNI_FALSE;}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_aistudio_mediatool_core_analysis_NativeAudioAnalyzer_nativeFinish(JNIEnv* env,jobject,jlong handle,jdoubleArray out){
    auto* state=ptr(handle);if(!state||!out||env->GetArrayLength(out)!=FINAL_VALUES)return JNI_FALSE;
    std::array<double,FINAL_VALUES> data{};
    try{if(!state->finish(data.data()))return JNI_FALSE;env->SetDoubleArrayRegion(out,0,FINAL_VALUES,data.data());
        return env->ExceptionCheck()?JNI_FALSE:JNI_TRUE;}catch(...){return JNI_FALSE;}
}
extern "C" JNIEXPORT void JNICALL
Java_com_aistudio_mediatool_core_analysis_NativeAudioAnalyzer_nativeDestroy(JNIEnv*,jobject,jlong handle){delete ptr(handle);}
