package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar


class AverageWeightedForLightFramesFilter(
    private val size: Int,
    private val biasPercent: Int = 50,
    nextConsumer: FramesConsumer
) : MultiFramesFilter(size, true, nextConsumer) {

    /** bias 0 -> power 1 (linear), 50 -> 6 (historical), 100 -> 11 (strong). */
    private val powerExponent = 1.0 + 10.0 * biasPercent.coerceIn(0, 100) / 100.0

    private val power = Mat()
    private val sumWeighted = Mat()
    private val maskedSum = Mat()
    private val maskedCount = Mat()
    private val outputFrame = Mat()

    override fun stopFilter() {
        sumWeighted.release()
        maskedSum.release()
        maskedCount.release()
        power.release()
        outputFrame.release()
        super.stopFilter()
    }

    override fun consume(index: Int, removedFrame: Mat, frames: List<Mat>) {
        frames.last().convertTo(power, CvType.CV_64FC3)
        Core.pow(power, powerExponent, power)

        if (sumWeighted.empty()) {
            sumWeighted.create(power.size(), power.type())
            power.copyTo(sumWeighted)
        } else {
            Core.add( sumWeighted, power, sumWeighted)
        }

        if (!removedFrame.empty()) {
            removedFrame.convertTo(power, CvType.CV_64FC3)
            Core.pow(power, powerExponent, power)
            Core.subtract( sumWeighted, power, sumWeighted)
        }

        if (frames.size >= size) {
            sumWeighted.convertTo(power, sumWeighted.type(), 1.0 / frames.size)
            Core.pow(power, 1.0 / powerExponent, power)
            power.convertTo(outputFrame, CvType.CV_8UC3)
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
            maskedSum.create(newFrame.size(), CvType.CV_64FC3)
            maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
            maskedCount.create(newFrame.size(), CvType.CV_16UC1)
            maskedCount.setTo(Scalar(0.0))
        }
        addPower(newFrame, newMask, add = true)
        MaskedStackOps.addMaskCount(maskedCount, newMask, add = true)
        if (!removedFrame.empty()) {
            addPower(removedFrame, removedMask, add = false)
            MaskedStackOps.addMaskCount(maskedCount, removedMask, add = false)
        }
        if (frames.size >= size) {
            divideAndRoot(maskedSum, maskedCount, outputFrame)
            next(index, outputFrame)
        }
    }

    private fun addPower(frame: Mat, mask: Mat?, add: Boolean) {
        frame.convertTo(power, CvType.CV_64FC3)
        Core.pow(power, powerExponent, power)
        if (mask == null || mask.empty()) {
            if (add) Core.add(maskedSum, power, maskedSum)
            else Core.subtract(maskedSum, power, maskedSum)
        } else {
            if (add) Core.add(maskedSum, power, maskedSum, mask)
            else Core.subtract(maskedSum, power, maskedSum, mask)
        }
    }

    private fun divideAndRoot(sum: Mat, count: Mat, output: Mat) {
        val countF = Mat()
        val countSafe = Mat()
        val zeroMask = Mat()
        try {
            count.convertTo(countF, CvType.CV_32FC1)
            Core.max(countF, Scalar(1.0), countSafe)
            val channels = ArrayList<Mat>()
            val outChannels = ArrayList<Mat>()
            Core.split(sum, channels)
            for (ch in channels) {
                val f = Mat()
                ch.convertTo(f, CvType.CV_32FC1)
                Core.divide(f, countSafe, f)
                Core.pow(f, 1.0 / powerExponent, f)
                outChannels.add(f)
                ch.release()
            }
            val outF = Mat()
            try {
                Core.merge(outChannels, outF)
                outF.convertTo(output, CvType.CV_8UC3)
                Core.compare(countF, Scalar(0.5), zeroMask, Core.CMP_LE)
                output.setTo(Scalar(0.0, 0.0, 0.0), zeroMask)
            } finally {
                outF.release()
                outChannels.forEach { it.release() }
            }
        } finally {
            zeroMask.release()
            countSafe.release()
            countF.release()
        }
    }
}
