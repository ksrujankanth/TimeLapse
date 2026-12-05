package com.dan.timelapse.video

/**
 * Publish rule for a finished video render.
 *
 * Two different counters used to be confused here. `encodedFrameCount` in
 * [com.dan.timelapse.VideoProcessor] counts frames fed INTO the filter chain; a
 * windowed stack that never fills its window can swallow hundreds of them and
 * still emit one frame. Only the writer knows how many frames reached the
 * encoder ([com.dan.timelapse.video.VideoWriter.framesWritten]) and only the
 * container knows the real duration.
 *
 * A `null` duration means the file could not be probed at all. That is a
 * corrupt or truncated MP4 (or a failed mux), not a valid short video, and it
 * used to pass the old `durationMs != null && durationMs <= 0` check.
 *
 * Pure Kotlin on purpose: the rule is unit-tested on the JVM.
 */
object RenderOutput {

    /** Fewer output frames than this is a 0-second MP4, not a video. */
    const val MIN_FRAMES = 2

    /**
     * Null when [framesWritten] frames of [fileLength] bytes form a playable
     * [durationMs]-long video; otherwise the reason to show the user.
     */
    fun rejectionReason(framesWritten: Int, durationMs: Long?, fileLength: Long): String? {
        if (framesWritten < MIN_FRAMES) {
            return "the render produced $framesWritten frame(s)"
        }
        return unplayableReason(durationMs, fileLength)
    }

    /**
     * The container-only half of the rule, for the Finish screen's Save/Share,
     * which must re-check a file it did not just render (it may be stale or
     * partial). Returns a phrase that fits "Not saved: this video …".
     */
    fun unplayableReason(durationMs: Long?, fileLength: Long): String? {
        if (fileLength <= 0L) return "is empty"
        if (durationMs == null) return "has no readable duration"
        if (durationMs <= 0L) return "has no playable frames"
        return null
    }
}
