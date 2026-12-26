package com.dan.timelapse.deepsky

import com.dan.timelapse.stabilization.Affine
import com.dan.timelapse.stabilization.StackCanvasMath
import com.dan.timelapse.stabilization.StabilizationCanvasMode
import com.dan.timelapse.stabilization.StabilizationCropOverflow
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure geometry/photometry for multi-run mosaic stitching.
 *
 * Kept free of OpenCV so the canvas clamp, affine composition and blend math can be
 * unit-tested on the JVM (the same contract as [SessionSegmenter]).
 */
object StarMosaicMath {

    /** Hard ceiling for a mosaic's long edge, independent of device RAM. */
    const val MAX_LONG_EDGE = 8192

    /** Mobile safety cap; 24 MP is ~288 MB for one CV_32FC3 accumulator. */
    const val MAX_PIXELS = 24_000_000L

    /** Distance-transform feather band. The brief asks for ~50-80 px; 64 is the middle. */
    const val FEATHER_PX = 64.0

    data class CanvasPlan(
        val width: Int,
        val height: Int,
        val scale: Double,
        /** Source pixel coordinates -> canvas pixel coordinates (2x3 affine each). */
        val transforms: List<DoubleArray>,
        val boundsWidth: Double,
        val boundsHeight: Double
    )

    data class SkyMatch(
        val gains: DoubleArray,
        val offsets: DoubleArray
    )

    fun identity(): DoubleArray = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0)

    /** Compose two 2x3 affines: result = outer(inner(p)). */
    fun compose(outer: DoubleArray, inner: DoubleArray): DoubleArray {
        require(outer.size == 6 && inner.size == 6) { "affine must have 6 elements" }
        return doubleArrayOf(
            outer[0] * inner[0] + outer[1] * inner[3],
            outer[0] * inner[1] + outer[1] * inner[4],
            outer[0] * inner[2] + outer[1] * inner[5] + outer[2],
            outer[3] * inner[0] + outer[4] * inner[3],
            outer[3] * inner[1] + outer[4] * inner[4],
            outer[3] * inner[2] + outer[4] * inner[5] + outer[5]
        )
    }

    fun invert(m: DoubleArray): DoubleArray? {
        require(m.size == 6) { "affine must have 6 elements" }
        val det = m[0] * m[4] - m[1] * m[3]
        if (!det.isFinite() || abs(det) < 1e-9) return null
        val inv = doubleArrayOf(
            m[4] / det,
            -m[1] / det,
            (m[1] * m[5] - m[4] * m[2]) / det,
            -m[3] / det,
            m[0] / det,
            (m[3] * m[2] - m[0] * m[5]) / det
        )
        return inv
    }

    fun apply(m: DoubleArray, x: Double, y: Double): Pair<Double, Double> =
        (m[0] * x + m[1] * y + m[2]) to (m[3] * x + m[4] * y + m[5])

    fun cornerBounds(
        width: Int,
        height: Int,
        transforms: List<DoubleArray>
    ): DoubleArray {
        require(transforms.isNotEmpty()) { "at least one transform required" }
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        val corners = doubleArrayOf(
            0.0, 0.0,
            width.toDouble(), 0.0,
            width.toDouble(), height.toDouble(),
            0.0, height.toDouble()
        )
        for (m in transforms) {
            var i = 0
            while (i < corners.size) {
                val (x, y) = apply(m, corners[i], corners[i + 1])
                minX = min(minX, x)
                minY = min(minY, y)
                maxX = max(maxX, x)
                maxY = max(maxY, y)
                i += 2
            }
        }
        return doubleArrayOf(minX, minY, maxX, maxY)
    }

    /**
     * Compute the union bounding box of all run transforms and clamp it early.
     *
     * Every transform maps a source image pixel into the BASE run's full-res
     * coordinate space. The returned transforms map directly into the final
     * (possibly downscaled) canvas, including the bounding-box translation.
     */
    fun canvasPlan(
        sourceWidth: Int,
        sourceHeight: Int,
        transformsToBase: List<DoubleArray>,
        maxLongEdge: Int = MAX_LONG_EDGE,
        maxPixels: Long = MAX_PIXELS
    ): CanvasPlan {
        require(sourceWidth > 0 && sourceHeight > 0) { "invalid source size" }
        require(transformsToBase.isNotEmpty()) { "at least one transform required" }
        val bounds = cornerBounds(sourceWidth, sourceHeight, transformsToBase)
        val boundsW = (bounds[2] - bounds[0]).coerceAtLeast(1.0)
        val boundsH = (bounds[3] - bounds[1]).coerceAtLeast(1.0)
        var scale = 1.0
        if (maxLongEdge > 0) {
            scale = min(scale, maxLongEdge.toDouble() / max(boundsW, boundsH))
        }
        if (maxPixels > 0) {
            scale = min(scale, sqrt(maxPixels.toDouble() / (boundsW * boundsH)))
        }
        scale = scale.coerceAtMost(1.0).coerceAtLeast(1e-6)
        var width = ceil(boundsW * scale).toInt().coerceAtLeast(1)
        var height = ceil(boundsH * scale).toInt().coerceAtLeast(1)
        // Guard against ceil() pushing a dimension one pixel over the cap.
        if (maxLongEdge > 0 && max(width, height) > maxLongEdge) {
            scale *= maxLongEdge.toDouble() / max(width, height)
            width = ceil(boundsW * scale).toInt().coerceAtMost(maxLongEdge).coerceAtLeast(1)
            height = ceil(boundsH * scale).toInt().coerceAtMost(maxLongEdge).coerceAtLeast(1)
        }
        if (maxPixels > 0 && width.toLong() * height.toLong() > maxPixels) {
            val shrink = sqrt(maxPixels.toDouble() / (width.toDouble() * height.toDouble()))
            scale *= shrink
            width = floor(width * shrink).toInt().coerceAtLeast(1)
            height = floor(height * shrink).toInt().coerceAtLeast(1)
        }
        val out = transformsToBase.map { m ->
            doubleArrayOf(
                m[0] * scale,
                m[1] * scale,
                (m[2] - bounds[0]) * scale,
                m[3] * scale,
                m[4] * scale,
                (m[5] - bounds[1]) * scale
            )
        }
        return CanvasPlan(width, height, scale, out, boundsW, boundsH)
    }

    /**
     * Mosaic canvas honouring the Transform-tab canvas policy.
     *
     * Expand canvas keeps the union bounds (with the mosaic 8192 px / 24 MP
     * caps). Crop to fill and Fixed frame keep the base run's reference frame at
     * 1.0x, clipping the overlapping mosaic into that frame instead of expanding.
     */
    fun policyCanvasPlan(
        sourceWidth: Int,
        sourceHeight: Int,
        transformsToBase: List<DoubleArray>,
        mode: StabilizationCanvasMode,
        maxCropZoom: Double,
        cropOverflow: StabilizationCropOverflow
    ): CanvasPlan {
        require(sourceWidth > 0 && sourceHeight > 0) { "invalid source size" }
        require(transformsToBase.isNotEmpty()) { "at least one transform required" }
        val bounds = cornerBounds(sourceWidth, sourceHeight, transformsToBase)
        val boundsW = (bounds[2] - bounds[0]).coerceAtLeast(1.0)
        val boundsH = (bounds[3] - bounds[1]).coerceAtLeast(1.0)
        if (mode != StabilizationCanvasMode.EXPAND_CANVAS) {
            return CanvasPlan(
                sourceWidth, sourceHeight, 1.0,
                transformsToBase.map { it.copyOf() }, boundsW, boundsH
            )
        }
        val affines = transformsToBase.map { m ->
            Affine(m[0], m[1], m[2], m[3], m[4], m[5])
        }
        val plan = StackCanvasMath.plan(
            width = sourceWidth,
            height = sourceHeight,
            transforms = affines,
            mode = StabilizationCanvasMode.EXPAND_CANVAS,
            maxCropZoom = maxCropZoom,
            cropOverflow = cropOverflow,
            maxCanvasEdge = MAX_LONG_EDGE,
            maxCanvasPixels = MAX_PIXELS.toInt()
        )
        val c = plan.canvasTransform
        val canvasAffine = doubleArrayOf(c.m00, c.m01, c.m02, c.m10, c.m11, c.m12)
        val transforms = transformsToBase.map { compose(canvasAffine, it) }
        val scale = hypot(c.m00, c.m10)
        return CanvasPlan(
            plan.outputWidth, plan.outputHeight, scale,
            transforms, boundsW, boundsH
        )
    }

    /** Bounding box in canvas pixels of one source frame under [toCanvas]. */
    fun canvasRect(
        sourceWidth: Int,
        sourceHeight: Int,
        toCanvas: DoubleArray,
        canvasWidth: Int,
        canvasHeight: Int
    ): IntArray? {
        val b = cornerBounds(sourceWidth, sourceHeight, listOf(toCanvas))
        val left = floor(b[0]).toInt().coerceIn(0, canvasWidth)
        val top = floor(b[1]).toInt().coerceIn(0, canvasHeight)
        val right = ceil(b[2]).toInt().coerceIn(left, canvasWidth)
        val bottom = ceil(b[3]).toInt().coerceIn(top, canvasHeight)
        if (right <= left || bottom <= top) return null
        return intArrayOf(left, top, right - left, bottom - top)
    }

    /**
     * Smoothstep feather from a distance transform. Pixels inside a coverage mask
     * are given at least [MIN_FEATHER_WEIGHT] so a single-run border never divides
     * by zero; the caller masks uncovered pixels to exactly zero.
     */
    const val MIN_FEATHER_WEIGHT = 0.01

    fun featherWeight(distancePx: Double, featherPx: Double = FEATHER_PX): Double {
        if (distancePx <= 0.0) return 0.0
        val band = featherPx.coerceAtLeast(1.0)
        val t = (distancePx / band).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /**
     * Match a run's sky level and noise amplitude to the reference in their overlap.
     * Median fixes the additive sky offset; MAD fixes the gain (moonlight/skyglow
     * changes both). Gains and offsets are clamped so a bad overlap cannot invert
     * or crush a run.
     */
    fun skyMatch(
        sourceMedians: DoubleArray,
        sourceMads: DoubleArray,
        referenceMedians: DoubleArray,
        referenceMads: DoubleArray,
        minGain: Double = 0.5,
        maxGain: Double = 2.0,
        maxOffset: Double = 0.2
    ): SkyMatch {
        require(sourceMedians.size == 3 && referenceMedians.size == 3)
        require(sourceMads.size == 3 && referenceMads.size == 3)
        val gains = DoubleArray(3)
        val offsets = DoubleArray(3)
        for (c in 0 until 3) {
            val sm = sourceMedians[c]
            val rm = referenceMedians[c]
            val smad = sourceMads[c]
            val rmad = referenceMads[c]
            val g = if (smad.isFinite() && rmad.isFinite() && smad > 1e-9 && rmad > 1e-9) {
                (rmad / smad).coerceIn(minGain, maxGain)
            } else {
                1.0
            }
            val o = if (sm.isFinite() && rm.isFinite()) {
                (rm - g * sm).coerceIn(-maxOffset, maxOffset)
            } else {
                0.0
            }
            gains[c] = g
            offsets[c] = o
        }
        return SkyMatch(gains, offsets)
    }

    /**
     * Transform from run [currentStars] (already in full-res pixels) to the base
     * run's reference star field. Both lists must be in the same pixel units.
     */
    fun runToReferenceTransform(
        referenceStars: List<StarTriangleMatcher.StarPos>,
        currentStars: List<StarTriangleMatcher.StarPos>,
        minInliers: Int = 8,
        maxResidualPx: Double = 3.0
    ): StarTriangleMatcher.Match? {
        val match = StarTriangleMatcher.matchDetailed(referenceStars, currentStars)
            ?: return null
        if (match.inliers < minInliers) return null
        if (!match.residualPx.isFinite() || match.residualPx > maxResidualPx) return null
        val scale = kotlin.math.hypot(match.model[0], match.model[3])
        if (!scale.isFinite() || scale !in 0.8..1.25) return null
        return match
    }
}
