package com.dan.timelapse.utils

import org.opencv.core.Core

/**
 * The Transform tab's math, shared by every render path.
 *
 * VideoProcessor applied rotation and a centre crop per frame, but the MFSR
 * pipeline never read `MainViewModel.transformState` at all: a super-resolution
 * output ignored the rotation and crop the user had set. Both paths now use
 * these helpers so they cannot drift.
 *
 * Pure functions (the OpenCV rotation codes are compile-time ints), unit-tested
 * on the JVM.
 */
object TransformMath {

    /** `Core.ROTATE_*` code for the tab's 0/90/180/270, or null for no rotation. */
    fun rotationCode(degrees: Int): Int? = when (degrees) {
        90 -> Core.ROTATE_90_CLOCKWISE
        180 -> Core.ROTATE_180
        270 -> Core.ROTATE_90_COUNTERCLOCKWISE
        else -> null
    }

    /**
     * Centre-crop size that matches [targetRatio] while keeping the largest
     * possible area of a [width] x [height] source. Never returns 0.
     */
    fun centerCropSize(width: Int, height: Int, targetRatio: Float): Pair<Int, Int> {
        require(width > 0 && height > 0) { "source must have a positive size" }
        require(targetRatio > 0f && targetRatio.isFinite()) { "ratio must be positive" }
        val srcRatio = width.toFloat() / height.toFloat()
        return if (srcRatio > targetRatio) {
            // Source is wider than the target: crop the width.
            val w = (height * targetRatio).toInt().coerceIn(1, width)
            Pair(w, height)
        } else {
            // Source is taller than the target: crop the height.
            val h = (width / targetRatio).toInt().coerceIn(1, height)
            Pair(width, h)
        }
    }

    /** Top-left corner of the centred [cropWidth] x [cropHeight] rect. */
    fun centerCropOrigin(
        width: Int,
        height: Int,
        cropWidth: Int,
        cropHeight: Int
    ): Pair<Int, Int> {
        val x = ((width - cropWidth) / 2).coerceAtLeast(0)
        val y = ((height - cropHeight) / 2).coerceAtLeast(0)
        return Pair(x, y)
    }
}
