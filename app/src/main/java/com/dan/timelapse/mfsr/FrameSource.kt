package com.dan.timelapse.mfsr

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.utils.VideoContainerProbe
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Abstraction over frame extraction — hides the difference between
 * videos (MediaMetadataRetriever) and image sequences (FramesInput.getFrame).
 *
 * All frames returned are RGB CV_8UC3 Mats. Caller is responsible for releasing them.
 */
interface FrameSource {
    /** Total number of frames available. */
    val totalFrames: Int

    /** Input dimensions (pre-any rotation/crop). */
    val width: Int
    val height: Int

    /** Extract a single frame as an RGB Mat. Returns null on failure. */
    fun getFrame(index: Int): Mat?

    /** True when this source can also supply 16-bit (CV_16U) samples. */
    val isHighBitDepth: Boolean get() = false

    /**
     * Local path to the first camera RAW frame, when this source has one.
     * Used to copy the camera Make/Model and EXIF into a DNG. Null for videos
     * and for JPEG/TIFF sequences.
     */
    val rawMetadataSource: String? get() = null

    /**
     * Optional 16-bit frame for MFSR's fusion pass only. Alignment always uses the
     * 8-bit [getFrame], so gate thresholds never change units. Null = fall back.
     */
    fun getFrame16(index: Int): Mat? = null

    /** Release any native resources. Safe to call multiple times. */
    fun release()
}

/**
 * Frame source backed by a video URI using MediaMetadataRetriever.
 * Preferred for video input — no VideoCapture temp file, no double-rotation bug.
 */
class VideoFrameSource(
    private val context: Context,
    private val videoUri: Uri
) : FrameSource {
    private val retriever = MediaMetadataRetriever()
    private var released = false
    private val fps: Float

    override val totalFrames: Int
    override val width: Int
    override val height: Int

    init {
        // Retry setDataSource up to 3x — Scoped Storage FDs can be flaky on first call
        var ok = false
        var lastErr: Exception? = null
        for (attempt in 1..3) {
            try {
                retriever.setDataSource(context, videoUri)
                ok = true
                break
            } catch (e: Exception) {
                lastErr = e
                Thread.sleep(150L * attempt)
            }
        }
        if (!ok) throw lastErr ?: RuntimeException("Failed to open video")

        val metadataCount = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT
        )?.toIntOrNull()?.takeIf { it > 0 }
        val metadataDurationMs = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_DURATION
        )?.toLongOrNull()?.takeIf { it > 0L } ?: 0L
        val captureFps = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE
        )?.toFloatOrNull()?.takeIf { it > 0f }

        // A fragmented MP4 has an empty moov sample table and often no duration, so the
        // retriever reports neither a count nor a length (duration*fps then collapses to
        // 1 frame). One header-only container walk gives both, plus the real rate. This
        // runs on the render/IO thread that builds MFSR, never on the UI thread.
        val probe = if (metadataCount == null || captureFps == null || metadataDurationMs <= 0L) {
            VideoContainerProbe.probe(context, videoUri)
        } else null

        fps = captureFps
            ?: probe?.frameRate?.takeIf { it > 0 }?.toFloat()
            ?: 30f

        val durationMs = metadataDurationMs.takeIf { it > 0L } ?: probe?.durationMs ?: 0L
        val frameCount = metadataCount
            ?: probe?.frameCount?.takeIf { it > 0 }
            ?: if (durationMs > 0L) ((durationMs / 1000.0) * fps).toInt() else 0
        totalFrames = frameCount.coerceAtLeast(1)

        width = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
        )?.toIntOrNull()?.takeIf { it > 0 }
            ?: probe?.width?.takeIf { it > 0 }
            ?: 1920
        height = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
        )?.toIntOrNull()?.takeIf { it > 0 }
            ?: probe?.height?.takeIf { it > 0 }
            ?: 1080
    }

    private fun getFrameAtTimeMs(index: Int): Long {
        // Must scale in floating point: `index / fps * 1_000_000` divided as Ints
        // truncates to whole seconds, so every frame in the same second (and every
        // frame of a clip shorter than 1 s) resolved to the same sample on the
        // getFrameAtTime fallback. A picked anchor then rendered a different frame.
        return com.dan.timelapse.utils.FrameTime.frameIndexToMicros(index, fps)
    }

    private fun bitmapToRgbMat(bitmap: Bitmap): Mat? {
        val bmp = if (bitmap.config != Bitmap.Config.ARGB_8888) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else bitmap

        if (bmp == null) { bitmap.recycle(); return null }

        val mat = Mat()
        try {
            Utils.bitmapToMat(bmp, mat)
            return mat
        } catch (e: Exception) {
            mat.release()
            throw e
        } finally {
            if (bmp !== bitmap) bmp.recycle()
            bitmap.recycle()
        }
    }

    override fun getFrame(index: Int): Mat? {
        if (released) return null
        return try {
            // getFrameAtIndex() is unreliable on many devices: it returns null for
            // HEVC / certain codecs and THROWS `IllegalArgumentException("s == null")`
            // for fragmented MP4 on Android 10. Both mean "use the time path".
            var bitmap: Bitmap? = try {
                retriever.getFrameAtIndex(index)
            } catch (e: Exception) {
                Log.w(
                    "VideoFrameSource",
                    "getFrameAtIndex($index) failed: ${e.message}, falling back to getFrameAtTime"
                )
                null
            }
            if (bitmap == null) {
                bitmap = retriever.getFrameAtTime(
                    getFrameAtTimeMs(index), MediaMetadataRetriever.OPTION_CLOSEST
                )
            }
            if (bitmap == null) return null
            bitmapToRgbMat(bitmap)
        } catch (e: Exception) {
            Log.w("VideoFrameSource", "getFrame($index) failed: ${e.message}")
            null
        }
    }

    override fun release() {
        if (!released) {
            try { retriever.release() } catch (_: Exception) {}
            released = true
        }
    }
}

/**
 * Frame source backed by a FramesInput (image sequences or folders).
 * The FramesInput already handles reading images in RGB, so we just thin-wrap it.
 */
class ImagesFrameSource(private val framesInput: FramesInput) : FrameSource {
    override val totalFrames: Int = framesInput.size
    override val width: Int = framesInput.width
    override val height: Int = framesInput.height
    override val isHighBitDepth: Boolean get() = framesInput.isHighBitDepth
    override val rawMetadataSource: String? get() = framesInput.rawMetadataSource
    override fun getFrame16(index: Int): Mat? = framesInput.getFrame16(index)

    override fun getFrame(index: Int): Mat? {
        return try {
            val mat = framesInput.getFrame(index) ?: return null
            // framesInput.getFrame may return RGB, RGBA, or gray depending on source —
            // normalize to RGB here so MFSR engine gets consistent input.
            if (mat.channels() == 3) return mat

            val rgb = Mat(mat.rows(), mat.cols(), CvType.CV_8UC3)
            when (mat.channels()) {
                4 -> Imgproc.cvtColor(mat, rgb, Imgproc.COLOR_RGBA2RGB, 3)
                1 -> Imgproc.cvtColor(mat, rgb, Imgproc.COLOR_GRAY2RGB, 3)
                else -> mat.copyTo(rgb)
            }
            mat.release()
            rgb
        } catch (e: Exception) {
            Log.w("ImagesFrameSource", "getFrame($index) failed: ${e.message}")
            null
        }
    }

    override fun release() {
        // FramesInput is owned by the caller — don't release it here.
    }
}
