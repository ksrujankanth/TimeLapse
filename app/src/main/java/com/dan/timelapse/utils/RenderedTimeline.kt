package com.dan.timelapse.utils

/**
 * Maps a SOURCE frame index onto the rendered video's timeline, and back.
 *
 * The Finish screen's "Save image" / "Share image" fallback (when there is no
 * full-res still and the format is JPEG) decodes the picked frame out of the
 * rendered video. That file starts at the trim start, advances one output frame
 * per [stride] source frames, AND (for a stacking effect) only starts emitting
 * once its window is full. All three offsets must be applied or the image saved
 * is not the frame the user picked:
 *
 *  - The old code returned the raw source index as MILLISECONDS for image
 *    sequences, so picking frame 50 seeked to 50 ms (frame ~1 at 30 fps).
 *  - Even for videos it ignored the stack window, so with a 10-frame Average
 *    every picked frame was saved 9 source frames later than requested.
 *
 * Pure Kotlin on purpose: the arithmetic is unit-tested on the JVM.
 */
object RenderedTimeline {

    /**
     * How many source frames the first OUTPUT frame trails the trim start.
     *
     * A sliding-window filter emits its first frame only when the window is
     * full, i.e. after `window - 1` delivered frames, each `stride` apart.
     */
    fun firstOutputOffsetSourceFrames(stride: Int, windowFrames: Int): Int {
        val step = stride.coerceAtLeast(1)
        val window = windowFrames.coerceAtLeast(1)
        return (window - 1) * step
    }

    /** Output frame ordinal that shows the stack/window ENDING at [sourceIndex]. */
    fun renderedFrameForSource(
        sourceIndex: Int,
        trimStartFrame: Int,
        stride: Int,
        windowFrames: Int = 1
    ): Int {
        val start = trimStartFrame.coerceAtLeast(0)
        val step = stride.coerceAtLeast(1)
        val offset = firstOutputOffsetSourceFrames(step, windowFrames)
        return (sourceIndex - start - offset).coerceAtLeast(0) / step
    }

    /** Source frame index (the window's END for a stacking effect) for an output frame. */
    fun sourceFrameForRendered(
        renderedFrame: Int,
        trimStartFrame: Int,
        stride: Int,
        windowFrames: Int = 1
    ): Int {
        val start = trimStartFrame.coerceAtLeast(0)
        val step = stride.coerceAtLeast(1)
        val offset = firstOutputOffsetSourceFrames(step, windowFrames)
        return start + offset + renderedFrame.coerceAtLeast(0) * step
    }

    /**
     * Output frame ordinal displayed at [positionMs] on the rendered timeline.
     *
     * Rounds to the NEAREST frame: the millisecond value at a frame boundary is
     * truncated by `sourceFrameToRenderedMs` (e.g. frame 50 at 30 fps is
     * 1666 ms, not 1666.67), so floor() maps it back to frame 49. A player seek
     * uses nearest-frame semantics, so the picker must too.
     */
    fun renderedFrameAtMs(positionMs: Long, outputFps: Int): Int {
        val fps = if (outputFps > 0) outputFps else 30
        return Math.round((positionMs / 1000.0) * fps).toInt()
    }

    /**
     * Microsecond timestamp used to decode one exact output frame.
     *
     * Sits 25% into the frame's display interval, not on its start boundary:
     * integer-ms truncation and MediaMetadataRetriever's nearest-frame comparison
     * can land on the previous or next frame at a boundary. Valid at 1..60 fps and
     * for the last frame too.
     */
    fun renderedFrameSampleUs(frameOrdinal: Int, outputFps: Int): Long {
        val fps = if (outputFps > 0) outputFps else 30
        val r = frameOrdinal.coerceAtLeast(0).toLong()
        val startUs = r * 1_000_000L / fps
        val endUs = (r + 1) * 1_000_000L / fps
        return (startUs + (endUs - startUs) / 4L).coerceAtLeast(0L)
    }

    /** Milliseconds into the rendered video for a source frame. */
    fun sourceFrameToRenderedMs(
        sourceIndex: Int,
        trimStartFrame: Int,
        stride: Int,
        outputFps: Int,
        windowFrames: Int = 1
    ): Long {
        // A zero/negative fps should fall back to the app's 30 fps default, not
        // 1 fps (which stretched 30 frames to 30 seconds).
        val fps = if (outputFps > 0) outputFps else 30
        val renderedFrame = renderedFrameForSource(
            sourceIndex = sourceIndex,
            trimStartFrame = trimStartFrame,
            stride = stride,
            windowFrames = windowFrames
        )
        return renderedFrame.toLong() * 1000L / fps
    }
}
