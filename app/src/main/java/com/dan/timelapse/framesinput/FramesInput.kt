package com.dan.timelapse.framesinput

import android.net.Uri
import com.dan.timelapse.raw.RawDecoder
import com.dan.timelapse.utils.UriFile
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

abstract class FramesInput {
    abstract val name: String
    abstract var width: Int
    abstract var height: Int
    abstract val fps: Int
    abstract val size: Int
    open val videoUri: Uri? = null
    open val durationMs: Long = 0L // For videos

    /**
     * URI that must be persisted in the session so it can be restored.
     *
     * For a video this is the document URI. For a folder it is the *tree* URI:
     * only the tree URI is granted with takePersistableUriPermission(), so saving
     * the first child image instead made every folder session un-restorable and
     * made the startup check clear the session (and, before this fix, the whole
     * preferences file).
     */
    open val persistableUri: Uri? get() = videoUri

    /**
     * True when the input carries more than 8 bits per channel (16-bit TIFF/PNG), so
     * lossy output formats should be avoided.
     */
    open val isHighBitDepth: Boolean get() = false

    /**
     * Local path to the first camera RAW frame when this input is a RAW sequence.
     * A DNG can carry the source camera's Make/Model and capture EXIF; this is
     * the file the writer re-opens for that metadata. Null otherwise.
     */
    open val rawMetadataSource: String? get() = null

    /**
     * Optional 16-bit (CV_16U) frame source used by MFSR's fusion pass and by the
     * 16-bit Light Trails still stack. Preview and other effects keep using the
     * 8-bit [getFrame] so nothing downstream has to understand 16-bit Mats.
     * Returns null when unavailable; callers fall back.
     *
     * [fixedExposure] disables LibRaw auto-bright for RAW frames. It defaults to
     * false so MFSR keeps its existing behaviour; the Light Trails still path
     * passes true to keep every frame of a sequence on one exposure scale.
     */
    open fun getFrame16(index: Int, fixedExposure: Boolean = false): Mat? = null

    /**
     * True linear-light RGB frame (CV_32FC3, [0,1]) for the deep-sky star stack.
     *
     * Camera RAW uses LibRaw's linear output (gamma 1,1 and no auto-bright); JPEG
     * and TIFF/PNG are converted through the inverse sRGB curve. Returning null is
     * not fatal: [com.dan.timelapse.deepsky.StarStackProcessor] falls back to
     * [getFrame16] and then [getFrame].
     */
    open fun getLinearFrame(index: Int): Mat? = null

    /**
     * Resolved files of an image sequence, when the input is one. Used by the
     * session scanner to read EXIF metadata and previews for every frame without
     * opening a second provider query per file. Video and unknown input return null.
     */
    open fun sessionUris(): List<UriFile>? = null

    /**
     * Camera WB/matrix for the linear stack. Camera RAW is decoded in camera
     * colour space (no pre-stack WB or sRGB matrix); [StarStackProcessor] applies
     * these values once, after averaging, so sensor noise is not multiplied by
     * the colour transform. Null for non-RAW input, where the frames are already
     * display-encoded sRGB.
     */
    open fun linearColorInfo(): RawDecoder.CameraColor? =
        rawMetadataSource?.let { RawDecoder.colorInfo(it) }

    /**
     * Preview used for star detection. For camera RAW this is a linear,
     * fixed-exposure 8-bit decode: the display preview is auto-brightened and, on
     * the Pixel 8 Pro burst, its sky sits at sqrt-luma ~0.84, which compresses the
     * stars below any useful threshold. Linear keeps the sky near 10/255 and the
     * stars near 70/255.
     */
    open fun getStarPreviewFrame(index: Int): Mat? = getPreviewFrame(index)

    /** True when this index is a camera RAW frame. */
    open fun isRawFrame(index: Int): Boolean = false

    /** Number of camera RAW frames; equal to [size] for an all-JPEG sequence. */
    open val rawFrameCount: Int get() = size

    /**
     * Walk the sequence from [start].
     *
     * [step] is the input-speed stride: deliver source frames `start`, `start + step`,
     * `start + 2*step`, … Implementations that can skip cheaply SHOULD honour it —
     * `ImagesFramesInput` skips the decode entirely and `VideoFramesInput` uses
     * `grab()` instead of `read()`. The callback still receives the ABSOLUTE source
     * index, and the first delivered frame is always [start], so the caller can
     * compute the delivered count as `((end - start) / step) + 1`.
     */
    abstract fun forEachFrame(
        start: Int,
        step: Int = 1,
        progress: (Int, Int) -> Unit,
        callback: (Int, Int, Mat) -> Boolean
    )

    /**
     * Decode frames for motion analysis, downscaled to roughly [targetWidth].
     *
     * Stabilization analysis does not need full resolution, and decoding a 12 MP
     * JPEG at 1/4 scale is an order of magnitude cheaper than decoding it fully
     * and resizing. Inputs that can do better than the default override this.
     * The callback owns nothing: the frame is released by the input.
     */
    open fun forEachAnalysisFrame(
        start: Int,
        targetWidth: Int,
        step: Int = 1,
        callback: (Int, Mat) -> Boolean
    ) {
        forEachFrame(start, step, { _, _ -> }) { index, _, frame ->
            if (frame.cols() <= targetWidth) {
                callback(index, frame)
            } else {
                val scale = targetWidth.toDouble() / frame.cols()
                val small = Mat()
                try {
                    Imgproc.resize(
                        frame, small,
                        Size(targetWidth.toDouble(), frame.rows() * scale),
                        0.0, 0.0, Imgproc.INTER_AREA
                    )
                    callback(index, small)
                } finally {
                    small.release()
                }
            }
        }
    }

    // New method for random access (Playback/Scrubbing)
    abstract fun getFrame(index: Int): Mat?

    /**
     * Display-only frame for the preview canvas.
     *
     * Defaults to [getFrame]. Inputs backed by full-resolution stills override it
     * with a sampled decode: the preview keeps three pooled ARGB bitmaps, so a
     * 21 MP source cost 257 MB of live bitmaps plus a ~171 MB transient per
     * decode, which is more than a 1.9 GB device can give (the render then failed
     * with "Failed to allocate 85675008 bytes"). Render, export and MFSR paths
     * must keep using [getFrame].
     */
    open fun getPreviewFrame(index: Int): Mat? = getFrame(index)

    /**
     * Frame for the video render loop, decoded for the size the encoder will
     * actually receive.
     *
     * Defaults to [getFrame]. `ImagesFramesInput` overrides it with a sampled
     * decode whenever the source is much larger than [targetWidth] x
     * [targetHeight], so a 21 MP JPEG folder rendered at 1440p does not decode
     * 21 MP per frame. The target is expressed in SOURCE orientation (the caller
     * swaps it for a 90/270 degree Transform rotation). Still export, Clean Stack
     * and MFSR must keep using [getFrame].
     */
    open fun getRenderFrame(index: Int, targetWidth: Int, targetHeight: Int): Mat? =
        getFrame(index)

    /**
     * Render-loop walk. Defaults to [forEachFrame]; stills-backed inputs decode
     * each frame for the render target instead of sensor resolution.
     */
    open fun forEachRenderFrame(
        start: Int,
        step: Int,
        targetWidth: Int,
        targetHeight: Int,
        progress: (Int, Int) -> Unit,
        callback: (Int, Int, Mat) -> Boolean
    ) {
        forEachFrame(start, step, progress, callback)
    }

    abstract fun firstFrame(): Mat
    abstract fun release()
}