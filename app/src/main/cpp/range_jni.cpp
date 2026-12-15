// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <fstream>
#include "../../../../shared/range.hpp"

extern "C" JNIEXPORT jintArray JNICALL
Java_jp_tonekeep_app_SongRange_measure(JNIEnv* env,jclass,jstring file,jboolean isolated,jobject progress) {
    const char* path=env->GetStringUTFChars(file,nullptr);
    if(!path)return nullptr;
    std::ifstream pcm(path,std::ios::binary);
    env->ReleaseStringUTFChars(file,path);
    auto callback=env->GetMethodID(env->GetObjectClass(progress),"test","(I)Z");
    if(!callback)return nullptr;
    try {
        auto range=tonekeep::detectRange(pcm,isolated,[&](int frame){
            auto keep=env->CallBooleanMethod(progress,callback,frame);
            return !env->ExceptionCheck() && keep;
        });
        std::array<jint,133> values{};
        values[0]=range.low;values[1]=range.high;values[2]=range.mainLow;values[3]=range.mainHigh;
        values[4]=(int)std::lround(range.confidence*1000);
        std::copy(range.milliseconds.begin(),range.milliseconds.end(),values.begin()+5);
        auto result=env->NewIntArray(values.size());
        if(result)env->SetIntArrayRegion(result,0,values.size(),values.data());
        return result;
    } catch(const std::exception& error) {
        if(!env->ExceptionCheck())env->ThrowNew(env->FindClass("java/io/IOException"),error.what());
        return nullptr;
    }
}
