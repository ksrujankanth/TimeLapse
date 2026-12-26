package com.dan.timelapse.utils

/**
 * Chooses the decoder sample for size-limited decodes.
 *
 * Camera photos are often several times the size of the video render output
 * (a 21.4 MP JPEG folder rendered at 1440p), and decoding them at sensor
 * resolution allocates a sensor-sized Bitmap plus an equally large RGBA Mat for
 * every frame. On a 1.9 GB device that failed with
 * "Failed to allocate 85675008 bytes".
 *
 * [sampleCovering] returns the largest power-of-two sample that still covers the
 * target, so the render never upscales. At worst the decoded frame is under 2x
 * the target on each axis, which is more than enough headroom for the
 * stabilization crop while cutting the transient allocation by 4x per sample
 * step.
 */
object DecodeScale {

    /** Matches BitmapFactory's practical power-of-two range (1, 2, 4 ... 32). */
    const val MAX_SAMPLE = 32

    fun sampleCovering(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0) return 1
        if (targetWidth <= 0 || targetHeight <= 0) return 1
        var sample = 1
        while (sample < MAX_SAMPLE) {
            val next = sample * 2
            if (sourceWidth / next >= targetWidth && sourceHeight / next >= targetHeight) {
                sample = next
            } else {
                break
            }
        }
        return sample
    }
}
