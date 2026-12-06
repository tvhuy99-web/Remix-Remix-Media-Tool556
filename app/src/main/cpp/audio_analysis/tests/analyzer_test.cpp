// The same implementation compiled into Android; no JNI invocation required here.
#include "../analyzer_jni.cpp"
#include <cassert>
#include <iostream>

static std::array<double,FINAL_VALUES> tone(int rate,int channels,int seconds,double amp,bool invert=false) {
    Analysis a(rate,channels,0);
    assert(a.init());
    std::vector<double> pcm(N*channels);
    std::array<double,BLOCK_VALUES> b{};
    uint64_t length=static_cast<uint64_t>(rate)*seconds;
    for(uint64_t start=0;start<length;start+=N){
        const int count=static_cast<int>(std::min<uint64_t>(N,length-start));
        for(int i=0;i<count;i++){
            const double v=amp*std::sin(2*PI*1000.0*(start+i)/rate);
            pcm[i*channels]=v;
            if(channels==2)pcm[i*channels+1]=invert?-v:v;
        }
        assert(a.process(pcm.data(),count,b.data()));
    }
    std::array<double,FINAL_VALUES> result{};
    assert(a.finish(result.data()));
    return result;
}
int main(){
    for(int rate: {44100,48000,96000}){
        auto mono=tone(rate,1,5,0.1);
        auto stereo=tone(rate,2,5,0.1);
        auto opposite=tone(rate,2,5,0.1,true);
        // Analytic RMS and IEC/ITU K-weighted 1 kHz calibration.
        assert(std::abs(10*std::log10(mono[4])+23.0102999566)<0.000001);
        assert(std::abs(mono[0]+23.0)<0.15);
        assert(std::abs(stereo[0]-mono[0]-3.0102999566)<0.15);
        assert(std::abs(stereo[12]-1)<1e-12);
        assert(std::abs(opposite[12]+1)<1e-12);
        assert(stereo[5]==rate*5.0);
        assert(stereo[6]==0 && stereo[7]==0);
        assert(stereo[2]>=stereo[3] && stereo[2]<0.101);
        int peakBand=static_cast<int>(std::max_element(stereo.begin()+13,stereo.begin()+13+BANDS)-(stereo.begin()+13));
        int expected=static_cast<int>(std::log(1000.0/20.0)/std::log(rate/40.0)*BANDS);
        assert(std::abs(peakBand-expected)<=1);
        assert(stereo[78]>0.0049 && stereo[77]<0.000001 && stereo[79]<0.000001);
        assert(std::abs(stereo[77]+stereo[78]+stereo[79]-0.005)<0.00001);
        std::cout<<"Tone "<<rate<<" Hz, mono LUFS="<<mono[0]<<", stereo LUFS="<<stereo[0]<<", spectrum band="<<peakBand<<"\n";
    }
    {
        Analysis a(48000,1,24);
        assert(a.init());
        std::array<double,BLOCK_VALUES> block{};
        const double pcm[]={-1.0,1.0-std::ldexp(1.0,-23),0.0,1.1,0.25};
        assert(a.process(pcm,5,block.data()));
        std::array<double,FINAL_VALUES> r{};
        assert(a.finish(r.data()));
        assert(!std::isfinite(r[0]));
        assert(r[5]==5 && r[6]==3 && r[7]==1);
        assert(block[72]==0 && block[73]==3 && r[80]==3);
        assert(std::abs(r[3]-1.1)<1e-12);
    }
    {
        Analysis a(48000,2,0);
        assert(a.init());
        std::vector<double> zeros(N*2);
        std::array<double,BLOCK_VALUES> b{};
        for(int i=0;i<50;i++)assert(a.process(zeros.data(),N,b.data()));
        std::array<double,FINAL_VALUES> r{};
        assert(a.finish(r.data()));
        assert(!std::isfinite(r[0]) && r[2]==0 && r[3]==0 && r[4]==0 && !std::isfinite(r[12]));
    }
    // Fs/4 sine with a 45-degree offset: individual samples stay below 1,
    // but the reconstructed signal exceeds sample peak. The library must detect it.
    {
        Analysis a(48000,1,0);
        assert(a.init());
        std::array<double,N> pcm{};
        std::array<double,BLOCK_VALUES> b{};
        for(int i=0;i<N;i++)pcm[i]=0.99*std::sin(2*PI*i/4+PI/4);
        for(int i=0;i<20;i++)assert(a.process(pcm.data(),N,b.data()));
        std::array<double,FINAL_VALUES> r{};
        assert(a.finish(r.data()));
        assert(r[3]<0.71 && r[2]>0.9);
        std::cout<<"Intersample peak: sample="<<r[3]<<", true="<<r[2]<<"\n";
    }
    std::cout<<"Audio Analyzer deterministic native tests passed\n";
}
