package com.dan.timelapse.output

import android.util.Log
import com.dan.timelapse.raw.RawDecoder
import java.io.File
import org.opencv.core.Mat
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc

/**
 * Writes one rendered frame to a file with the Finish screen's image-format rules.
 *
 * Channel-order invariant (F-A1): the render pipeline is RGB end-to-end
 * (BitmapFactory / Utils.matToBitmap convention), while the DNG writer and
 * Imgcodecs both read BGR. PNG/TIFF/DNG therefore convert once here; JPEG keeps
 * RGB because it goes through Bitmap.compress. A gray ramp cannot detect a swap —
 * pin it with a pure-red fixture.
 */
object StillFrameWriter {

    private const val TAG = "StillFrameWriter"

    /** JPEG quality for exported frames. High by design; the batch is not a preview. */
    const val JPEG_QUALITY = 95

    fun write(
        target: File,
        rgb: Mat,
        format: ImageOutputFormat,
        rawMetadataSource: String? = null
    ): Boolean {
        return try {
            when (format) {
                ImageOutputFormat.DNG -> {
                    val bgr = toBgr(rgb)
                    try {
                        val error = RawDecoder.writeDng(target.absolutePath, bgr, rawMetadataSource)
                        if (error != null) Log.e(TAG, "DNG write failed: $error")
                        error == null && target.exists() && target.length() > 0L
                    } finally {
                        if (bgr !== rgb) bgr.release()
                    }
                }
                ImageOutputFormat.PNG -> {
                    val bgr = toBgr(rgb)
                    val params = org.opencv.core.MatOfInt(Imgcodecs.IMWRITE_PNG_COMPRESSION, 3)
                    try {
                        Imgcodecs.imwrite(target.absolutePath, bgr, params)
                    } finally {
                        params.release()
                        if (bgr !== rgb) bgr.release()
                    }
                }
                ImageOutputFormat.TIFF -> {
                    val bgr = toBgr(rgb)
                    val params = org.opencv.core.MatOfInt(Imgcodecs.IMWRITE_TIFF_COMPRESSION, 1)
                    try {
                        Imgcodecs.imwrite(target.absolutePath, bgr, params)
                    } finally {
                        params.release()
                        if (bgr !== rgb) bgr.release()
                    }
                }
                ImageOutputFormat.JPEG, ImageOutputFormat.AUTO -> {
                    val bmp = android.graphics.Bitmap.createBitmap(
                        rgb.cols(), rgb.rows(), android.graphics.Bitmap.Config.ARGB_8888
                    )
                    try {
                        org.opencv.android.Utils.matToBitmap(rgb, bmp)
                        File(target.absolutePath).outputStream().use { out ->
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                        }
                        target.exists() && target.length() > 0L
                    } finally {
                        bmp.recycle()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Frame write failed for ${target.name}", e)
            false
        }
    }

    private fun toBgr(rgb: Mat): Mat {
        if (rgb.channels() != 3) return rgb
        val bgr = Mat()
        Imgproc.cvtColor(rgb, bgr, Imgproc.COLOR_RGB2BGR)
        return bgr
    }
}
