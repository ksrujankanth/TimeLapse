package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

/**
 * Motion Blur (windowed): exponentially decaying weighted average toward the
 * newest frame.
 *
 * With decay r, the newest frame has weight 1, the next r, then r^2 ... and the
 * result is normalized by `(1 - r^N) / (1 - r)`. The sliding update is O(1):
 *
 *     weightedSum = r * weightedSum + newFrame - r^N * removedFrame
 *
 * Blend weight 0 gives r = 1, which is exactly a plain average; weight 100
 * gives r = 0, which keeps only the newest frame. All cover masks are honored:
 * invalid pixels neither enter the numerator nor the denominator.
 */
class AverageWeightedForLastFramesFilter(
    size: Int,
    biasPercent: Int = 50,
    nextConsumer: FramesConsumer
) : MultiFramesFilter(size, true, nextConsumer) {
    private val windowSize = size.coerceAtLeast(1)
    private val decay = MotionBlurWeights.decayFactor(biasPercent)
    /** r^N: the weight a frame has left after it is pushed out of the window. */
    private val tailWeight = MotionBlurWeights.weightForAge(decay, windowSize)
    private val invWeightSum =
        1.0 / MotionBlurWeights.finiteWeightSum(decay, windowSize)
            .coerceAtLeast(MaskedStackOps.MIN_VALID_WEIGHT)

    private val weightedSum = Mat()
    private val outputFrame = Mat()

    // Masked path: numerator and per-pixel valid weight, both decayed by r.
    private val maskedSum = Mat()
    private val maskedWeight = Mat()
    private val scaledScratch = Mat()
    private val maskScratch = Mat()

    override fun consume(index: Int, removedFrame: Mat, frames: List<Mat>) {
        val newFrame = frames.last()
        if (weightedSum.empty()) {
            // First frame of a run, or returning from the masked path.
            releaseMaskedState()
            seedUnmasked(frames)
        } else {
            // Keep the two paths exclusive; a transition re-seeds from frames.
            releaseMaskedState()
            Core.addWeighted(
                weightedSum, decay, newFrame, 1.0, 0.0,
                weightedSum, CvType.CV_32FC3
            )
            if (!removedFrame.empty() && tailWeight > 0.0) {
                Core.addWeighted(
                    weightedSum, 1.0, removedFrame, -tailWeight, 0.0,
                    weightedSum, CvType.CV_32FC3
                )
            }
        }

        if (frames.size >= windowSize) {
            // Clamp float32 subtraction drift; convertTo would also saturate
            // negatives, but keeping the accumulator clean prevents error
            // persistence when r is near 1.
            Core.max(weightedSum, Scalar(0.0, 0.0, 0.0), weightedSum)
            weightedSum.convertTo(outputFrame, CvType.CV_8UC3, invWeightSum)
            next(index, outputFrame)
        }
    }

    override fun consumeMasked(
        index: Int,
        removedFrame: Mat,
        removedMask: Mat?,
        frames: List<Mat>,
        masks: List<Mat?>
    ) {
        val newFrame = frames.last()
        val newMask = masks.last()
        if (maskedSum.empty()) {
            // First frame, or entering the masked path mid-window.
            if (!weightedSum.empty()) weightedSum.release()
            seedMasked(frames, masks)
        } else {
            if (!weightedSum.empty()) weightedSum.release()
            if (decay != 1.0) {
                // Scalar on a 3-channel Mat is per-channel: set all three.
                Core.multiply(maskedSum, Scalar(decay, decay, decay), maskedSum)
                Core.multiply(maskedWeight, Scalar(decay), maskedWeight)
            }
            MaskedStackOps.addMaskedFrame(
                maskedSum, newFrame, newMask, add = true, dtype = CvType.CV_32FC3
            )
            addMaskWeight(maskedWeight, newMask, 1.0, add = true)
            if (!removedFrame.empty() && tailWeight > 0.0) {
                if (removedMask == null || removedMask.empty()) {
                    Core.addWeighted(
                        maskedSum, 1.0, removedFrame, -tailWeight, 0.0,
                        maskedSum, CvType.CV_32FC3
                    )
                } else {
                    removedFrame.convertTo(scaledScratch, CvType.CV_32FC3, tailWeight)
                    MaskedStackOps.addMaskedFrame(
                        maskedSum, scaledScratch, removedMask,
                        add = false, dtype = CvType.CV_32FC3
                    )
                }
                addMaskWeight(maskedWeight, removedMask, tailWeight, add = false)
            }
        }

        if (frames.size >= windowSize) {
            MaskedStackOps.sanitizeWeightedPair(maskedSum, maskedWeight)
            MaskedStackOps.divideRgbByWeight(maskedSum, maskedWeight, outputFrame)
            next(index, outputFrame)
        }
    }

    private fun seedUnmasked(frames: List<Mat>) {
        if (frames.isEmpty()) return
        val first = frames[0]
        if (frames.size == 1) {
            first.convertTo(weightedSum, CvType.CV_32FC3)
            return
        }
        weightedSum.create(first.size(), CvType.CV_32FC3)
        weightedSum.setTo(Scalar(0.0, 0.0, 0.0))
        for (i in frames.indices) {
            val age = frames.size - 1 - i
            val weight = MotionBlurWeights.weightForAge(decay, age)
            if (weight <= 0.0) continue
            Core.addWeighted(
                weightedSum, 1.0, frames[i], weight, 0.0,
                weightedSum, CvType.CV_32FC3
            )
        }
    }

    private fun seedMasked(frames: List<Mat>, masks: List<Mat?>) {
        if (frames.isEmpty()) return
        maskedSum.create(frames[0].size(), CvType.CV_32FC3)
        maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
        maskedWeight.create(frames[0].size(), CvType.CV_32FC1)
        maskedWeight.setTo(Scalar(0.0))
        for (i in frames.indices) {
            val age = frames.size - 1 - i
            val weight = MotionBlurWeights.weightForAge(decay, age)
            if (weight <= 0.0) continue
            val mask = masks.getOrNull(i)
            if (mask == null || mask.empty()) {
                Core.addWeighted(
                    maskedSum, 1.0, frames[i], weight, 0.0,
                    maskedSum, CvType.CV_32FC3
                )
            } else {
                frames[i].convertTo(scaledScratch, CvType.CV_32FC3, weight)
                MaskedStackOps.addMaskedFrame(
                    maskedSum, scaledScratch, mask,
                    add = true, dtype = CvType.CV_32FC3
                )
            }
            addMaskWeight(maskedWeight, mask, weight, add = true)
        }
    }

    private fun addMaskWeight(target: Mat, mask: Mat?, weight: Double, add: Boolean) {
        if (weight == 0.0) return
        val signed = if (add) weight else -weight
        if (mask == null || mask.empty()) {
            Core.add(target, Scalar(signed), target)
        } else {
            mask.convertTo(maskScratch, CvType.CV_32FC1, signed / 255.0)
            Core.add(target, maskScratch, target)
        }
    }

    private fun releaseMaskedState() {
        if (!maskedSum.empty()) maskedSum.release()
        if (!maskedWeight.empty()) maskedWeight.release()
        if (!scaledScratch.empty()) scaledScratch.release()
        if (!maskScratch.empty()) maskScratch.release()
    }

    private fun releaseAccumulators() {
        if (!weightedSum.empty()) weightedSum.release()
        if (!outputFrame.empty()) outputFrame.release()
        releaseMaskedState()
    }

    override fun reset() {
        super.reset()
        releaseAccumulators()
    }

    override fun stopFilter() {
        releaseAccumulators()
        super.stopFilter()
    }
}
