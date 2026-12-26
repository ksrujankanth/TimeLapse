package com.dan.timelapse.deepsky

import kotlin.math.asinh
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure math for the star-stack pipeline. Kept free of OpenCV so it is JVM-testable.
 *
 * The engine works in linear float RGB [0,1]. Every constant here is documented
 * against the real Pixel 4a / Pixel 8 Pro DNG bursts used to validate it.
 */
object StarStackMath {

    /**
     * Sky-anchored asinh. The 4a city burst settles around beta 170 (black is
     * clamped to 0 because the sky is only ~1.6 sigma above zero); a clean dark
     * stack with sigma ~0.0002 settles around 1000-2000. The upper bound is high
     * on purpose: it is only reachable when the noise floor is genuinely low.
     */
    const val MAX_STRETCH_BETA = 25_000.0
    const val MIN_STRETCH_BETA = 100.0

    /** Display background (0..1) the sky median is mapped to: ~14/255. */
    const val TARGET_SKY = 0.055

    /**
     * The user-facing "sky brightness" control.
     *
     * The stretch is anchored on the sky median, so this slider is the ONE number
     * that decides how dark the background comes out. [DEFAULT_SKY_SLIDER] maps back
     * to [TARGET_SKY] (14/255), so the tuned Pixel 4a / 8 Pro results are unchanged
     * unless the user moves it. Below the default the sky goes black and faint
     * nebulosity is lost; above it the sky lifts and so does the noise.
     */
    const val DEFAULT_SKY_SLIDER = 30
    const val SKY_TARGET_MIN = 0.018
    const val SKY_TARGET_MAX = 0.142

    /** Slider 0..100 -> asinh target for the sky median (0.018 .. 0.142). */
    fun skyTargetForSlider(value: Int): Double {
        val v = value.coerceIn(0, 100) / 100.0
        return SKY_TARGET_MIN + (SKY_TARGET_MAX - SKY_TARGET_MIN) * v
    }

    /** The same target expressed as a 0..255 display level, for the UI chip. */
    fun skyLevelForSlider(value: Int): Int =
        (skyTargetForSlider(value) * 255.0).toInt().coerceIn(0, 255)

    /** Inverse of [skyTargetForSlider], so a stored target can seed the slider. */
    fun sliderForSkyTarget(target: Double): Int {
        val span = SKY_TARGET_MAX - SKY_TARGET_MIN
        if (span <= 0.0) return DEFAULT_SKY_SLIDER
        // roundToInt, not toInt: slicing the float error off 29.999999 gave 29 and
        // broke the round trip for a third of the slider positions.
        val v = ((target - SKY_TARGET_MIN) / span * 100.0).roundToInt()
        return v.coerceIn(0, 100)
    }

    /**
     * `findTransformECC` and the star detector work on a downscaled preview.
     * The linear part of an affine/homography is scale-free, only the translation
     * (and the projective row of a homography) changes when mapped to full res.
     */
    fun scaleAffineToFullRes(m: DoubleArray, scale: Double): DoubleArray {
        require(m.size == 6) { "affine must have 6 elements" }
        val s = if (scale.isFinite() && scale > 0.0) scale else 1.0
        return doubleArrayOf(m[0], m[1], m[2] / s, m[3], m[4], m[5] / s)
    }

    /** S * H * S^-1 for S = diag(scale, scale, 1), normalized to h22 = 1. */
    fun scaleHomographyToFullRes(m: DoubleArray, scale: Double): DoubleArray {
        require(m.size == 9) { "homography must have 9 elements" }
        val s = if (scale.isFinite() && scale > 0.0) scale else 1.0
        val h22 = if (m[8] != 0.0) m[8] else 1.0
        return doubleArrayOf(
            m[0] / h22, m[1] / h22, m[2] / (s * h22),
            m[3] / h22, m[4] / h22, m[5] / (s * h22),
            m[6] * s / h22, m[7] * s / h22, 1.0
        )
    }

    /**
     * Black point at 2.1 sigma below the sky median, clamped at 0.
     *
     * The first attempt used a 2-sigma cut plus a beta capped at 200, which mapped
     * the sky to ~0.20 grey (the grey-sky failure). The fix is NOT a 0.75-sigma
     * cut: that leaves the sky only 1 sigma above black, so the asinh toe maps the
     * noise into a bright, sparkly background and the sky can never be placed
     * where Siril places it. At 2.1 sigma the negative noise troughs are clipped
     * (quiet grain) while the sky median still sits ~2.1 sigma up the curve, which
     * is what [autoBeta] anchors on. Clamping at 0 handles a stack whose sky is
     * fainter than 2.1 sigma (the 4a city set).
     */
    fun blackPoint(median: Double, sd: Double): Double =
        (median - 2.1 * sd).coerceAtLeast(0.0)

    /**
     * Pick the asinh beta that maps the SKY MEDIAN to [target] (~14/255).
     *
     * Anchoring on the median is the fix for the 4a failure: the old solver used
     * the 99.5th percentile, which on a city frame is a streetlight (0.085). That
     * demanded beta ~10000, hit the 200 cap, and left the sky at 5/255 and the
     * stars at 26-76. The median/MAD are sky-dominated, so skyline lights cannot
     * move the result. [blackPoint] is applied first, so the solve is consistent
     * with what [StarStackStages.stretch] actually subtracts.
     */
    fun autoBeta(
        median: Double,
        sigma: Double,
        target: Double = TARGET_SKY,
        minBeta: Double = MIN_STRETCH_BETA,
        maxBeta: Double = MAX_STRETCH_BETA
    ): Double {
        val black = blackPoint(median, sigma)
        if (!median.isFinite() || !black.isFinite() || median <= black + 1e-12) {
            return minBeta
        }
        var lo = minBeta
        var hi = maxBeta
        repeat(60) {
            val mid = (lo * hi).pow(0.5)
            if (asinhValue(median, black, mid) < target) lo = mid else hi = mid
        }
        return ((lo * hi).pow(0.5)).coerceIn(minBeta, maxBeta)
    }

    /** asinh(beta * (x - black) / (1 - black)) / asinh(beta), x clipped at black. */
    fun asinhValue(x: Double, black: Double, beta: Double): Double {
        val denom = (1.0 - black).coerceAtLeast(1e-6)
        val v = ((x - black) / denom).coerceAtLeast(0.0)
        return asinh(beta * v) / asinh(beta)
    }

    /**
     * Multiplicative channel gains that make the star-free background neutral.
     * The middle channel is the reference, so gains are close to 1.0.
     */
    fun neutralGains(backgroundMeans: DoubleArray): DoubleArray {
        require(backgroundMeans.size == 3)
        val safe = backgroundMeans.map { if (it.isFinite() && it > 1e-9) it else 1e-9 }
        val reference = safe[1]
        return DoubleArray(3) { i -> (reference / safe[i]).coerceIn(0.7, 1.45) }
    }

    /**
     * An alignment is usable when ECC is confident and the nearest-neighbour star
     * residual is sub-pixel-ish. The 8 Pro consecutive burst measured 0.43-0.61 px;
     * a wrong star mapping is >1.5 px.
     */
    fun alignmentUsable(cc: Double, medianResidualPx: Double): Boolean =
        cc.isFinite() && cc >= 0.35 &&
            medianResidualPx.isFinite() && medianResidualPx <= 2.0

    /** Winsorizing half-width for the streaming mean, in sigma. */
    fun clipSigmas(stackedFrames: Int): Double = if (stackedFrames < 5) 4.0 else 3.0

    /**
     * Per-frame sky offset normalisation. Clamped so a passing cloud cannot
     * rewrite the whole frame.
     */
    fun photometricOffset(frameMean: Double, referenceMean: Double): Double {
        if (!frameMean.isFinite() || !referenceMean.isFinite()) return 0.0
        return (frameMean - referenceMean).coerceIn(-0.10, 0.10)
    }

    /** Diagnostics text: an affine/homography pair is described by its angle. */
    fun rotationDegrees(m: DoubleArray): Double =
        if (m.size >= 2) Math.toDegrees(kotlin.math.atan2(m[3], m[0])) else 0.0

    /** Natural log of a positive rate, used only by tests/diagnostics. */
    internal fun logRate(value: Double): Double = if (value > 0.0) ln(value) else Double.NEGATIVE_INFINITY
}
