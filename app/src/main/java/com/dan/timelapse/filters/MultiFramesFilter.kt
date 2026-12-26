package com.dan.timelapse.filters

import org.opencv.core.Mat

abstract class MultiFramesFilter(private val size: Int, private val notifyOnPartial: Boolean, nextConsumer: FramesConsumer)
    : FramesFilter(nextConsumer) {

    private val frames = mutableListOf<Mat>()
    private val masks = mutableListOf<Mat?>()

    abstract fun consume(index: Int, removedFrame: Mat, frames: List<Mat>)

    override fun consume(index: Int, frame: Mat) {
        consume(index, frame, null)
    }

    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        frames.add(frame.clone())
        masks.add(mask?.clone())

        val removedFrame = if (frames.size > size) frames.removeFirst() else Mat()
        val removedMask = if (masks.size > size) masks.removeFirst() else null

        if (frames.size >= size || notifyOnPartial) {
            if (masks.any { it != null }) {
                consumeMasked(index, removedFrame, removedMask, frames, masks)
            } else {
                consume(index, removedFrame, frames)
            }
        }

        removedFrame.release()
        removedMask?.release()
    }

    /**
     * Coverage-aware stack hook. [masks] aligns one-to-one with [frames];
     * null entries mean the whole frame is valid.
     */
    open fun consumeMasked(
        index: Int,
        removedFrame: Mat,
        removedMask: Mat?,
        frames: List<Mat>,
        masks: List<Mat?>
    ) {
        consume(index, removedFrame, frames)
    }

    override fun stopFilter() {
        frames.forEach{ frame -> frame.release() } //force to free memory immediately
        frames.clear()
        masks.forEach { it?.release() }
        masks.clear()

        super.stopFilter()
    }

    open fun reset() {
        for (frame in frames) {
            if (!frame.empty()) {
                frame.release()
            }
        }
        frames.clear()
        masks.forEach { it?.release() }
        masks.clear()
    }

    override fun getWindowSize(): Int {
        val nextWindow = super.getWindowSize()
        if (nextWindow == 0) return 0
        return size + nextWindow - 1
    }

    /** The stack must hold [size] frames before the first output is emitted. */
    override val stackingWindowFrames: Int get() = size
}
