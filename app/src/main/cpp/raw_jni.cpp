// JNI bridge for camera RAW input (LibRaw) and DNG output.
//
// Input:  LibRaw demosaics the file and hands back an sRGB, 8- or 16-bit RGB
//         image. The rest of the app expects RGB for an 8-bit frame and RGB for
//         the 16-bit MFSR fusion frame, so no channel swap happens here.
// Output: DNG writing lives in dng_writer.cpp (16-bit linear RGB).

#include <jni.h>

#include <android/log.h>
#include <string>

#include "dng_writer.h"
#include "libraw/libraw.h"
#include "opencv2/core.hpp"

#define RAW_TAG "RawDecoder"
#define RAW_LOGI(...) __android_log_print(ANDROID_LOG_INFO, RAW_TAG, __VA_ARGS__)
#define RAW_LOGW(...) __android_log_print(ANDROID_LOG_WARN, RAW_TAG, __VA_ARGS__)
#define RAW_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, RAW_TAG, __VA_ARGS__)

namespace {

std::string jstringToUtf8(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

jstring makeError(JNIEnv* env, const std::string& message) {
    return env->NewStringUTF(message.c_str());
}

/** Empty error string means success -> a real Java null. */
jstring errorOrNull(JNIEnv* env, const std::string& message) {
    return message.empty() ? nullptr : env->NewStringUTF(message.c_str());
}

const char* librawError(int code) {
    const char* text = libraw_strerror(code);
    return text ? text : "unknown LibRaw error";
}

}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_dan_timelapse_raw_RawDecoder_nativeProbe(
        JNIEnv* env, jobject, jstring path) {
    const std::string file = jstringToUtf8(env, path);
    if (file.empty()) return nullptr;

    try {
        LibRaw processor;
        processor.imgdata.params.output_bps = 16;
        processor.imgdata.params.output_color = 1;  // sRGB
        int rc = processor.open_file(file.c_str());
        if (rc != LIBRAW_SUCCESS) {
            RAW_LOGW("probe: open_file(%s) failed: %s", file.c_str(), librawError(rc));
            return nullptr;
        }

        int width = 0, height = 0, colors = 0, bps = 0;
        processor.get_mem_image_format(&width, &height, &colors, &bps);
        if (width <= 0 || height <= 0) {
            RAW_LOGW("probe: invalid dimensions %dx%d for %s", width, height, file.c_str());
            return nullptr;
        }

        jint values[6];
        values[0] = width;
        values[1] = height;
        values[2] = processor.imgdata.sizes.flip;
        values[3] = colors;
        values[4] = bps;
        values[5] = processor.imgdata.idata.colors;
        jintArray out = env->NewIntArray(6);
        if (out != nullptr) env->SetIntArrayRegion(out, 0, 6, values);
        RAW_LOGI("probe: %s -> %dx%d flip=%d colors=%d bps=%d make=%s model=%s",
                 file.c_str(), width, height, values[2], colors, bps,
                 processor.imgdata.idata.make, processor.imgdata.idata.model);
        return out;
    } catch (const std::exception& e) {
        RAW_LOGE("probe: exception for %s: %s", file.c_str(), e.what());
    } catch (...) {
        RAW_LOGE("probe: unknown exception for %s", file.c_str());
    }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dan_timelapse_raw_RawDecoder_nativeDecode(
        JNIEnv* env, jobject, jstring path, jlong matAddr,
        jboolean keepDepth16, jboolean halfSize) {
    const std::string file = jstringToUtf8(env, path);
    if (file.empty()) return makeError(env, "empty path");
    auto* out = reinterpret_cast<cv::Mat*>(matAddr);
    if (out == nullptr) return makeError(env, "null output Mat");

    try {
        LibRaw processor;
        LibRaw& raw = processor;
        raw.imgdata.params.output_bps = keepDepth16 ? 16 : 8;
        raw.imgdata.params.output_color = 1;      // sRGB
        raw.imgdata.params.use_camera_wb = 1;     // as-shot white balance
        raw.imgdata.params.use_auto_wb = 0;
        raw.imgdata.params.user_qual = 3;         // AHD
        raw.imgdata.params.no_auto_bright = 0;
        raw.imgdata.params.auto_bright_thr = 0.01f;
        raw.imgdata.params.half_size = halfSize ? 1 : 0;
        raw.imgdata.params.user_flip = -1;        // follow the file's orientation

        int rc = raw.open_file(file.c_str());
        if (rc != LIBRAW_SUCCESS) {
            return makeError(env, std::string("open_file: ") + librawError(rc));
        }
        rc = raw.unpack();
        if (rc != LIBRAW_SUCCESS) {
            return makeError(env, std::string("unpack: ") + librawError(rc));
        }
        rc = raw.dcraw_process();
        if (rc != LIBRAW_SUCCESS && raw.imgdata.params.half_size) {
            // Some non-Bayer DNGs do not implement half-size. Retry at full size
            // rather than dropping the frame.
            RAW_LOGW("decode: half-size failed (%s) for %s, retrying full size",
                     librawError(rc), file.c_str());
            raw.imgdata.params.half_size = 0;
            rc = raw.dcraw_process();
        }
        if (rc != LIBRAW_SUCCESS) {
            return makeError(env, std::string("dcraw_process: ") + librawError(rc));
        }

        int width = 0, height = 0, colors = 0, bps = 0;
        raw.get_mem_image_format(&width, &height, &colors, &bps);
        if (width <= 0 || height <= 0 || colors < 1 || colors > 4 || (bps != 8 && bps != 16)) {
            return makeError(env, "unsupported output format");
        }
        const int type = bps == 16 ? CV_16UC(colors) : CV_8UC(colors);
        out->create(height, width, type);
        const int stride = width * (bps / 8) * colors;
        int copyRc = raw.copy_mem_image(out->data, stride, 0);
        if (copyRc != 0) {
            out->release();
            return makeError(env, std::string("copy_mem_image: ") + librawError(copyRc));
        }

        RAW_LOGI("decode: %s -> %dx%d %d-bit %dch half=%d make=%s model=%s",
                 file.c_str(), width, height, bps, colors, halfSize ? 1 : 0,
                 raw.imgdata.idata.make, raw.imgdata.idata.model);
        return nullptr;
    } catch (const std::exception& e) {
        RAW_LOGE("decode: exception for %s: %s", file.c_str(), e.what());
        return makeError(env, std::string("exception: ") + e.what());
    } catch (...) {
        RAW_LOGE("decode: unknown exception for %s", file.c_str());
        return makeError(env, "unknown exception");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dan_timelapse_raw_RawDecoder_nativeWriteDng(
        JNIEnv* env, jobject, jstring path, jlong matAddr, jstring sourceRaw) {
    const std::string file = jstringToUtf8(env, path);
    const std::string source = jstringToUtf8(env, sourceRaw);
    if (file.empty()) return makeError(env, "empty path");
    auto* mat = reinterpret_cast<cv::Mat*>(matAddr);
    if (mat == nullptr || mat->empty()) return makeError(env, "empty image");
    return errorOrNull(env, writeLinearDng(file, *mat, source));
}
