package com.dan.timelapse.utils

/**
 * First source frame a still export must decode so a stacking effect can fill
 * its window for [targetFrame].
 *
 * The old rule only extended the scan when the picked frame lay OUTSIDE the
 * trim range. An in-trim pick near the trim start (trim frame 3 with a 30-frame
 * Average/Median window) still saw three frames, the filter never emitted, and
 * the user got the generic error toast. Scanning a few frames before the trim
 * start is harmless: the exported still is the picked frame, and the window is
 * a stack, not a range.
 *
 * Pure Kotlin on purpose: the arithmetic is unit-tested on the JVM.
 */
object StillStackWindow {

    fun startFrame(
        trimStartFrame: Int,
        trimEndFrame: Int,
        targetFrame: Int,
        windowFrames: Int
    ): Int {
        val window = windowFrames.coerceAtLeast(1)
        val stackStart = (targetFrame - window + 1).coerceAtLeast(0)
        return if (targetFrame in trimStartFrame..trimEndFrame) {
            minOf(trimStartFrame, stackStart)
        } else {
            stackStart
        }
    }
}
