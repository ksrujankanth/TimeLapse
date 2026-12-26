#include <jni.h>

#include "clean_engine.h"

static bool clearPending(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return true;
    }
    return false;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_dan_timelapse_clean_CleanNative_createEngine(
    JNIEnv* env, jobject, jlong anchorAddr, jint anchorIndex, jint maxFrames) {
    if (clearPending(env)) return 0L;
    auto* anchor = reinterpret_cast<cv::Mat*>(anchorAddr);
    if (!anchor || anchor->empty()) return 0L;
    try {
        auto* engine = new CleanEngine();
        if (!engine->init(*anchor, anchorIndex, maxFrames)) {
            delete engine;
            return 0L;
        }
        return reinterpret_cast<jlong>(engine);
    } catch (...) {
        return 0L;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dan_timelapse_clean_CleanNative_processFrame(
    JNIEnv* env, jobject, jlong engineAddr, jlong frameAddr, jint index) {
    if (clearPending(env)) return JNI_FALSE;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    auto* frame = reinterpret_cast<cv::Mat*>(frameAddr);
    if (!engine || !frame || frame->empty()) return JNI_FALSE;
    try {
        return engine->processFrame(*frame, index) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dan_timelapse_clean_CleanNative_buildReference(
    JNIEnv* env, jobject, jlong engineAddr) {
    if (clearPending(env)) return JNI_FALSE;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    if (!engine) return JNI_FALSE;
    try {
        return engine->buildReference() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dan_timelapse_clean_CleanNative_accumulateFrame(
    JNIEnv* env, jobject, jlong engineAddr, jlong frameAddr, jint callIndex) {
    if (clearPending(env)) return JNI_FALSE;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    auto* frame = reinterpret_cast<cv::Mat*>(frameAddr);
    if (!engine || !frame || frame->empty()) return JNI_FALSE;
    try {
        return engine->accumulate(*frame, callIndex) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dan_timelapse_clean_CleanNative_finalizeEngine(
    JNIEnv* env, jobject, jlong engineAddr, jlong outputAddr) {
    if (clearPending(env)) return JNI_FALSE;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    auto* output = reinterpret_cast<cv::Mat*>(outputAddr);
    if (!engine || !output) return JNI_FALSE;
    try {
        cv::Mat result;
        if (!engine->finalize(result) || result.empty()) return JNI_FALSE;
        *output = result;
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_dan_timelapse_clean_CleanNative_destroyEngine(
    JNIEnv* env, jobject, jlong engineAddr) {
    if (clearPending(env)) return;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    delete engine;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_dan_timelapse_clean_CleanNative_getAcceptedFrames(
    JNIEnv*, jobject, jlong engineAddr) {
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    return engine ? engine->acceptedFrames() : 0;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_dan_timelapse_clean_CleanNative_getSigma(
    JNIEnv*, jobject, jlong engineAddr) {
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    return engine ? engine->sigma() : 0.0f;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_dan_timelapse_clean_CleanNative_getTukeyScale(
    JNIEnv*, jobject, jlong engineAddr) {
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    return engine ? engine->tukeyScale() : 0.0f;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_dan_timelapse_clean_CleanNative_getAcceptedTransforms(
    JNIEnv* env, jobject, jlong engineAddr) {
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    if (!engine) return env->NewFloatArray(0);
    const auto values = engine->acceptedTransforms();
    jfloatArray arr = env->NewFloatArray((jsize)values.size());
    if (arr && !values.empty()) {
        env->SetFloatArrayRegion(arr, 0, (jsize)values.size(), values.data());
    }
    return arr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dan_timelapse_clean_CleanNative_setCanvasTransform(
    JNIEnv* env, jobject, jlong engineAddr, jfloatArray affineArray,
    jint outWidth, jint outHeight) {
    if (clearPending(env)) return JNI_FALSE;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    if (!engine || !affineArray || env->GetArrayLength(affineArray) != 6) return JNI_FALSE;
    try {
        jfloat values[6];
        env->GetFloatArrayRegion(affineArray, 0, 6, values);
        cv::Mat m(2, 3, CV_32F);
        for (int i = 0; i < 6; i++) m.at<float>(i / 3, i % 3) = values[i];
        engine->setCanvasTransform(m, (int)outWidth, (int)outHeight);
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_dan_timelapse_clean_CleanNative_setOptions(
    JNIEnv* env, jobject, jlong engineAddr, jboolean ghostReject,
    jboolean matchBrightness, jfloat detailAmount, jboolean chromaDenoise) {
    if (clearPending(env)) return;
    auto* engine = reinterpret_cast<CleanEngine*>(engineAddr);
    if (!engine) return;
    engine->setGhostRejectEnabled(ghostReject == JNI_TRUE);
    engine->setMatchBrightness(matchBrightness == JNI_TRUE);
    engine->setDetailAmount(detailAmount);
    engine->setChromaEnabled(chromaDenoise == JNI_TRUE);
}
