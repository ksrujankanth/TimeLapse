package com.dan.timelapse.utils

import kotlin.math.roundToLong

/**
 * Source frame index <-> media time conversions.
 *
 * `MediaMetadataRetriever` takes microseconds. Integer division
 * (`index / fps * 1_000_000`) truncates to whole seconds, so on the
 * `getFrameAtTime` fallback every frame inside the same second resolved to the
 * same sample and an arbitrary picked anchor silently rendered a different
 * frame. Always scale in floating point.
 *
 * Pure Kotlin on purpose: the arithmetic is unit-tested on the JVM.
 */
object FrameTime {

    /** Microseconds at which frame [index] starts, for a clip at [fps]. */
    fun frameIndexToMicros(index: Int, fps: Float): Long {
        val rate = if (fps > 0f) fps else 30f
        return (index.coerceAtLeast(0) * 1_000_000.0 / rate).roundToLong()
    }
}
