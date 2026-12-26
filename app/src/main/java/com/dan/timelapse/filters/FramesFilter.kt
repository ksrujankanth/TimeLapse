package com.dan.timelapse.filters

import org.opencv.core.Mat

abstract class FramesFilter(private val nextConsumer: FramesConsumer) : FramesConsumer {
    open fun startFilter() {}
    open fun stopFilter() {}

    /** Default: filters that do not stack ignore the coverage mask. */
    override fun consume(index: Int, frame: Mat, mask: Mat?) {
        consume(index, frame)
    }

    fun next(index: Int, frame: Mat) {
        nextConsumer.consume(index, frame)
    }

    override fun start() {
        startFilter()
        nextConsumer.start()
    }

    override fun stop(canceled: Boolean) {
        nextConsumer.stop(canceled)
        stopFilter()
    }

    override fun getWindowSize(): Int {
        val nextWindow = nextConsumer.getWindowSize()
        if (nextWindow == 0) return 0
        return nextWindow
    }
}
