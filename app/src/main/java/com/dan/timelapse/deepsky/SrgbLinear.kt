package com.dan.timelapse.deepsky

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import kotlin.math.pow

/**
 * sRGB -> linear light conversion for non-RAW sources.
 *
 * Camera RAW is decoded linearly by LibRaw (gamma = 1,1); JPEG and the app's
 * 8/16-bit TIFF-PNG inputs are display-encoded, so the star stack must undo the
 * sRGB transfer curve before it can average frames or subtract skyglow.
 */
object SrgbLinear {

    private val lut8: Mat by lazy { buildLut(256, 255.0) }
    private val lut16: Mat by lazy { buildLut(65536, 65535.0) }

    /** Returns CV_32FC3 linear [0,1]. The caller owns the result. */
    fun toLinear(src: Mat): Mat? {
        if (src.empty() || src.channels() != 3) return null
        val lut = when (src.depth()) {
            CvType.CV_8U -> lut8
            CvType.CV_16U -> lut16
            CvType.CV_32F -> return src.clone() // already linear by contract
            else -> return null
        }
        val dst = Mat()
        try {
            Core.LUT(src, lut, dst)
            if (dst.empty()) {
                dst.release()
                return null
            }
            return dst
        } catch (e: Exception) {
            dst.release()
            throw e
        }
    }

    /** True linear value for an sRGB-encoded [0,1] sample. */
    fun srgbToLinear(s: Double): Double {
        val v = s.coerceIn(0.0, 1.0)
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun buildLut(size: Int, maxValue: Double): Mat {
        val lut = Mat(size, 1, CvType.CV_32F)
        val data = FloatArray(size)
        for (i in 0 until size) {
            data[i] = srgbToLinear(i / maxValue).toFloat()
        }
        lut.put(0, 0, data)
        return lut
    }
}
