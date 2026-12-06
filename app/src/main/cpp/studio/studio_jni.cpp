#include <jni.h>
#include <exception>
#include <string>
#include "voice.h"

namespace {
std::string utf8(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
}

extern "C" JNIEXPORT void JNICALL
Java_jp_tonekeep_app_studio_engine_NativeVoice_render(
        JNIEnv *env, jclass, jstring input, jstring output, jint rate, jint channels,
        jdouble pitch, jdouble tempo, jint mode, jdouble formants, jobject progress) {
    const auto source = utf8(env, input);
    const auto destination = utf8(env, output);
    if (env->ExceptionCheck()) return;
    auto type = env->GetObjectClass(progress);
    auto update = env->GetMethodID(type, "update", "(D)Z");
    if (!update) return;
    try {
        tonekeep::renderVoice(source, destination, rate, channels, pitch, tempo,
                             static_cast<tonekeep::Formants>(mode), formants,
                             [&](double position) {
                                 const auto running = env->CallBooleanMethod(progress, update, position);
                                 return !env->ExceptionCheck() && running == JNI_TRUE;
                             });
    } catch (const std::exception &error) {
        if (!env->ExceptionCheck()) {
            env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_jp_tonekeep_app_studio_engine_NativeVoice_correct(
        JNIEnv *env, jclass, jstring input, jstring output, jstring plan, jint rate,
        jint channels, jboolean preserve, jobject progress) {
    const auto source = utf8(env, input);
    const auto destination = utf8(env, output);
    const auto trajectory = utf8(env, plan);
    if (env->ExceptionCheck()) return;
    auto type = env->GetObjectClass(progress);
    auto update = env->GetMethodID(type, "update", "(D)Z");
    if (!update) return;
    try {
        tonekeep::correctVoice(source, destination, trajectory, rate, channels, preserve == JNI_TRUE,
                              [&](double position) {
                                  const auto running = env->CallBooleanMethod(progress, update, position);
                                  return !env->ExceptionCheck() && running == JNI_TRUE;
                              });
    } catch (const std::exception &error) {
        if (!env->ExceptionCheck()) {
            env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
        }
    }
}
