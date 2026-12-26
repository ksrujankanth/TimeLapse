package com.dan.timelapse.filters

import com.dan.timelapse.images.ImageTools
import org.opencv.core.Mat

class DarkestPixelsFramesFilter(val size: Int, nextConsumer: FramesConsumer)
    : MultiFramesFilter(size, false, nextConsumer) {

    private val outputFrame = Mat()

    override fun stopFilter() {
        outputFrame.release()
        super.stopFilter()
    }

    override fun consume(index: Int, removedFrame: Mat, frames: List<Mat>) {
        ImageTools.mergeDarkestPixels(frames, outputFrame)
        next(index, outputFrame)
    }

    override fun consumeMasked(
        index: Int,
        removedFrame: Mat,
        removedMask: Mat?,
        frames: List<Mat>,
        masks: List<Mat?>
    ) {
        MaskedStackOps.mergeExtremeMasked(frames, masks, takeMax = false, output = outputFrame)
        next(index, outputFrame)
    }
}
