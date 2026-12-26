package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar


abstract class SumFramesFilter(private val size: Int, nextConsumer: FramesConsumer)
    : MultiFramesFilter(size, true, nextConsumer) {
    private val sum = Mat()
    private val maskedSum = Mat()
    private val maskedCount = Mat()

    override fun reset() {
        super.reset()
        if (!sum.empty()) {
            sum.release()
        }
        if (!maskedSum.empty()) maskedSum.release()
        if (!maskedCount.empty()) maskedCount.release()
    }

    override fun stopFilter() {
        sum.release()
        maskedSum.release()
        maskedCount.release()
        super.stopFilter()
    }

    abstract fun consumeSum(index: Int, sum: Mat, frames: List<Mat>)

    /** Coverage-aware variant of [consumeSum]. */
    open fun consumeSumMasked(
        index: Int,
        sum: Mat,
        validCount: Mat,
        frames: List<Mat>,
        masks: List<Mat?>
    ) {
        consumeSum(index, sum, frames)
    }

    override fun consume(index: Int, removedFrame: Mat, frames: List<Mat>) {
        val newFrame = frames.last()

        if (sum.empty()) {
            newFrame.convertTo(sum, CvType.CV_16UC3)
        } else {
            Core.add( sum, newFrame, sum, Mat(), CvType.CV_16UC3)
        }

        if (!removedFrame.empty()) {
            Core.subtract( sum, removedFrame, sum, Mat(), CvType.CV_16UC3)
        }

        if (frames.size >= size) {
            consumeSum(index, sum, frames)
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
            maskedSum.create(newFrame.size(), CvType.CV_16UC3)
            maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
            maskedCount.create(newFrame.size(), CvType.CV_16UC1)
            maskedCount.setTo(Scalar(0.0))
        }
        MaskedStackOps.addMaskedFrame(maskedSum, newFrame, newMask, add = true)
        MaskedStackOps.addMaskCount(maskedCount, newMask, add = true)
        if (!removedFrame.empty()) {
            MaskedStackOps.addMaskedFrame(maskedSum, removedFrame, removedMask, add = false)
            MaskedStackOps.addMaskCount(maskedCount, removedMask, add = false)
        }
        if (frames.size >= size) {
            consumeSumMasked(index, maskedSum, maskedCount, frames, masks)
        }
    }
}
