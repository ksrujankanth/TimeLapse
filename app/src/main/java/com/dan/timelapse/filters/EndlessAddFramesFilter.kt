package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

class EndlessAddFramesFilter(nextConsumer: FramesConsumer) : FramesFilter(nextConsumer) {
    private val sum = Mat()
    private val masked = Mat()

    override fun consume(index: Int, frame: Mat) {
        if (sum.empty()) {
            sum.create(frame.size(), frame.type())
            frame.copyTo(sum)
        } else {
            Core.add(sum, frame, sum)
        }

        next(index, sum)
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        if (mask == null || mask.empty()) {
            consume(index, frame)
            return
        }
        if (sum.empty()) {
            sum.create(frame.size(), frame.type())
            sum.setTo(Scalar(0.0, 0.0, 0.0))
        }
        masked.create(frame.size(), frame.type())
        masked.setTo(Scalar(0.0, 0.0, 0.0))
        frame.copyTo(masked, mask)
        Core.add(sum, masked, sum)
        next(index, sum)
    }

    override fun stopFilter() {
        sum.release()
        masked.release()
        super.stopFilter()
    }

    override fun getWindowSize(): Int = 0

    fun reset() {
        if (!sum.empty()) {
            sum.release()
        }
        if (!masked.empty()) masked.release()
    }
}
