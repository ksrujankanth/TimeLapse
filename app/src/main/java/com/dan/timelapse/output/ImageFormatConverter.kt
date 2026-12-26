package com.dan.timelapse.output

import android.util.Log
import com.dan.timelapse.raw.RawDecoder
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File

/**
 * Re-encodes an already-rendered image into another output format without
 * re-running the render. Used when the user changes the Save format on the
 * Finish screen after a render has completed.
 *
 * All Mats are handled in OpenCV's BGR order. RawDecoder returns RGB, so the
 * raw branch swaps once here; everything downstream (including the DNG writer,
 * which swaps BGR->RGB) then agrees.
 */
object ImageFormatConverter {

    private const val TAG = "ImageFormatConverter"

    fun convert(
        source: File,
        target: File,
        format: ImageOutputFormat,
        sourceRawPath: String? = null
    ): String? {
        if (format == ImageOutputFormat.AUTO) return "AUTO cannot be written directly"
        if (!source.exists() || source.length() <= 0L) return "source is missing"

        val mat = decode(source, keepDepth = format != ImageOutputFormat.JPEG)
            ?: return failTarget(target, "cannot decode ${source.name}")
        val bgr = toBgr(mat) ?: run {
            mat.release()
            return failTarget(target, "unsupported channel layout (${mat.channels()} channels)")
        }
        if (bgr !== mat) mat.release()

        return try {
            val error = write(bgr, target, format, sourceRawPath)
            if (error != null) failTarget(target, error) else null
        } finally {
            bgr.release()
        }
    }

    /**
     * A failed conversion must never leave a truncated target (or a stale DNG
     * preview beside it) for the Finish screen or a retry to pick up.
     */
    private fun failTarget(target: File, message: String): String {
        runCatching { if (target.exists()) target.delete() }
        runCatching { previewFileFor(target).delete() }
        return message
    }

    private fun decode(source: File, keepDepth: Boolean): Mat? {
        return if (RawDecoder.isRawName(source.name)) {
            // RawDecoder gives RGB; imread gives BGR. Normalise to BGR.
            val rgb = RawDecoder.decode(source.absolutePath, keepDepth = keepDepth) ?: return null
            val bgr = Mat()
            try {
                Imgproc.cvtColor(rgb, bgr, Imgproc.COLOR_RGB2BGR)
                bgr
            } catch (e: Exception) {
                Log.w(TAG, "RGB->BGR failed for ${source.name}", e)
                bgr.release()
                null
            } finally {
                rgb.release()
            }
        } else {
            // Always read the container's native depth. IMREAD_COLOR on a 16-bit
            // TIFF/PNG relies on OpenCV's implicit 16U -> 8U conversion; the JPEG
            // writer below has an explicit 1/257 conversion and must see the 16-bit
            // samples. An 8-bit source is unchanged.
            val mat = Imgcodecs.imread(source.absolutePath, Imgcodecs.IMREAD_UNCHANGED)
            if (mat.empty()) {
                mat.release()
                null
            } else {
                mat
            }
        }
    }

    private fun toBgr(mat: Mat): Mat? {
        if (mat.channels() == 3) return mat
        val out = Mat()
        return try {
            when (mat.channels()) {
                1 -> {
                    Imgproc.cvtColor(mat, out, Imgproc.COLOR_GRAY2BGR)
                    out
                }
                4 -> {
                    Imgproc.cvtColor(mat, out, Imgproc.COLOR_BGRA2BGR)
                    out
                }
                else -> {
                    out.release()
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "channel conversion failed", e)
            out.release()
            null
        }
    }

    private fun previewFileFor(target: File): File =
        File(target.parentFile, target.nameWithoutExtension + "_preview.jpg")

    /**
     * Write a 2048 px JPEG next to [target] so the Finish screen can display a
     * DNG (BitmapFactory cannot decode DNG). Best-effort: a DNG is still valid if
     * preview generation fails.
     */
    fun writePreview(mat: Mat, target: File, maxDimension: Int = 2048): File? {
        var eight: Mat? = null
        var resized: Mat? = null
        return try {
            val source = if (mat.depth() == CvType.CV_16U) {
                Mat().also {
                    mat.convertTo(it, CvType.CV_8UC3, 1.0 / 257.0)
                    eight = it
                }
            } else {
                mat
            }
            val maxDim = maxOf(source.cols(), source.rows())
            val outputMat = if (maxDim > maxDimension) {
                val scale = maxDimension.toDouble() / maxDim
                Mat().also {
                    Imgproc.resize(
                        source, it,
                        org.opencv.core.Size(
                            (source.cols() * scale).toInt().coerceAtLeast(1).toDouble(),
                            (source.rows() * scale).toInt().coerceAtLeast(1).toDouble()
                        ),
                        0.0, 0.0, Imgproc.INTER_AREA
                    )
                    resized = it
                }
            } else {
                source
            }
            val preview = previewFileFor(target)
            val params = org.opencv.core.MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 90)
            val ok = try {
                Imgcodecs.imwrite(preview.absolutePath, outputMat, params)
            } finally {
                params.release()
            }
            if (ok) preview else null
        } catch (e: Exception) {
            Log.w(TAG, "preview write failed for ${target.name}", e)
            null
        } finally {
            resized?.release()
            eight?.release()
        }
    }

    fun write(
        mat: Mat,
        target: File,
        format: ImageOutputFormat,
        sourceRawPath: String? = null
    ): String? {
        target.parentFile?.mkdirs()
        return try {
            when (format) {
                ImageOutputFormat.DNG -> {
                    val error = RawDecoder.writeDng(
                        target.absolutePath, mat, sourceRawPath
                    )
                    if (error == null) {
                        // BitmapFactory cannot decode a DNG, and the Save/Finish screen
                        // looks for a sibling _preview.jpg. Without it a valid DNG render
                        // displays as "image failed to load".
                        writePreview(mat, target)
                    }
                    error
                }
                ImageOutputFormat.PNG -> {
                    val params = org.opencv.core.MatOfInt(
                        Imgcodecs.IMWRITE_PNG_COMPRESSION, 3
                    )
                    try {
                        if (Imgcodecs.imwrite(target.absolutePath, mat, params)) {
                            writePreview(mat, target)
                            null
                        } else {
                            "PNG write failed"
                        }
                    } finally {
                        params.release()
                    }
                }
                ImageOutputFormat.TIFF -> {
                    val params = org.opencv.core.MatOfInt(
                        Imgcodecs.IMWRITE_TIFF_COMPRESSION, 1
                    )
                    try {
                        if (Imgcodecs.imwrite(target.absolutePath, mat, params)) {
                            // 16-bit TIFF is not guaranteed to load via BitmapFactory,
                            // so the Finish screen also needs a display preview.
                            writePreview(mat, target)
                            null
                        } else {
                            "TIFF write failed"
                        }
                    } finally {
                        params.release()
                    }
                }
                ImageOutputFormat.JPEG -> {
                    val eightBit = if (mat.depth() == CvType.CV_16U) {
                        Mat().also { mat.convertTo(it, CvType.CV_8UC3, 255.0 / 65535.0) }
                    } else {
                        mat
                    }
                    try {
                        val params = org.opencv.core.MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 97)
                        try {
                            if (Imgcodecs.imwrite(target.absolutePath, eightBit, params)) {
                                // A previous DNG conversion may have left a sibling
                                // preview with the same base name; JPEG does not use one.
                                runCatching { previewFileFor(target).delete() }
                                null
                            } else "JPEG write failed"
                        } finally {
                            params.release()
                        }
                    } finally {
                        if (eightBit !== mat) eightBit.release()
                    }
                }
                ImageOutputFormat.AUTO -> "AUTO cannot be written directly"
            }
        } catch (e: Exception) {
            Log.w(TAG, "write failed for ${target.name}", e)
            e.message ?: e.javaClass.simpleName
        }
    }
}
