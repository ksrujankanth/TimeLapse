package com.dan.timelapse.clean

import android.util.Log
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.VideoFramesInput
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.output.StillFrameWriter
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File

/**
 * Clean Stack — 1x aligned robust temporal fusion for 8..30 stills.
 *
 * Deliberately separate from [com.dan.timelapse.mfsr.MFSRProcessor] so the tested
 * 1.5x/2x/4x MFSR path is untouched and can be A/B compared against this.
 *
 * Pass 1 aligns at 0.5x and estimates a per-channel gain (linear light, gain only).
 * The engine keeps up to 3 full-res frames around the anchor for the median reference.
 * Pass 2 warps at 1x, linearises, Tukey-merges against the reference, then the finish
 * stage applies gated half-res chroma NLM.
 *
 * Output goes through [StillFrameWriter], so the Finish screen's image format
 * (DNG/PNG/TIFF/JPEG) and the F-A1 RGB/BGR contract are honoured. The engine emits
 * BGR 8U; the app pipeline is RGB end-to-end, so the conversion happens once here.
 */
class CleanStackProcessor(
    private val framesInput: FramesInput,
    private val anchorIndex: Int,
    private val maxFrames: Int = 16
) {
    private companion object {
        const val TAG = "CleanStack"
        const val MIN_FRAMES = 8
        const val MAX_FRAMES = 30
        const val PREVIEW_MAX_DIM = 2048
    }

    var onProgress: ((current: Int, total: Int, status: String) -> Unit)? = null
    var cancelCheck: (() -> Boolean)? = null
    var writtenOutputFile: File? = null
    var failureMessage: String? = null

    /**
     * The Transform tab (rotation + centre crop) applied to the fused result.
     * Same contract as MFSRProcessor.outputTransform; null leaves the frame untouched.
     */
    var outputTransform: MainViewModel.TransformState? = null

    fun process(
        outputFile: File,
        format: ImageOutputFormat = ImageOutputFormat.JPEG
    ): Boolean {
        failureMessage = null
        writtenOutputFile = null

        if (framesInput is VideoFramesInput) {
            failureMessage = "Clean Stack works on photos, not video."
            return false
        }
        val total = framesInput.size
        if (total < 2) {
            failureMessage = "Clean Stack needs at least 2 photos."
            return false
        }

        val wanted = maxFrames.coerceIn(MIN_FRAMES, MAX_FRAMES)
        val count = minOf(wanted, total)
        var start = (anchorIndex - count / 2).coerceAtLeast(0)
        if (start + count > total) start = (total - count).coerceAtLeast(0)
        val indices = (start until start + count).toList()

        val anchor = framesInput.getFrame(anchorIndex)
        if (anchor == null || anchor.empty()) {
            failureMessage = "Could not decode the anchor frame."
            return false
        }

        var engine = 0L
        var out: Mat? = null
        try {
            engine = CleanNative.createEngine(anchor.nativeObj, anchorIndex, count)
            if (engine == 0L) {
                failureMessage = "Could not create the Clean engine."
                return false
            }
            Log.i(TAG, "start: ${framesInput.width}x${framesInput.height}, " +
                    "anchor=$anchorIndex, frames=${indices.size}, format=$format")

            // Pass 1: align + photometry.
            val calls = ArrayList<Pair<Int, Int>>(indices.size)
            var ordinal = 0
            for ((k, idx) in indices.withIndex()) {
                if (cancelCheck?.invoke() == true) {
                    failureMessage = "Cancelled"
                    return false
                }
                val frame = framesInput.getFrame(idx)
                if (frame == null || frame.empty()) {
                    Log.w(TAG, "skip undecodable frame $idx")
                } else {
                    try {
                        CleanNative.processFrame(engine, frame.nativeObj, idx)
                        calls.add(idx to ordinal)
                        ordinal++
                    } finally {
                        frame.release()
                    }
                }
                onProgress?.invoke(k + 1, indices.size * 2, "Aligning ${k + 1}/${indices.size}")
            }

            if (!CleanNative.buildReference(engine)) {
                failureMessage = "Could not build the reference frame."
                return false
            }
            val accepted = CleanNative.getAcceptedFrames(engine)
            val sigma = CleanNative.getSigma(engine)
            val c = CleanNative.getTukeyScale(engine)
            Log.i(TAG, "aligned=$accepted/${indices.size}, sigma=$sigma, tukey c=$c")
            if (accepted < 2) {
                failureMessage = "Only ${accepted} frames aligned; need at least 2."
                return false
            }

            // Pass 2: merge.
            for ((k, call) in calls.withIndex()) {
                if (cancelCheck?.invoke() == true) {
                    failureMessage = "Cancelled"
                    return false
                }
                val frame = framesInput.getFrame(call.first)
                if (frame == null || frame.empty()) continue
                try {
                    CleanNative.accumulateFrame(engine, frame.nativeObj, call.second)
                } finally {
                    frame.release()
                }
                onProgress?.invoke(
                    indices.size + k + 1, indices.size * 2,
                    "Merging ${k + 1}/${calls.size}"
                )
            }

            val bgr = Mat()
            if (!CleanNative.finalizeEngine(engine, bgr.nativeObj) || bgr.empty()) {
                bgr.release()
                failureMessage = "Clean finish failed."
                return false
            }
            // The engine emits BGR 8U; the app pipeline is RGB end-to-end and
            // StillFrameWriter (and the JPEG path) expect RGB.
            val rgb = Mat()
            try {
                Imgproc.cvtColor(bgr, rgb, Imgproc.COLOR_BGR2RGB)
            } finally {
                bgr.release()
            }
            out = rgb

            val transformed = applyOutputTransform(rgb)
            val toWrite = transformed ?: rgb
            val saved: Boolean
            try {
                saved = StillFrameWriter.write(
                    outputFile, toWrite, format, framesInput.rawMetadataSource
                )
                // A DNG/TIFF/16-bit PNG cannot be decoded by BitmapFactory, and the
                // Save tab prefers a sibling _preview.jpg (same contract as MFSR).
                // Must run before `transformed` is released.
                if (saved && needsPreview(format)) writePreview(outputFile, toWrite)
            } finally {
                transformed?.release()
            }
            if (!saved) {
                failureMessage = "Could not write ${outputFile.name}."
                return false
            }
            writtenOutputFile = outputFile
            onProgress?.invoke(indices.size * 2, indices.size * 2, "Saved")
            Log.i(TAG, "saved ${outputFile.absolutePath} (${toWrite.cols()}x${toWrite.rows()}, " +
                    "format=$format)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "failed", e)
            failureMessage = e.message ?: "Clean Stack failed."
            return false
        } finally {
            out?.release()
            anchor.release()
            if (engine != 0L) CleanNative.destroyEngine(engine)
        }
    }

    /**
     * @return the transformed clone, or null when the transform is identity.
     * The caller owns the returned Mat. Mirrors MFSRProcessor.applyOutputTransform.
     */
    private fun applyOutputTransform(mat: Mat): Mat? {
        val transform = outputTransform ?: return null
        var current: Mat? = null
        val rotationCode = com.dan.timelapse.utils.TransformMath.rotationCode(transform.rotation)
        if (rotationCode != null) {
            val rotated = Mat()
            Core.rotate(mat, rotated, rotationCode)
            current = rotated
        }
        val ratio = transform.getAspectRatio()
        if (ratio != null && ratio > 0f) {
            val source = current ?: mat
            val (w, h) = com.dan.timelapse.utils.TransformMath.centerCropSize(
                source.cols(), source.rows(), ratio
            )
            if (w != source.cols() || h != source.rows()) {
                val (x, y) = com.dan.timelapse.utils.TransformMath.centerCropOrigin(
                    source.cols(), source.rows(), w, h
                )
                val roi = Mat(source, Rect(x, y, w, h))
                val cropped = roi.clone()
                roi.release()
                current?.release()
                current = cropped
            }
        }
        return current
    }

    private fun needsPreview(format: ImageOutputFormat): Boolean = when (format) {
        ImageOutputFormat.DNG, ImageOutputFormat.TIFF, ImageOutputFormat.PNG -> true
        ImageOutputFormat.JPEG, ImageOutputFormat.AUTO -> false
    }

    private fun writePreview(target: File, rgb: Mat) {
        var small: Mat? = null
        var previewBgr: Mat? = null
        var params: MatOfInt? = null
        try {
            val scale = kotlin.math.min(
                1.0,
                PREVIEW_MAX_DIM.toDouble() /
                    kotlin.math.max(rgb.cols(), rgb.rows()).coerceAtLeast(1)
            )
            val w = (rgb.cols() * scale).toInt().coerceAtLeast(1)
            val h = (rgb.rows() * scale).toInt().coerceAtLeast(1)
            val source = if (w == rgb.cols() && h == rgb.rows()) {
                rgb
            } else {
                Mat().also { resized ->
                    small = resized
                    Imgproc.resize(
                        rgb, resized, Size(w.toDouble(), h.toDouble()),
                        0.0, 0.0, Imgproc.INTER_AREA
                    )
                }
            }
            previewBgr = Mat()
            Imgproc.cvtColor(source, previewBgr, Imgproc.COLOR_RGB2BGR)
            val previewFile = File(
                target.parent,
                "${target.nameWithoutExtension}_preview.jpg"
            )
            params = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 90)
            Imgcodecs.imwrite(previewFile.absolutePath, previewBgr, params)
            Log.i(TAG, "saved preview: ${previewFile.absolutePath} (${w}x$h)")
        } catch (e: Exception) {
            // A missing preview only affects the Save tab's display; the file is valid.
            Log.w(TAG, "preview failed (non-fatal)", e)
        } finally {
            params?.release()
            previewBgr?.release()
            small?.release()
        }
    }
}
