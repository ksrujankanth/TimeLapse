package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

/**
 * Coverage-aware stack helpers for expanded/fixed stabilization canvases.
 *
 * Masks are CV_8UC1, non-zero where a frame observed the pixel. Null masks mean
 * the whole frame is valid. These operations never let black margins dilute a
 * stack average/median/min/max at pixels only some frames observed.
 */
object MaskedStackOps {

    /** Below this per-pixel valid weight a pixel is treated as uncovered. */
    const val MIN_VALID_WEIGHT = 1e-6

    /**
     * Keep a weighted numerator/weight pair finite and non-negative. Tiny
     * subtraction residuals from float32 decay are zeroed so a bright object
     * leaving the window cannot leave a denominator above zero and produce
     * speckles or 0/0 artifacts.
     */
    fun sanitizeWeightedPair(sum: Mat, weight: Mat) {
        val tinyMask = Mat()
        try {
            Core.max(weight, Scalar(0.0), weight)
            Core.max(sum, Scalar(0.0, 0.0, 0.0), sum)
            Core.compare(weight, Scalar(MIN_VALID_WEIGHT), tinyMask, Core.CMP_LE)
            weight.setTo(Scalar(0.0), tinyMask)
            sum.setTo(Scalar(0.0, 0.0, 0.0), tinyMask)
        } finally {
            tinyMask.release()
        }
    }

    fun fullMask(width: Int, height: Int): Mat =
        Mat(height, width, CvType.CV_8UC1, Scalar(255.0))

    fun addMaskCount(count: Mat, mask: Mat?, add: Boolean) {
        if (mask == null || mask.empty()) {
            val ones = Mat(count.size(), CvType.CV_16UC1, Scalar(1.0))
            try {
                if (add) Core.add(count, ones, count) else Core.subtract(count, ones, count)
            } finally {
                ones.release()
            }
            return
        }
        val bin = Mat()
        try {
            mask.convertTo(bin, CvType.CV_16UC1, 1.0 / 255.0)
            if (add) Core.add(count, bin, count) else Core.subtract(count, bin, count)
        } finally {
            bin.release()
        }
    }

    fun addMaskedFrame(
        target: Mat,
        frame: Mat,
        mask: Mat?,
        add: Boolean,
        dtype: Int = CvType.CV_16UC3
    ) {
        if (mask == null || mask.empty()) {
            if (add) Core.add(target, frame, target, Mat(), dtype)
            else Core.subtract(target, frame, target, Mat(), dtype)
        } else {
            if (add) Core.add(target, frame, target, mask, dtype)
            else Core.subtract(target, frame, target, mask, dtype)
        }
    }

    /** Divide a CV_16UC3/CV_32FC3 sum by a 1-channel count, zero where count == 0. */
    fun divideRgbByCount(sum: Mat, count: Mat, output: Mat) {
        val countF = Mat()
        val countSafe = Mat()
        val zeroMask = Mat()
        val channels = ArrayList<Mat>()
        val outChannels = ArrayList<Mat>()
        val outF = Mat()
        try {
            count.convertTo(countF, CvType.CV_32FC1)
            Core.max(countF, Scalar(1.0), countSafe)
            Core.split(sum, channels)
            for (ch in channels) {
                val f = Mat()
                ch.convertTo(f, CvType.CV_32FC1)
                Core.divide(f, countSafe, f)
                outChannels.add(f)
                ch.release()
            }
            Core.merge(outChannels, outF)
            outF.convertTo(output, CvType.CV_8UC3)
            Core.compare(countF, Scalar(0.5), zeroMask, Core.CMP_LE)
            output.setTo(Scalar(0.0, 0.0, 0.0), zeroMask)
        } finally {
            zeroMask.release()
            outF.release()
            outChannels.forEach { it.release() }
            countSafe.release()
            countF.release()
        }
    }

    /**
     * Divide a weighted RGB sum by a 1-channel weight map, zero where the
     * valid weight is effectively zero. Unlike counts (1,2,...), a weighted
     * denominator can legitimately be below 1, so the floor is epsilon.
     */
    fun divideRgbByWeight(sum: Mat, weight: Mat, output: Mat) {
        val minWeight = MIN_VALID_WEIGHT
        val weightF = Mat()
        val weightSafe = Mat()
        val zeroMask = Mat()
        val channels = ArrayList<Mat>()
        val outChannels = ArrayList<Mat>()
        val outF = Mat()
        try {
            weight.convertTo(weightF, CvType.CV_32FC1)
            Core.max(weightF, Scalar(minWeight), weightSafe)
            Core.split(sum, channels)
            for (ch in channels) {
                val f = Mat()
                ch.convertTo(f, CvType.CV_32FC1)
                Core.divide(f, weightSafe, f)
                outChannels.add(f)
                ch.release()
            }
            Core.merge(outChannels, outF)
            outF.convertTo(output, CvType.CV_8UC3)
            Core.compare(weightF, Scalar(minWeight), zeroMask, Core.CMP_LE)
            output.setTo(Scalar(0.0, 0.0, 0.0), zeroMask)
        } finally {
            zeroMask.release()
            outChannels.forEach { it.release() }
            outF.release()
            weightSafe.release()
            weightF.release()
        }
    }

    /** Coverage-aware mean and optional valid count for a window. */
    fun maskedAverage(
        frames: List<Mat>,
        masks: List<Mat?>,
        output: Mat,
        countOut: Mat? = null
    ) {
        val first = frames.firstOrNull() ?: return
        val sum = Mat.zeros(first.size(), CvType.CV_16UC3)
        val count = Mat.zeros(first.size(), CvType.CV_16UC1)
        var full: Mat? = null
        try {
            for (i in frames.indices) {
                var mask = masks.getOrNull(i)
                if (mask == null) {
                    if (full == null) full = fullMask(first.cols(), first.rows())
                    mask = full
                }
                Core.add(sum, frames[i], sum, mask, CvType.CV_16UC3)
                addMaskCount(count, mask, true)
            }
            divideRgbByCount(sum, count, output)
            if (countOut != null) count.copyTo(countOut)
        } finally {
            full?.release()
            count.release()
            sum.release()
        }
    }

    /** Per-pixel min or max across frames, ignoring invalid mask pixels. */
    fun mergeExtremeMasked(
        frames: List<Mat>,
        masks: List<Mat?>,
        takeMax: Boolean,
        output: Mat
    ) {
        val first = frames.firstOrNull() ?: return
        if (output.empty() || output.size() != first.size() || output.type() != first.type()) {
            output.create(first.size(), first.type())
        }
        output.setTo(Scalar(0.0, 0.0, 0.0))
        val covered = Mat.zeros(first.size(), CvType.CV_8UC1)
        val full = fullMask(first.cols(), first.rows())
        val tmp = Mat()
        val invCovered = Mat()
        val firstForPixel = Mat()
        val both = Mat()
        try {
            for (i in frames.indices) {
                val mask = masks.getOrNull(i) ?: full
                Core.bitwise_not(covered, invCovered)
                Core.bitwise_and(mask, invCovered, firstForPixel)
                frames[i].copyTo(output, firstForPixel)
                Core.bitwise_and(mask, covered, both)
                if (takeMax) Core.max(output, frames[i], tmp)
                else Core.min(output, frames[i], tmp)
                tmp.copyTo(output, both)
                Core.bitwise_or(covered, mask, covered)
            }
        } finally {
            both.release()
            firstForPixel.release()
            invCovered.release()
            tmp.release()
            full.release()
            covered.release()
        }
    }

    /** Mask-aware saturated 8-bit sum across a window. */
    fun addMaskedFrames(frames: List<Mat>, masks: List<Mat?>, output: Mat) {
        val first = frames.firstOrNull() ?: return
        if (output.empty() || output.size() != first.size() || output.type() != first.type()) {
            output.create(first.size(), first.type())
        }
        output.setTo(Scalar(0.0, 0.0, 0.0))
        val masked = Mat()
        try {
            for (i in frames.indices) {
                val mask = masks.getOrNull(i)
                if (mask == null) {
                    Core.add(output, frames[i], output)
                } else {
                    masked.create(frames[i].size(), frames[i].type())
                    masked.setTo(Scalar(0.0, 0.0, 0.0))
                    frames[i].copyTo(masked, mask)
                    Core.add(output, masked, output)
                }
            }
        } finally {
            masked.release()
        }
    }
}
