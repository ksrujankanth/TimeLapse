package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

/**
 * Motion Blur (endless): exponentially decaying infinite-history average.
 *
 * Unlike the old endless weighted average, which kept a flat tail of every past
 * frame (permanent haze), this keeps one decaying numerator and a scalar weight
 * sum, both O(1):
 *
 *     weightedSum = r * weightedSum + newFrame
 *     weightSum   = r * weightSum + 1
 *     output      = weightedSum / weightSum
 *
 * Blend weight 0 gives r = 1, which is the running average (Endless Average);
 * weight 100 gives r = 0, which is the newest frame. Older motion fades
 * geometrically. The masked path carries the same recurrence per pixel with a
 * weight map so invalid coverage neither adds weight nor dilutes valid pixels.
 */
class EndlessAverageWeightedForLastFramesFilter(
    private val biasPercent: Int = 50,
    nextConsumer: FramesConsumer
) : FramesFilter(nextConsumer) {
    private val decay = MotionBlurWeights.decayFactor(biasPercent)

    private val weightedSum = Mat()
    private var weightNorm = 0.0
    private val outputFrame = Mat()

    private var maskedMode = false
    private val maskedSum = Mat()
    private val maskedWeight = Mat()
    private val maskScratch = Mat()

    override fun consume(index: Int, frame: Mat) {
        consume(index, frame, null)
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        val hasMask = mask != null && !mask.empty()
        if (hasMask && !maskedMode) switchToMaskedMode()

        if (maskedMode) {
            consumeMasked(index, frame, if (hasMask) mask else null)
            return
        }

        if (weightedSum.empty()) {
            frame.convertTo(weightedSum, CvType.CV_32FC3)
            weightNorm = 1.0
            next(index, frame)
            return
        }
        if (decay == 0.0) {
            frame.convertTo(weightedSum, CvType.CV_32FC3)
            weightNorm = 1.0
        } else {
            Core.addWeighted(
                weightedSum, decay, frame, 1.0, 0.0,
                weightedSum, CvType.CV_32FC3
            )
            weightNorm = decay * weightNorm + 1.0
        }
        Core.max(weightedSum, Scalar(0.0, 0.0, 0.0), weightedSum)
        if (weightNorm > MaskedStackOps.MIN_VALID_WEIGHT) {
            weightedSum.convertTo(outputFrame, CvType.CV_8UC3, 1.0 / weightNorm)
        } else {
            outputFrame.create(weightedSum.size(), CvType.CV_8UC3)
            outputFrame.setTo(Scalar(0.0, 0.0, 0.0))
        }
        next(index, outputFrame)
    }

    /**
     * Carry the already-accumulated history into the coverage-aware path. Prior
     * unmasked frames were valid everywhere, so every pixel starts with the same
     * accumulated weight.
     */
    private fun switchToMaskedMode() {
        if (!weightedSum.empty()) {
            if (!maskedSum.empty()) maskedSum.release()
            if (!maskedWeight.empty()) maskedWeight.release()
            weightedSum.copyTo(maskedSum)
            maskedWeight.create(weightedSum.size(), CvType.CV_32FC1)
            maskedWeight.setTo(Scalar(weightNorm))
            weightedSum.release()
        }
        maskedMode = true
    }

    private fun consumeMasked(index: Int, frame: Mat, mask: Mat?) {
        if (maskedSum.empty()) {
            maskedSum.create(frame.size(), CvType.CV_32FC3)
            maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
            maskedWeight.create(frame.size(), CvType.CV_32FC1)
            maskedWeight.setTo(Scalar(0.0))
        } else if (decay != 1.0) {
            // Scalar on a 3-channel Mat is per-channel: set all three.
            Core.multiply(maskedSum, Scalar(decay, decay, decay), maskedSum)
            Core.multiply(maskedWeight, Scalar(decay), maskedWeight)
        }
        MaskedStackOps.addMaskedFrame(
            maskedSum, frame, mask, add = true, dtype = CvType.CV_32FC3
        )
        addMaskWeight(maskedWeight, mask, 1.0)
        MaskedStackOps.sanitizeWeightedPair(maskedSum, maskedWeight)
        MaskedStackOps.divideRgbByWeight(maskedSum, maskedWeight, outputFrame)
        next(index, outputFrame)
    }

    private fun addMaskWeight(target: Mat, mask: Mat?, weight: Double) {
        if (mask == null || mask.empty()) {
            Core.add(target, Scalar(weight), target)
        } else {
            mask.convertTo(maskScratch, CvType.CV_32FC1, weight / 255.0)
            Core.add(target, maskScratch, target)
        }
    }

    private fun releaseAccumulators() {
        if (!weightedSum.empty()) weightedSum.release()
        if (!outputFrame.empty()) outputFrame.release()
        if (!maskedSum.empty()) maskedSum.release()
        if (!maskedWeight.empty()) maskedWeight.release()
        if (!maskScratch.empty()) maskScratch.release()
        weightNorm = 0.0
        maskedMode = false
    }

    override fun stopFilter() {
        releaseAccumulators()
        super.stopFilter()
    }

    override fun getWindowSize(): Int = 0

    fun reset() {
        releaseAccumulators()
    }
}
