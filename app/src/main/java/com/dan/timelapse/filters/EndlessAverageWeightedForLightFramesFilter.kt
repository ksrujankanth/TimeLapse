package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat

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

    override fun stopFilter() {
        sumWeighted.release()
        power.release()
        outputFrame.release()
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

    fun reset() {
        size = 0
        if (!sumWeighted.empty()) sumWeighted.release()
        if (!power.empty()) power.release()
        if (!outputFrame.empty()) outputFrame.release()
    }

    override fun getWindowSize(): Int = 0
}