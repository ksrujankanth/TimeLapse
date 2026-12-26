package com.dan.timelapse.deepsky

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * OpenCV stages for the multi-run mosaic: distance-transform feathering and robust
 * overlap statistics. The geometry and gain/offset policy live in [StarMosaicMath]
 * so they stay unit-testable on the JVM.
 */
object StarMosaicStages {

    data class SkyStats(
        val medians: DoubleArray,
        val mads: DoubleArray,
        val samples: Int
    )

    /**
     * Distance-transform feather weights for a warped coverage mask.
     *
     * The mask is padded by one zero pixel before [Imgproc.distanceTransform] so
     * even a full-frame run has a defined edge distance. Weights ramp with a
     * smoothstep over [featherPx], are floored at [StarMosaicMath.MIN_FEATHER_WEIGHT]
     * inside the mask, and are exactly 0 outside it.
     */
    fun blendWeights(mask: Mat, featherPx: Double): Mat {
        require(!mask.empty() && mask.channels() == 1) { "mask must be single-channel" }
        val binary = Mat()
        val padded = Mat()
        val distPadded = Mat()
        val dist = Mat()
        val weights = Mat()
        try {
            if (mask.depth() == CvType.CV_8U) {
                Core.compare(mask, Scalar(0.0), binary, Core.CMP_GT)
            } else {
                val as8 = Mat()
                try {
                    mask.convertTo(as8, CvType.CV_8U, 255.0)
                    Core.compare(as8, Scalar(0.0), binary, Core.CMP_GT)
                } finally {
                    as8.release()
                }
            }
            // Ensure the mask is 0/255 8-bit for distanceTransform and mask multiply.
            Imgproc.threshold(binary, binary, 0.0, 255.0, Imgproc.THRESH_BINARY)
            Core.copyMakeBorder(
                binary, padded, 1, 1, 1, 1, Core.BORDER_CONSTANT, Scalar(0.0)
            )
            Imgproc.distanceTransform(padded, distPadded, Imgproc.DIST_L2, 5)
            val inner = Mat(distPadded, Rect(1, 1, binary.cols(), binary.rows()))
            inner.copyTo(dist)
            inner.release()

            val band = featherPx.coerceAtLeast(1.0)
            val raw = Mat()
            val sq = Mat()
            val other = Mat()
            try {
                // Distance 1 is the outermost covered pixel; 0 is outside.
                Core.subtract(dist, Scalar(1.0), raw)
                Core.max(raw, Scalar(0.0), raw)
                Core.multiply(raw, Scalar(1.0 / band), raw)
                Core.min(raw, Scalar(1.0), raw)
                // Smoothstep: 3t^2 - 2t^3.
                Core.multiply(raw, raw, sq)
                Core.multiply(raw, Scalar(-2.0), other)
                Core.add(other, Scalar(3.0), other)
                Core.multiply(sq, other, raw)
                Core.max(raw, Scalar(StarMosaicMath.MIN_FEATHER_WEIGHT), raw)
                val maskF = Mat()
                try {
                    binary.convertTo(maskF, CvType.CV_32F, 1.0 / 255.0)
                    Core.multiply(raw, maskF, weights)
                } finally {
                    maskF.release()
                }
            } finally {
                other.release()
                sq.release()
                raw.release()
            }
            return weights
        } finally {
            dist.release()
            distPadded.release()
            padded.release()
            binary.release()
        }
    }

    /**
     * Robust per-channel median/MAD over the pixels selected by [mask].
     * A single-channel CV_32FC3 image is expected. Sampling is strided so even a
     * full-res proxy cannot make the statistics slow.
     */
    fun skyStats(image: Mat, mask: Mat, maxSamples: Int = 20_000): SkyStats? {
        if (image.empty() || image.type() != CvType.CV_32FC3) return null
        if (mask.empty() || mask.rows() != image.rows() || mask.cols() != image.cols()) {
            return null
        }
        val locs = Mat()
        try {
            val mask8 = if (mask.depth() == CvType.CV_8U && mask.channels() == 1) {
                mask
            } else {
                val converted = Mat()
                try {
                    mask.convertTo(converted, CvType.CV_8U)
                    converted.clone()
                } finally {
                    converted.release()
                }
            }
            try {
                Core.findNonZero(mask8, locs)
            } finally {
                if (mask8 !== mask) mask8.release()
            }
            if (locs.empty()) return null
            val n = locs.rows()
            val stride = max(1, ceil(n.toDouble() / maxSamples.coerceAtLeast(8)).toInt())
            val values = Array(3) { ArrayList<Double>((n + stride - 1) / stride) }
            var i = 0
            while (i < n) {
                val p = locs.get(i, 0)
                val x = p[0].toInt().coerceIn(0, image.cols() - 1)
                val y = p[1].toInt().coerceIn(0, image.rows() - 1)
                val px = image.get(y, x)
                if (px[0].isFinite() && px[1].isFinite() && px[2].isFinite()) {
                    values[0].add(px[0])
                    values[1].add(px[1])
                    values[2].add(px[2])
                }
                i += stride
            }
            val samples = values[0].size
            if (samples < 8) return null
            val medians = DoubleArray(3)
            val mads = DoubleArray(3)
            val dev = DoubleArray(samples)
            for (c in 0 until 3) {
                val raw = values[c].toDoubleArray()
                raw.sort()
                val med = medianSorted(raw)
                medians[c] = med
                for (k in 0 until samples) dev[k] = abs(raw[k] - med)
                dev.sort()
                mads[c] = medianSorted(dev)
            }
            return SkyStats(medians, mads, samples)
        } finally {
            locs.release()
        }
    }

    private fun medianSorted(sorted: DoubleArray): Double {
        val n = sorted.size
        if (n == 0) return 0.0
        val mid = n / 2
        return if (n % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }

    fun applyGainsOffsets(stack: Mat, gains: DoubleArray, offsets: DoubleArray) {
        require(gains.size == 3 && offsets.size == 3)
        Core.multiply(stack, Scalar(gains[0], gains[1], gains[2]), stack)
        Core.add(stack, Scalar(offsets[0], offsets[1], offsets[2]), stack)
        Core.max(stack, Scalar(0.0, 0.0, 0.0), stack)
    }

    /**
     * Threshold a warped coverage mask to a binary 0/255 8-bit image. Nearest
     * warping usually preserves 0/255, but interpolation can introduce fringes.
     */
    fun binaryMask(mask: Mat): Mat {
        val out = Mat()
        Core.compare(mask, Scalar(0.0), out, Core.CMP_GT)
        return out
    }
}
