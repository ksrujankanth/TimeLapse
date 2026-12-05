package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat


class AverageWeightedForLightFramesFilter(
    private val size: Int,
    private val biasPercent: Int = 50,
    nextConsumer: FramesConsumer
) : MultiFramesFilter(size, true, nextConsumer) {

    /** bias 0 -> power 1 (linear), 50 -> 6 (historical), 100 -> 11 (strong). */
    private val powerExponent = 1.0 + 10.0 * biasPercent.coerceIn(0, 100) / 100.0

    private val power = Mat()
    private val sumWeighted = Mat()
    private val outputFrame = Mat()

    override fun stopFilter() {
        sumWeighted.release()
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
}