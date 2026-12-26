package com.dan.timelapse.stabilization

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Canvas policy shared by the built-in alignment stackers (Clean Stack, Star
 * Stack, Super Resolution).
 *
 * Those processors align every frame to one reference frame themselves, so they
 * do not go through the external stabilizer's tracker. They still owe the user
 * the same three canvas choices as a video render:
 *
 *  - CROP_TO_FILL: keep the reference frame size, zoom just enough that every
 *    aligned frame covers the output (capped by the max-crop budget; overflow
 *    either reduces the crop or switches to the union canvas);
 *  - FIXED_FRAME: keep the reference frame at 1.0x with the real warps;
 *  - EXPAND_CANVAS: union bounds of every aligned frame, capped at 4096 px on
 *    the long edge and 4K (3840x2160) pixels with a uniform scale.
 *
 * The returned [StackCanvasPlan.canvasTransform] maps reference coordinates to
 * output coordinates in 1x pixels. Callers compose it with their per-frame
 * alignment transform (frame -> reference) and map the output size through
 * their own scale (MFSR multiplies by its render scale).
 */
data class StackCanvasPlan(
    val canvasTransform: Affine,
    /** Output width in 1x reference pixels (before any MFSR render scale). */
    val outputWidth: Int,
    /** Output height in 1x reference pixels (before any MFSR render scale). */
    val outputHeight: Int,
    val expanded: Boolean,
    val scaledDown: Boolean,
    val blackEdges: Boolean,
    val zoom: Double,
    val requiredZoom: Double,
    val cropCapped: Boolean
)

object StackCanvasMath {

    /** Snap tiny sub-pixel corrections to identity so a locked burst is untouched. */
    const val IDENTITY_DEADBAND = 0.0005
    const val MAX_CANVAS_EDGE = 4096
    const val MAX_CANVAS_PIXELS = 3840 * 2160

    /**
     * @param width/height reference frame dimensions.
     * @param transforms per-frame transforms mapping a frame's pixel
     *        coordinates INTO reference coordinates (the same convention as
     *        MFSR's stored affine and Star Stack's `AlignedFrame.matrix`). A
     *        reference frame at identity is always included.
     * @param maxCropZoom max-crop budget (1.0..1.25); the solver only zooms as
     *        much as needed, this is a ceiling.
     * @param pixelScale final output pixels per 1x reference pixel (MFSR render
     *        scale; 1 for Clean/Star Stack). Used only for the canvas caps.
     */
    fun plan(
        width: Int,
        height: Int,
        transforms: List<Affine>,
        mode: StabilizationCanvasMode,
        maxCropZoom: Double,
        cropOverflow: StabilizationCropOverflow,
        pixelScale: Double = 1.0,
        maxCanvasEdge: Int = MAX_CANVAS_EDGE,
        maxCanvasPixels: Int = MAX_CANVAS_PIXELS
    ): StackCanvasPlan {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val pScale = pixelScale.coerceAtLeast(0.01)
        val identity = Affine.IDENTITY
        // Include the reference frame itself (identity). Duplicates are harmless.
        val all = ArrayList<Affine>(transforms.size + 1)
        all.add(identity)
        for (t in transforms) {
            if (t.m00.isFinite() && t.m01.isFinite() && t.m02.isFinite() &&
                t.m10.isFinite() && t.m11.isFinite() && t.m12.isFinite()
            ) {
                all.add(t)
            }
        }

        val cap = maxCropZoom.coerceIn(1.0, MAX_AUTO_CROP_ZOOM)
        val bounds = all.map { footprint(it, w, h) }
        val inter = intersect(bounds, w, h)
        val rawZoom = max(
            1.0,
            max(w / inter.width.coerceAtLeast(1.0), h / inter.height.coerceAtLeast(1.0))
        )
        val snappedRaw = if (rawZoom <= 1.0 + IDENTITY_DEADBAND) 1.0 else rawZoom

        val shouldExpand = mode == StabilizationCanvasMode.EXPAND_CANVAS ||
            (
                mode == StabilizationCanvasMode.CROP_TO_FILL &&
                    cropOverflow == StabilizationCropOverflow.EXPAND_CANVAS &&
                    snappedRaw > cap + 1e-6
            )
        if (shouldExpand) {
            return expandPlan(
                w, h, bounds, pScale, snappedRaw, maxCanvasEdge, maxCanvasPixels
            )
        }

        if (mode == StabilizationCanvasMode.FIXED_FRAME) {
            return StackCanvasPlan(
                canvasTransform = identity,
                outputWidth = w,
                outputHeight = h,
                expanded = false,
                scaledDown = false,
                blackEdges = true,
                zoom = 1.0,
                requiredZoom = snappedRaw,
                cropCapped = snappedRaw > cap + 1e-6
            )
        }

        // CROP_TO_FILL. The solved zoom is capped by the user's budget; the view
        // rectangle stays inside the reference frame so it can never expose an
        // uncovered border.
        val zoom = snappedRaw.coerceIn(1.0, cap)
        if (zoom <= 1.0 + 1e-9) {
            return StackCanvasPlan(
                canvasTransform = identity,
                outputWidth = w,
                outputHeight = h,
                expanded = false,
                scaledDown = false,
                blackEdges = false,
                zoom = 1.0,
                requiredZoom = snappedRaw,
                cropCapped = snappedRaw > cap + 1e-6
            )
        }
        val viewW = w / zoom
        val viewH = h / zoom
        val cx = inter.centerX
        val cy = inter.centerY
        val x0 = (cx - viewW / 2.0).coerceIn(0.0, max(0.0, w - viewW))
        val y0 = (cy - viewH / 2.0).coerceIn(0.0, max(0.0, h - viewH))
        val canvas = Affine(
            zoom, 0.0, -x0 * zoom,
            0.0, zoom, -y0 * zoom
        )
        return StackCanvasPlan(
            canvasTransform = canvas,
            outputWidth = w,
            outputHeight = h,
            expanded = false,
            scaledDown = false,
            blackEdges = false,
            zoom = zoom,
            requiredZoom = snappedRaw,
            cropCapped = snappedRaw > cap + 1e-6
        )
    }

    private data class Bounds(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
        val width: Double get() = (maxX - minX).coerceAtLeast(1.0)
        val height: Double get() = (maxY - minY).coerceAtLeast(1.0)
        val centerX: Double get() = (minX + maxX) / 2.0
        val centerY: Double get() = (minY + maxY) / 2.0
    }

    private fun footprint(t: Affine, w: Int, h: Int): Bounds {
        val xs = DoubleArray(4)
        val ys = DoubleArray(4)
        val px = doubleArrayOf(0.0, w.toDouble(), 0.0, w.toDouble())
        val py = doubleArrayOf(0.0, 0.0, h.toDouble(), h.toDouble())
        for (i in 0 until 4) {
            xs[i] = t.x(px[i], py[i])
            ys[i] = t.y(px[i], py[i])
        }
        return Bounds(xs.min(), ys.min(), xs.max(), ys.max())
    }

    private fun intersect(bounds: List<Bounds>, w: Int, h: Int): Bounds {
        var minX = 0.0
        var minY = 0.0
        var maxX = w.toDouble()
        var maxY = h.toDouble()
        for (b in bounds) {
            minX = max(minX, b.minX)
            minY = max(minY, b.minY)
            maxX = min(maxX, b.maxX)
            maxY = min(maxY, b.maxY)
        }
        if (maxX - minX < 1.0 || maxY - minY < 1.0) {
            return Bounds(0.0, 0.0, w.toDouble(), h.toDouble())
        }
        return Bounds(minX, minY, maxX, maxY)
    }

    private fun expandPlan(
        w: Int,
        h: Int,
        bounds: List<Bounds>,
        pixelScale: Double,
        requiredZoom: Double,
        maxCanvasEdge: Int,
        maxCanvasPixels: Int
    ): StackCanvasPlan {
        var minX = Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        for (b in bounds) {
            if (b.minX < minX) minX = b.minX
            if (b.minY < minY) minY = b.minY
            if (b.maxX > maxX) maxX = b.maxX
            if (b.maxY > maxY) maxY = b.maxY
        }
        if (minX == Double.MAX_VALUE) {
            minX = 0.0; minY = 0.0; maxX = w.toDouble(); maxY = h.toDouble()
        }
        val unionW = (maxX - minX).coerceAtLeast(1.0)
        val unionH = (maxY - minY).coerceAtLeast(1.0)
        val outUnionW = unionW * pixelScale
        val outUnionH = unionH * pixelScale
        val edgeScale = if (maxCanvasEdge > 0 && max(outUnionW, outUnionH) > maxCanvasEdge) {
            maxCanvasEdge / max(outUnionW, outUnionH)
        } else 1.0
        val area = outUnionW * outUnionH
        val pixelCapScale = if (maxCanvasPixels > 0 && area > maxCanvasPixels) {
            sqrt(maxCanvasPixels.toDouble() / area)
        } else 1.0
        val scale = min(1.0, min(edgeScale, pixelCapScale))
        val outW = ceil(unionW * scale - 1e-9).toInt().coerceAtLeast(1)
        val outH = ceil(unionH * scale - 1e-9).toInt().coerceAtLeast(1)
        val placement = Affine(
            scale, 0.0, -minX * scale,
            0.0, scale, -minY * scale
        )
        return StackCanvasPlan(
            canvasTransform = placement,
            outputWidth = outW,
            outputHeight = outH,
            expanded = true,
            scaledDown = scale < 1.0 - 1e-9,
            blackEdges = true,
            zoom = 1.0,
            requiredZoom = requiredZoom,
            cropCapped = false
        )
    }

    /** Compose a 1x canvas transform with a 2x3 frame->reference affine. */
    fun compose(canvas: Affine, frameToRef: Affine): Affine = canvas.compose(frameToRef)

    /** Same compose for a 3x3 homography (row-major doubles). */
    fun composeWithHomography(canvas: Affine, h: DoubleArray): DoubleArray {
        if (h.size != 9) return h.copyOf()
        val out = DoubleArray(9)
        val rows = arrayOf(
            doubleArrayOf(canvas.m00, canvas.m01, canvas.m02),
            doubleArrayOf(canvas.m10, canvas.m11, canvas.m12),
            doubleArrayOf(0.0, 0.0, 1.0)
        )
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] = rows[r][0] * h[c] + rows[r][1] * h[3 + c] + rows[r][2] * h[6 + c]
            }
        }
        return out
    }

    /** 2x3 row-major representation for native/JNI bridges. */
    fun rowMajor(a: Affine): FloatArray = floatArrayOf(
        a.m00.toFloat(), a.m01.toFloat(), a.m02.toFloat(),
        a.m10.toFloat(), a.m11.toFloat(), a.m12.toFloat()
    )
}
