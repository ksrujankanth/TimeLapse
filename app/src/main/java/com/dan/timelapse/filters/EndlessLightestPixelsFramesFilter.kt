package com.dan.timelapse.filters

import com.dan.timelapse.images.ImageTools
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

class EndlessLightestPixelsFramesFilter(nextConsumer: FramesConsumer): FramesFilter(nextConsumer) {
    private val accumulator = Mat()
    private val tmp = Mat()

    override fun startFilter() {
        accumulator.release()
        tmp.release()
        super.startFilter()
    }

    override fun stopFilter() {
        accumulator.release()
        tmp.release()
        super.stopFilter()
    }

    override fun consume(index: Int, frame: Mat) {
        ImageTools.accumulateLightest(accumulator, frame)
        val outputFrame = Mat()
        accumulator.copyTo(outputFrame)
        next(index, outputFrame)
        outputFrame.release()
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        if (mask == null || mask.empty()) {
            consume(index, frame)
            return
        }
        if (accumulator.empty()) {
            accumulator.create(frame.size(), frame.type())
            accumulator.setTo(Scalar(0.0, 0.0, 0.0))
            frame.copyTo(accumulator, mask)
        } else {
            Core.max(accumulator, frame, tmp)
            tmp.copyTo(accumulator, mask)
        }
        val outputFrame = Mat()
        accumulator.copyTo(outputFrame)
        next(index, outputFrame)
        outputFrame.release()
    }

    override fun getWindowSize(): Int = 0

    fun reset() {
        if (!accumulator.empty()) {
            accumulator.release()
        }
        if (!tmp.empty()) tmp.release()
    }
}
