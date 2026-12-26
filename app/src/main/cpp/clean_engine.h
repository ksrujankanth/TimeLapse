#pragma once

#include <opencv2/core.hpp>
#include <opencv2/features2d.hpp>
#include <string>
#include <vector>

/**
 * CleanEngine — additive 1x temporal stack for the "Clean Stack" effect.
 *
 * Deliberately separate from MFSREngineV2 so the tested 1.5x/2x/4x path is untouched.
 * Pure OpenCV C++: no JNI, no Android headers. The JNI wrapper is clean_jni.cpp.
 *
 * Pipeline:
 *   pass 1  align each frame at 0.5x (ORB -> ECC), estimate a per-channel gain
 *   ref     median of up to 3 full-res aligned frames around the anchor
 *   pass 2  warp at 1x, linearise, Tukey biweight against the reference, accumulate
 *   finish  divide, encode sRGB, gated half-res chroma NLM, optional tone
 */
class CleanEngine {
public:
    CleanEngine();
    ~CleanEngine();

    bool init(const cv::Mat& anchor, int anchorIndex, int maxFrames);

    /** Pass 1: align, photometry, store the transform. */
    bool processFrame(const cv::Mat& frame, int index);

    /** Build the median reference and the Tukey scale from the stored frames. */
    bool buildReference();

    /** Pass 2: merge a frame by its pass-1 call ordinal. */
    bool accumulate(const cv::Mat& frame, int callIndex);

    /** Finish: divide, encode, chroma NLM, optional tone. Output is BGR 8U. */
    bool finalize(cv::Mat& out);

    int acceptedFrames() const { return accepted_; }
    float sigma() const { return sigma_; }
    float tukeyScale() const { return c_; }
    const std::string& lastError() const { return err_; }

    void setChromaStrength(float h) { chromaH_ = h; }
    void setToneEnabled(bool on) { toneOn_ = on; }
    void setGhostRejectEnabled(bool on) { ghostReject_ = on; }
    void setMatchBrightness(bool on) { matchBrightness_ = on; }
    void setDetailAmount(float amount) {
        sharpAmount_ = amount < 0.0f ? 0.0f : (amount > 1.0f ? 1.0f : amount);
    }
    void setChromaEnabled(bool on) { chromaDenoise_ = on; }

    /**
     * Output canvas policy computed by StackCanvasMath after pass 1.
     * affine maps anchor/reference 1x coordinates -> canvas coordinates; the
     * output Mat is outWidth x outHeight. Identity/full frame is the default.
     */
    void setCanvasTransform(const cv::Mat& affine, int outWidth, int outHeight);
    /** Accepted frame -> anchor transforms, 6 floats each (row-major 2x3). */
    std::vector<float> acceptedTransforms() const;

private:
    struct Rec {
        cv::Mat warp;          // 2x3 CV_32F, frame -> anchor, full-res
        float gain[3] = {1.f, 1.f, 1.f};
        bool accepted = false;
    };

    cv::Mat alignHalf(const cv::Mat& grayHalf, double* cc);
    static cv::Mat toRgb8(const cv::Mat& in);
    static cv::Mat grayHalfOf(const cv::Mat& rgb);
    static void buildLut(std::vector<float>& lut);
    void ensureCanvasPrepared();
    void resetCanvasCaches();

    cv::Mat anchorRGB_;        // CV_8UC3
    cv::Mat anchorHalfGray_;   // CV_8UC1, half size
    cv::Ptr<cv::ORB> orb_;
    std::vector<cv::KeyPoint> anchorKp_;
    cv::Mat anchorDesc_;
    int anchorIndex_ = 0;
    int maxFrames_ = 30;

    std::vector<Rec> recs_;
    std::vector<int> callToRec_;

    std::vector<cv::Mat> refFrames_;  // up to 3 full-res CV_8UC3, aligned + gain applied
    cv::Mat ref_;                     // median of refFrames_, CV_8UC3

    cv::Mat sum_;                     // CV_32FC3, 0..1 linear
    cv::Mat wsum_;                    // CV_32FC1
    std::vector<float> lut_;          // 256 entries: sRGB code -> linear 0..1

    // Canvas policy (applied in pass 2). Defaults to the anchor frame at 1x.
    cv::Mat canvasTransform_;         // 2x3 CV_32F, anchor -> canvas
    int canvasW_ = 0;
    int canvasH_ = 0;
    cv::Mat anchorCanvas_;            // CV_8UC3 anchor warped to the canvas
    cv::Mat anchorMask_;              // CV_8UC1 255 where the anchor covers
    bool canvasPrepared_ = false;

    float sigma_ = 4.0f;
    float c_ = 32.0f;
    float chromaH_ = 6.0f;
    bool toneOn_ = false;
    bool ghostReject_ = true;
    bool matchBrightness_ = true;
    float sharpAmount_ = 0.5f;
    bool chromaDenoise_ = true;
    int accepted_ = 0;
    int accumulated_ = 0;
    std::string err_;
};
