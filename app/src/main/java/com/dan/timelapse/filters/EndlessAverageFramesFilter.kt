package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

class EndlessAverageFramesFilter(nextConsumer: FramesConsumer) : FramesFilter(nextConsumer) {
    private val sum = Mat()
    private val outputFrame = Mat()
    private var frameCounter = 0

    private val maskedSum = Mat()
    private val maskedCount = Mat()

    override fun consume(index: Int, frame: Mat) {
        frameCounter++

        if (sum.empty()) {
            frame.convertTo(sum, CvType.CV_32SC3)
            next(index, frame)
            return
        }

        Core.add( sum, frame, sum, Mat(), CvType.CV_32SC3)
        sum.convertTo(outputFrame, CvType.CV_8UC3, 1.0 / frameCounter)
        next(index, outputFrame)
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        if (mask == null || mask.empty()) {
            consume(index, frame)
            return
        }
        if (maskedSum.empty()) {
            maskedSum.create(frame.size(), CvType.CV_32SC3)
            maskedSum.setTo(Scalar(0.0, 0.0, 0.0))
            maskedCount.create(frame.size(), CvType.CV_16UC1)
            maskedCount.setTo(Scalar(0.0))
        }
        Core.add(maskedSum, frame, maskedSum, mask, CvType.CV_32SC3)
        MaskedStackOps.addMaskCount(maskedCount, mask, true)
        MaskedStackOps.divideRgbByCount(maskedSum, maskedCount, outputFrame)
        next(index, outputFrame)
    }

    override fun stopFilter() {
        frameCounter = 0
        sum.release()
        maskedSum.release()
        maskedCount.release()
        outputFrame.release()
        super.stopFilter()
    }

    override fun getWindowSize(): Int = 0

    fun reset() {
        frameCounter = 0
        if (!sum.empty()) {
            sum.release()
        }
        if (!maskedSum.empty()) maskedSum.release()
        if (!maskedCount.empty()) maskedCount.release()
        if (!outputFrame.empty()) {
            outputFrame.release()
        }
    }
}
