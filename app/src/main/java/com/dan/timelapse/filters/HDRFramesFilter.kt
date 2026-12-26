package com.dan.timelapse.filters

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.photo.Photo

class HDRFramesFilter(private val size: Int, nextConsumer: FramesConsumer)
    : MultiFramesFilter(size, true, nextConsumer) {

    private val hdrFrame = Mat()
    private val outputFrame = Mat()
    private val mergeMertens = Photo.createMergeMertens()

    override fun stopFilter() {
        hdrFrame.release()
        outputFrame.release()
        mergeMertens.clear()
        super.stopFilter()
    }

    override fun consume(index: Int, removedFrame: Mat, frames: List<Mat>) {
        if (frames.size < size) return // Not enough frames yet
        mergeMertens.process(frames, hdrFrame) // Pass the list of Mats

        if (!hdrFrame.empty()) {
            hdrFrame.convertTo(outputFrame, frames[0].type(), 255.0)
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
        if (frames.size < size) return
        val avg = Mat()
        val count = Mat()
        val zeroMask = Mat()
        val partialMask = Mat()
        val nonZero = Mat()
        val inverseMasks = ArrayList<Mat?>(frames.size)
        try {
            MaskedStackOps.maskedAverage(frames, masks, avg, count)
            // Fill uncovered margins with the valid mean so Mertens does not see
            // black borders as exposure samples; restore black afterwards.
            for (i in frames.indices) {
                val mask = masks.getOrNull(i)
                if (mask != null && !mask.empty()) {
                    val inv = Mat()
                    Core.bitwise_not(mask, inv)
                    avg.copyTo(frames[i], inv)
                    inverseMasks.add(inv)
                } else {
                    inverseMasks.add(null)
                }
            }
            mergeMertens.process(frames, hdrFrame)
            if (!hdrFrame.empty()) {
                hdrFrame.convertTo(outputFrame, frames[0].type(), 255.0)
                Core.compare(count, Scalar(0.5), zeroMask, Core.CMP_LE)
                Core.compare(count, Scalar(0.5), nonZero, Core.CMP_GT)
                Core.compare(count, Scalar((frames.size - 0.5).toDouble()), partialMask, Core.CMP_LT)
                Core.bitwise_and(partialMask, nonZero, partialMask)
                avg.copyTo(outputFrame, partialMask)
                outputFrame.setTo(Scalar(0.0, 0.0, 0.0), zeroMask)
                next(index, outputFrame)
            }
        } finally {
            for (i in frames.indices) {
                inverseMasks.getOrNull(i)?.let { inv ->
                    frames[i].setTo(Scalar(0.0, 0.0, 0.0), inv)
                    inv.release()
                }
            }
            nonZero.release()
            partialMask.release()
            zeroMask.release()
            count.release()
            avg.release()
        }
    }
}
