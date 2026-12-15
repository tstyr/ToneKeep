// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <istream>
#include <stdexcept>

namespace tonekeep {
struct VocalRange {
    int low, high, mainLow, mainHigh;
    double confidence;
    std::array<int,128> milliseconds;
};

inline constexpr auto rangeAlgorithm = "tk-periodicity-1";

// 8 kHz stereo PCM. Keep a bounded working window and compare the stereo
// center channel with its sides to reject material dominated by the sides.
template<class Continue>
VocalRange detectRange(std::istream& pcm, bool isolated, Continue keepGoing) {
    constexpr int window=400, hop=200, lagMin=8, lagMax=136;
    std::array<int16_t,window*2> samples{};
    std::array<double,window> signal{};
    std::array<double,lagMax+1> correlation{};
    std::array<int,128> histogram{};
    int previous=-1, run=0, accepted=0, voiced=0, frames=0;
    double quality=0, sum=0;
    auto flush=[&] {
        if(previous>=0 && run>=5) {
            histogram[previous]+=run*25;
            accepted+=run;
            quality+=sum;
        }
        run=0;
        sum=0;
    };
    if(!pcm.read(reinterpret_cast<char*>(samples.data()),sizeof(samples)))
        throw std::runtime_error("音程を測れる長さの音声がありません。");
    do {
        if((frames++%20)==0 && !keepGoing(frames))throw std::runtime_error("中止しました。");
        double center=0,sides=0;
        for(int i=0;i<window;++i) {
            auto left=(double)samples[2*i],right=(double)samples[2*i+1];
            auto mid=(left+right)*.5;
            center+=mid*mid;
            sides+=(left-right)*(left-right)*.25;
            signal[i]=i==0?0:mid-.92*(samples[2*i-2]+samples[2*i-1])*.5;
        }
        int note=-1;
        double clarity=0;
        if(center>window*200.0*200.0 && (isolated || sides<center*.55)) {
            for(int lag=lagMin-1;lag<=lagMax;++lag) {
                double ab=0,a=0,b=0;
                for(int i=1;i<window-lagMax;++i) {
                    const auto x=signal[i],y=signal[i+lag];
                    ab+=x*y;a+=x*x;b+=y*y;
                }
                correlation[lag]=(a>0&&b>0)?ab/std::sqrt(a*b):0;
            }
            int peak=0;
            const double largest=*std::max_element(correlation.begin()+lagMin,correlation.end());
            const double threshold=std::max(isolated?.86:.94,largest-.055);
            for(int lag=lagMin;lag<lagMax;++lag) {
                if(correlation[lag]>=threshold && correlation[lag]>=correlation[lag-1] &&
                   correlation[lag]>=correlation[lag+1]){peak=lag;break;}
            }
            // A strong adjacent peak can be an overtone. Require that the first
            // accepted period is comparable to the most periodic longer lag.
            if(peak>0) {
                clarity=correlation[peak];
                const double a=correlation[peak-1], b=correlation[peak+1];
                const double d=2*(2*clarity-a-b);
                auto period=peak+(d>0?std::clamp((b-a)/d,-.5,.5):0);
                note=(int)std::lround(69+12*std::log2(8000/period/440));
                if(note<36 || note>88)note=-1;
            }
        }
        if(note>=0)++voiced;
        if(note!=previous) {flush();previous=note;}
        if(note>=0){++run;sum+=clarity;}
        std::copy(samples.begin()+hop*2,samples.end(),samples.begin());
    } while(pcm.read(reinterpret_cast<char*>(samples.data()+(window-hop)*2),hop*2*sizeof(int16_t)));
    flush();

    if(accepted<24 || accepted<voiced*.60)
        throw std::runtime_error("安定した音程を特定できません。ボーカルのみの音源を使うか、音域を入力してください。");
    // Exclude isolated short outliers even when they made it through the hold filter.
    int total=0,first=-1,last=-1;
    for(int i=0;i<128;++i) {
        if(histogram[i]<std::max(175,(int)(accepted*25*.003)))histogram[i]=0;
        if(histogram[i]){if(first<0)first=i;last=i;total+=histogram[i];}
    }
    if(first<0)throw std::runtime_error("音域を確定できません。");
    auto quantile=[&](double fraction) {
        int cumulative=0;
        for(int i=first;i<=last;++i)if((cumulative+=histogram[i])>=total*fraction)return i;
        return last;
    };
    double confidence=(quality/accepted)*(accepted/(double)voiced);
    return {first,last,quantile(.10),quantile(.90),std::min(isolated?.95:.55,confidence),histogram};
}
} // namespace tonekeep
