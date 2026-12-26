#include "clean_engine.h"

#include <opencv2/calib3d.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>
#include <opencv2/video.hpp>   // MOTION_EUCLIDEAN

#include <algorithm>
#include <cmath>
#include <cstdio>

#ifdef __ANDROID__
#include <android/log.h>
#define CLEAN_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CleanEngine", __VA_ARGS__)
#define CLEAN_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "CleanEngine", __VA_ARGS__)
#else
#define CLEAN_LOGI(...) do { std::printf(__VA_ARGS__); std::printf("\n"); } while (0)
#define CLEAN_LOGW(...) do { std::printf(__VA_ARGS__); std::printf("\n"); } while (0)
#endif

using namespace cv;

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

CleanEngine::CleanEngine() = default;
CleanEngine::~CleanEngine() = default;

void CleanEngine::resetCanvasCaches() {
    anchorCanvas_.release();
    anchorMask_.release();
    canvasPrepared_ = false;
}

void CleanEngine::setCanvasTransform(const cv::Mat& affine, int outWidth, int outHeight) {
    resetCanvasCaches();
    if (affine.rows == 2 && affine.cols == 3 && outWidth > 0 && outHeight > 0) {
        affine.convertTo(canvasTransform_, CV_32F);
        canvasW_ = outWidth;
        canvasH_ = outHeight;
    } else {
        canvasTransform_ = Mat::eye(2, 3, CV_32F);
        canvasW_ = anchorRGB_.cols;
        canvasH_ = anchorRGB_.rows;
    }
}

std::vector<float> CleanEngine::acceptedTransforms() const {
    std::vector<float> out;
    out.reserve(recs_.size() * 6);
    for (const auto& r : recs_) {
        if (!r.accepted || r.warp.empty()) continue;
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 3; col++) {
                out.push_back(r.warp.at<float>(row, col));
            }
        }
    }
    return out;
}

void CleanEngine::ensureCanvasPrepared() {
    if (canvasPrepared_ || anchorRGB_.empty()) return;
    if (canvasW_ <= 0 || canvasH_ <= 0) {
        canvasW_ = anchorRGB_.cols;
        canvasH_ = anchorRGB_.rows;
    }
    if (canvasTransform_.empty()) {
        canvasTransform_ = Mat::eye(2, 3, CV_32F);
    }
    warpAffine(anchorRGB_, anchorCanvas_, canvasTransform_,
               Size(canvasW_, canvasH_), INTER_LINEAR, BORDER_CONSTANT, Scalar(0));
    Mat ones(anchorRGB_.size(), CV_8UC1, Scalar(255));
    warpAffine(ones, anchorMask_, canvasTransform_,
               Size(canvasW_, canvasH_), INTER_NEAREST, BORDER_CONSTANT, Scalar(0));
    canvasPrepared_ = true;
}

void CleanEngine::buildLut(std::vector<float>& lut) {
    lut.resize(256);
    for (int i = 0; i < 256; i++) {
        const float s = i / 255.0f;
        lut[i] = (s <= 0.04045f) ? (s / 12.92f) : std::pow((s + 0.055f) / 1.055f, 2.4f);
    }
}

Mat CleanEngine::toRgb8(const Mat& in) {
    if (in.empty()) return Mat();
    Mat rgb;
    if (in.channels() == 4) cvtColor(in, rgb, COLOR_RGBA2RGB);
    else if (in.channels() == 1) cvtColor(in, rgb, COLOR_GRAY2RGB);
    else rgb = in;
    if (rgb.depth() != CV_8U) {
        Mat out;
        const double s = (rgb.depth() == CV_16U) ? (1.0 / 257.0) : 255.0;
        rgb.convertTo(out, CV_8UC3, s);
        return out;
    }
    return rgb.clone();
}

Mat CleanEngine::grayHalfOf(const Mat& rgb) {
    Mat half, gray;
    resize(rgb, half, Size(std::max(1, rgb.cols / 2), std::max(1, rgb.rows / 2)),
           0, 0, INTER_AREA);
    cvtColor(half, gray, COLOR_RGB2GRAY);
    return gray;
}

bool CleanEngine::init(const Mat& anchor, int anchorIndex, int maxFrames) {
    err_.clear();
    if (anchor.empty()) { err_ = "empty anchor"; return false; }
    anchorRGB_ = toRgb8(anchor);
    if (anchorRGB_.empty()) { err_ = "anchor conversion failed"; return false; }
    anchorIndex_ = anchorIndex;
    maxFrames_ = std::max(8, std::min(30, maxFrames));
    anchorHalfGray_ = grayHalfOf(anchorRGB_);
    orb_ = ORB::create(1200);
    try {
        Mat blur;
        GaussianBlur(anchorHalfGray_, blur, Size(3, 3), 1.0);
        orb_->detectAndCompute(blur, noArray(), anchorKp_, anchorDesc_);
    } catch (...) {
        anchorKp_.clear();
        anchorDesc_.release();
    }
    buildLut(lut_);
    recs_.reserve(maxFrames_);
    callToRec_.reserve(maxFrames_);
    refFrames_.clear();
    sum_.release();
    wsum_.release();
    resetCanvasCaches();
    canvasTransform_ = Mat::eye(2, 3, CV_32F);
    canvasW_ = anchorRGB_.cols;
    canvasH_ = anchorRGB_.rows;
    accepted_ = 0;
    CLEAN_LOGI("init: anchor %dx%d half %dx%d, %zu keypoints, maxFrames=%d",
               anchorRGB_.cols, anchorRGB_.rows, anchorHalfGray_.cols, anchorHalfGray_.rows,
               anchorKp_.size(), maxFrames_);
    return true;
}

Mat CleanEngine::alignHalf(const Mat& grayHalf, double* outCC) {
    if (outCC) *outCC = 0.0;
    if (grayHalf.empty() || anchorHalfGray_.empty()) return Mat();

    Mat init = Mat::eye(2, 3, CV_32F);
    if (!anchorDesc_.empty()) {
        try {
            std::vector<KeyPoint> kp;
            Mat des;
            Mat blur;
            GaussianBlur(grayHalf, blur, Size(3, 3), 1.0);
            orb_->detectAndCompute(blur, noArray(), kp, des);
            if (!des.empty() && kp.size() >= 10) {
                BFMatcher matcher(NORM_HAMMING, false);
                std::vector<std::vector<DMatch>> knn;
                matcher.knnMatch(des, anchorDesc_, knn, 2);
                std::vector<Point2f> cur, ref;
                for (auto& m : knn) {
                    if (m.size() >= 2 && m[0].distance < 0.77f * m[1].distance) {
                        cur.push_back(kp[m[0].queryIdx].pt);
                        ref.push_back(anchorKp_[m[0].trainIdx].pt);
                    }
                }
                if (cur.size() >= 10) {
                    Mat mask;
                    Mat aff = estimateAffinePartial2D(Mat(cur), Mat(ref), mask,
                                                      RANSAC, 3.0);
                    if (!aff.empty()) {
                        aff.convertTo(init, CV_32F);
                    }
                }
            }
        } catch (...) {
            // ECC from identity is still a valid fallback.
        }
    }

    // Coarse-to-fine ECC on the half-res grays. findTransformECC(template, input)
    // returns W mapping template -> input; we pass (current, anchor) so W maps
    // current -> anchor, which is what warpAffine expects.
    const int LEVELS = 3;
    std::vector<Mat> c(LEVELS), a(LEVELS);
    c[0] = grayHalf;
    a[0] = anchorHalfGray_;
    for (int i = 1; i < LEVELS; i++) {
        pyrDown(c[i - 1], c[i]);
        pyrDown(a[i - 1], a[i]);
    }
    Mat warp = init.clone();
    const float s = std::pow(2.0f, (float)(LEVELS - 1));
    warp.at<float>(0, 2) /= s;
    warp.at<float>(1, 2) /= s;

    double cc = 0.0;
    for (int lv = LEVELS - 1; lv >= 0; lv--) {
        try {
            cc = findTransformECC(c[lv], a[lv], warp, MOTION_EUCLIDEAN,
                                  TermCriteria(TermCriteria::COUNT + TermCriteria::EPS, 100, 1e-5));
        } catch (...) {
            // Keep the previous level's estimate.
        }
        if (lv > 0) {
            warp.at<float>(0, 2) *= 2.0f;
            warp.at<float>(1, 2) *= 2.0f;
        }
    }
    // Half-res translation -> full-res translation.
    warp.at<float>(0, 2) *= 2.0f;
    warp.at<float>(1, 2) *= 2.0f;
    if (outCC) *outCC = cc;
    return warp;
}

bool CleanEngine::processFrame(const Mat& frame, int index) {
    if (anchorRGB_.empty()) { err_ = "init not called"; return false; }
    Mat rgb = toRgb8(frame);
    if (rgb.empty()) {
        Rec bad; bad.accepted = false; bad.warp = Mat();
        callToRec_.push_back(-1);
        return false;
    }
    if (rgb.size() != anchorRGB_.size()) {
        resize(rgb, rgb, anchorRGB_.size(), 0, 0, INTER_AREA);
    }

    double cc = 0.0;
    Mat warp = alignHalf(grayHalfOf(rgb), &cc);
    if (warp.empty() || cc < 0.90) {
        Rec bad; bad.accepted = false; bad.warp = Mat();
        callToRec_.push_back(-1);
        CLEAN_LOGI("frame %d rejected: cc=%.3f", index, cc);
        return false;
    }

    // Photometry in linear light: multiplicative gain only. The old 8-bit sRGB
    // offset does not exist in linear space and would crush or lift the black.
    Mat halfRgb, halfWarp;
    resize(rgb, halfRgb, Size(std::max(1, rgb.cols / 2), std::max(1, rgb.rows / 2)),
           0, 0, INTER_AREA);
    Mat halfWarpM = warp.clone();
    halfWarpM.at<float>(0, 2) *= 0.5f;
    halfWarpM.at<float>(1, 2) *= 0.5f;
    warpAffine(halfRgb, halfWarp, halfWarpM, anchorHalfGray_.size(), INTER_LINEAR,
               BORDER_REPLICATE);

    Mat anchorHalf;
    resize(anchorRGB_, anchorHalf, anchorHalfGray_.size(), 0, 0, INTER_AREA);

    float gain[3] = {1.f, 1.f, 1.f};
    for (int ch = 0; ch < 3; ch++) {
        double sumA = 0.0, sumB = 0.0;
        int n = 0;
        for (int y = 0; y < anchorHalf.rows; y += 2) {
            const uchar* pa = anchorHalf.ptr<uchar>(y);
            const uchar* pb = halfWarp.ptr<uchar>(y);
            for (int x = 0; x < anchorHalf.cols; x += 2) {
                sumA += lut_[pa[x * 3 + ch]];
                sumB += lut_[pb[x * 3 + ch]];
                n++;
            }
        }
        if (n > 0 && sumB > 1e-4 && sumA > 1e-4) {
            gain[ch] = clampf((float)(sumA / sumB), 0.70f, 1.45f);
        }
    }

    Rec rec;
    rec.warp = warp;
    rec.accepted = true;
    for (int ch = 0; ch < 3; ch++) rec.gain[ch] = gain[ch];
    recs_.push_back(rec);
    callToRec_.push_back((int)recs_.size() - 1);
    accepted_++;

    // Keep up to 3 full-res aligned frames around the anchor for the reference.
    if (std::abs(index - anchorIndex_) <= 1 && refFrames_.size() < 3) {
        Mat aligned;
        warpAffine(rgb, aligned, warp, anchorRGB_.size(), INTER_LINEAR, BORDER_REPLICATE);
        std::vector<Mat> ch;
        split(aligned, ch);
        for (int k = 0; k < 3; k++) {
            Mat f;
            ch[k].convertTo(f, CV_32F);
            f *= gain[k];
            f.convertTo(ch[k], CV_8U);
        }
        merge(ch, aligned);
        refFrames_.push_back(aligned);
    }

    CLEAN_LOGI("frame %d accepted cc=%.3f gain=[%.3f,%.3f,%.3f] refs=%zu",
               index, cc, gain[0], gain[1], gain[2], refFrames_.size());
    return true;
}

bool CleanEngine::buildReference() {
    // The reference must be the ANCHOR, not a median: on a moving subject a
    // median-of-3/5 reference is blurred, and every real detail then differs
    // from it and gets rejected by the Tukey weight. The anchor keeps the
    // detail; the median is used only to estimate the noise scale.
    ref_ = anchorRGB_.clone();

    // sigma from the difference between two aligned reference frames. For two
    // noisy samples the difference has variance 2*sigma^2, hence the sqrt(2).
    std::vector<float> diffs;
    diffs.reserve((anchorRGB_.rows / 8 + 1) * (anchorRGB_.cols / 8 + 1));
    if (refFrames_.size() >= 2) {
        Mat ga, gb;
        cvtColor(refFrames_[0], ga, COLOR_RGB2GRAY);
        cvtColor(refFrames_[1], gb, COLOR_RGB2GRAY);
        for (int y = 0; y < ga.rows; y += 8) {
            const uchar* pa = ga.ptr<uchar>(y);
            const uchar* pb = gb.ptr<uchar>(y);
            for (int x = 0; x < ga.cols; x += 8) {
                diffs.push_back(std::fabs((float)pa[x] - (float)pb[x]));
            }
        }
    }
    if (!diffs.empty()) {
        size_t mid = diffs.size() / 2;
        std::nth_element(diffs.begin(), diffs.begin() + mid, diffs.end());
        sigma_ = clampf(1.4826f * diffs[mid] / 1.4142f, 1.0f, 30.0f);
    } else {
        sigma_ = 4.0f;
    }
    c_ = 6.0f * sigma_;
    // The full-res reference frames are no longer needed; free ~108 MB before pass 2.
    refFrames_.clear();
    refFrames_.shrink_to_fit();
    CLEAN_LOGI("reference: anchor, sigma=%.2f levels, tukey c=%.1f",
               sigma_, c_);
    return true;
}

bool CleanEngine::accumulate(const Mat& frame, int callIndex) {
    if (ref_.empty()) { err_ = "buildReference not called"; return false; }
    if (callIndex < 0 || callIndex >= (int)callToRec_.size()) return false;
    const int ri = callToRec_[callIndex];
    if (ri < 0 || ri >= (int)recs_.size()) return false;
    const Rec& rec = recs_[ri];
    if (!rec.accepted) return false;

    Mat rgb = toRgb8(frame);
    if (rgb.empty()) return false;
    if (rgb.size() != anchorRGB_.size()) {
        resize(rgb, rgb, anchorRGB_.size(), 0, 0, INTER_AREA);
    }
    // Compose the canvas policy (anchor -> output) with this frame's alignment
    // (frame -> anchor). Identity canvas reproduces the historical path.
    ensureCanvasPrepared();
    Mat M = Mat::zeros(2, 3, CV_32F);
    for (int row = 0; row < 2; row++) {
        const float c0 = canvasTransform_.at<float>(row, 0);
        const float c1 = canvasTransform_.at<float>(row, 1);
        for (int col = 0; col < 3; col++) {
            float v = c0 * rec.warp.at<float>(0, col) +
                      c1 * rec.warp.at<float>(1, col);
            if (col == 2) v += canvasTransform_.at<float>(row, 2);
            M.at<float>(row, col) = v;
        }
    }
    Mat aligned;
    warpAffine(rgb, aligned, M, Size(canvasW_, canvasH_), INTER_LINEAR,
               BORDER_CONSTANT, Scalar(0));
    Mat ones(rgb.size(), CV_8UC1, Scalar(255));
    Mat validMask;
    warpAffine(ones, validMask, M, Size(canvasW_, canvasH_), INTER_NEAREST,
               BORDER_CONSTANT, Scalar(0));

    if (sum_.empty()) {
        sum_ = Mat::zeros(canvasH_, canvasW_, CV_32FC3);
        wsum_ = Mat::zeros(canvasH_, canvasW_, CV_32FC1);
    }

    const float c = c_;
    for (int y = 0; y < aligned.rows; y++) {
        const uchar* p = aligned.ptr<uchar>(y);
        const uchar* a = anchorCanvas_.ptr<uchar>(y);
        const uchar* am = anchorMask_.ptr<uchar>(y);
        const uchar* vm = validMask.ptr<uchar>(y);
        Vec3f* s = sum_.ptr<Vec3f>(y);
        float* wrow = wsum_.ptr<float>(y);
        for (int x = 0; x < aligned.cols; x++) {
            if (!vm[x]) continue;
            const int j = x * 3;
            const float l0 = lut_[p[j + 0]] * rec.gain[0];
            const float l1 = lut_[p[j + 1]] * rec.gain[1];
            const float l2 = lut_[p[j + 2]] * rec.gain[2];
            if (!am[x] || !ghostReject_) {
                // Expanded canvas margin outside the anchor frame, or ghost
                // rejection disabled: weight every covering frame equally.
                s[x][0] += l0;
                s[x][1] += l1;
                s[x][2] += l2;
                wrow[x] += 1.0f;
                continue;
            }
            const float r0 = lut_[a[j + 0]];
            const float r1 = lut_[a[j + 1]];
            const float r2 = lut_[a[j + 2]];
            const float d = std::max(std::max(std::fabs(l0 - r0), std::fabs(l1 - r1)),
                                     std::fabs(l2 - r2));
            if (d < c) {
                const float t = 1.0f - (d / c) * (d / c);
                const float w = t * t;
                s[x][0] += l0 * w;
                s[x][1] += l1 * w;
                s[x][2] += l2 * w;
                wrow[x] += w;
            }
        }
    }
    accumulated_++;
    if (accumulated_ % 4 == 0) {
        CLEAN_LOGI("merged %d frames", accumulated_);
    }
    return true;
}

bool CleanEngine::finalize(Mat& out) {
    ensureCanvasPrepared();
    if (sum_.empty() || wsum_.empty()) {
        out = anchorCanvas_.empty() ? anchorRGB_.clone() : anchorCanvas_.clone();
        cvtColor(out, out, COLOR_RGB2BGR);
        return true;
    }

    // Divide in place in sum_ to avoid a second full-frame float buffer.
    // Where fewer than half the samples agree with the anchor, fall back to the
    // anchor pixel: this is the per-pixel equivalent of MFSR's anchor layer, and
    // it keeps moving subjects sharp instead of averaging them into a blur.
    // On an expanded canvas a pixel outside the anchor has no anchor fallback;
    // use its available samples, or black where no frame covered it.
    const float need = 0.5f * (float)std::max(1, accumulated_);
    for (int y = 0; y < sum_.rows; y++) {
        Vec3f* s = sum_.ptr<Vec3f>(y);
        const float* w = wsum_.ptr<float>(y);
        const uchar* a = anchorCanvas_.ptr<uchar>(y);
        const uchar* am = anchorMask_.ptr<uchar>(y);
        for (int x = 0; x < sum_.cols; x++) {
            if (w[x] >= need) {
                s[x] = s[x] / w[x];
            } else if (am[x]) {
                const int j = x * 3;
                s[x] = Vec3f(lut_[a[j + 0]], lut_[a[j + 1]], lut_[a[j + 2]]);
            } else if (w[x] > 1e-6f) {
                s[x] = s[x] / w[x];
            } else {
                s[x] = Vec3f(0.0f, 0.0f, 0.0f);
            }
        }
    }
    wsum_.release();

    Mat enc(sum_.size(), CV_8UC3);
    for (int y = 0; y < enc.rows; y++) {
        const Vec3f* l = sum_.ptr<Vec3f>(y);
        uchar* o = enc.ptr<uchar>(y);
        for (int x = 0; x < enc.cols; x++) {
            for (int ch = 0; ch < 3; ch++) {
                float v = clampf(l[x][ch], 0.0f, 1.0f);
                float s = (v <= 0.0031308f) ? (12.92f * v)
                                            : (1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f);
                if (toneOn_) {
                    s = std::pow(clampf(s, 0.0f, 1.0f), 0.95f);
                }
                o[x * 3 + ch] = (uchar)clampf(s * 255.0f + 0.5f, 0.0f, 255.0f);
            }
        }
    }

    // Normalise the fused mean to the anchor. A linear-light average is
    // physically correct but reads brighter than the gamma-space stack the
    // camera produced; without this the A/B compares two different exposures.
    {
        if (matchBrightness_) {
            Scalar mEnc = anchorMask_.empty() ? mean(enc) : mean(enc, anchorMask_);
            Scalar mAnchor = anchorMask_.empty() ? mean(anchorRGB_) : mean(anchorCanvas_, anchorMask_);
            const double e = mEnc[0] + mEnc[1] + mEnc[2];
            const double a = mAnchor[0] + mAnchor[1] + mAnchor[2];
            if (e > 1e-3 && a > 1e-3) {
                const double ratio = std::min(1.15, std::max(0.85, a / e));
                enc.convertTo(enc, -1, ratio);
                CLEAN_LOGI("brightness normalised to anchor: %.3f", ratio);
            }
        } else {
            CLEAN_LOGI("brightness normalisation disabled");
        }
    }

    // Chroma NLM only if there is residual chroma noise. Smoothing a clean stack
    // erases real colour detail; the 1.0-level gate is from the benchmark.
    Mat ycc;
    cvtColor(enc, ycc, COLOR_RGB2YCrCb);
    std::vector<Mat> planes;
    split(ycc, planes);
    auto chromaSigma = [](const Mat& p) {
        Mat f, b;
        p.convertTo(f, CV_32F);
        GaussianBlur(f, b, Size(0, 0), 3.0);
        Mat d = f - b;
        Scalar m, s;
        meanStdDev(d, m, s);
        return (float)s[0];
    };
    const float cs = std::max(chromaSigma(planes[1]), chromaSigma(planes[2]));
    if (chromaDenoise_ && cs >= 1.5f && chromaH_ > 0.0f) {
        std::vector<Mat> den(3);
        den[0] = planes[0];
        for (int k = 1; k <= 2; k++) {
            Mat small, ds, up;
            resize(planes[k], small, Size(std::max(1, planes[k].cols / 2),
                                          std::max(1, planes[k].rows / 2)),
                   0, 0, INTER_AREA);
            fastNlMeansDenoising(small, ds, chromaH_, 5, 15);
            resize(ds, up, planes[k].size(), 0, 0, INTER_LINEAR);
            den[k] = up;
        }
        Mat merged;
        merge(den, merged);
        cvtColor(merged, enc, COLOR_YCrCb2RGB);
        CLEAN_LOGI("chroma NLM: sigma %.2f -> applied h=%.1f", cs, chromaH_);
    } else {
        CLEAN_LOGI("chroma NLM skipped: sigma %.2f", cs);
    }

    // Mild single-scale unsharp on L* only. The robust merge is deliberately soft;
    // without this the 1x stack looks cleaner but flatter than MFSR. Default
    // amount 0.5, radius 1.1 px; the Studio Detail slider scales this 0..1.
    if (sharpAmount_ > 0.001f) {
        Mat lab;
        cvtColor(enc, lab, COLOR_RGB2Lab);
        std::vector<Mat> ch;
        split(lab, ch);
        Mat Lf, blur;
        ch[0].convertTo(Lf, CV_32F);
        GaussianBlur(Lf, blur, Size(0, 0), 1.1);
        addWeighted(Lf, 1.0 + sharpAmount_, blur, -sharpAmount_, 0.0, Lf);
        cv::max(Lf, Scalar(0), Lf);
        cv::min(Lf, Scalar(255), Lf);
        Lf.convertTo(ch[0], CV_8U);
        merge(ch, lab);
        cvtColor(lab, enc, COLOR_Lab2RGB);
        CLEAN_LOGI("detail unsharp amount %.2f", sharpAmount_);
    }

    cvtColor(enc, out, COLOR_RGB2BGR);
    CLEAN_LOGI("finalize: %d frames, sigma %.2f, out %dx%d",
               accumulated_, sigma_, out.cols, out.rows);
    return true;
}
