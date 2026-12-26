package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

class EndlessAverageWeightedForLightFramesFilter(
    private val biasPercent: Int = 50,
    nextConsumer: FramesConsumer
): FramesFilter(nextConsumer) {

    /** bias 0 -> power 1 (linear), 50 -> 6 (historical), 100 -> 11 (strong). */
    private val powerExponent = 1.0 + 10.0 * biasPercent.coerceIn(0, 100) / 100.0

    private val power = Mat()
    private val sumWeighted = Mat()
    private val outputFrame = Mat()
    private var size = 0

    private val maskedSum = Mat()
    private val maskedCount = Mat()

    override fun stopFilter() {
        sumWeighted.release()
        power.release()
        outputFrame.release()
        maskedSum.release()
        maskedCount.release()
        size = 0
        super.stopFilter()
    }

    override fun consume(index: Int, frame: Mat) {
        size++

        frame.convertTo(power, CvType.CV_64FC3)
        Core.pow(power, powerExponent, power)

        if (sumWeighted.empty()) {
            sumWeighted.create(power.size(), power.type())
            power.copyTo(sumWeighted)
            next(index, frame)
            return
        }

        Core.add( sumWeighted, power, sumWeighted)
        sumWeighted.convertTo(power, sumWeighted.type(), 1.0 / size)
        Core.pow(power, 1.0 / powerExponent, power)
        power.convertTo(outputFrame, CvType.CV_8UC3)
        next(index, outputFrame)
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        if (mask == null || mask.empty()) {
            consume(index, frame)
            return
        }
        if (maskedSum.empty()) {
            maskedSum.create(frame.size(), CvType.CV_64FC3)
            maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
            maskedCount.create(frame.size(), CvType.CV_16UC1)
            maskedCount.setTo(Scalar(0.0))
        }
        frame.convertTo(power, CvType.CV_64FC3)
        Core.pow(power, powerExponent, power)
        Core.add(maskedSum, power, maskedSum, mask)
        MaskedStackOps.addMaskCount(maskedCount, mask, true)
        divideAndRoot(maskedSum, maskedCount, outputFrame)
        next(index, outputFrame)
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

    fun reset() {
        size = 0
        if (!sumWeighted.empty()) sumWeighted.release()
        if (!maskedSum.empty()) maskedSum.release()
        if (!maskedCount.empty()) maskedCount.release()
        if (!power.empty()) power.release()
        if (!outputFrame.empty()) outputFrame.release()
    }

    override fun getWindowSize(): Int = 0
}
