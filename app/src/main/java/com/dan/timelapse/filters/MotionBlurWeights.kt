package com.dan.timelapse.filters

import kotlin.math.pow

/**
 * Weight curve shared by Motion Blur's windowed and endless filters.
 *
 * Blend weight 0 must stay pixel-identical to plain Average (flat weights), and
 * 100 must put all weight on the newest frame. Between them the decay is smooth
 * (no integer floor dead zones) and matches the "gentle at 25-50, steep at
 * 60-85" feel of a motion trail:
 *
 *     r = 1 - (weight / 100)^1.6
 *     age k weight = r^k / sum(r^0 .. r^(N-1))
 *
 * At weight 50 the 10-frame profile is roughly 34%, 22%, 15%, 10%, 7%, 5%, ...
 * rather than one heavy newest frame over a flat shelf.
 */
object MotionBlurWeights {
    private const val CURVE_EXPONENT = 1.6

    /** Decay factor r in [0, 1]; bias 0 -> 1 (flat), 100 -> 0 (newest only). */
    fun decayFactor(weightPercent: Int): Double {
        val x = weightPercent.coerceIn(0, 100) / 100.0
        return 1.0 - x.pow(CURVE_EXPONENT)
    }

    /** Relative weight r^age of a frame `age` frames behind the newest. */
    fun weightForAge(decay: Double, age: Int): Double {
        val d = decay.coerceIn(0.0, 1.0)
        if (age <= 0) return 1.0
        if (d >= 1.0) return 1.0
        if (d <= 0.0) return 0.0
        return d.pow(age)
    }

    /** Sum of r^0 .. r^(N-1); equals N at decay 1 (flat average). */
    fun finiteWeightSum(decay: Double, windowSize: Int): Double {
        val n = windowSize.coerceAtLeast(1)
        val d = decay.coerceIn(0.0, 1.0)
        if (d >= 1.0) return n.toDouble()
        if (d <= 0.0) return 1.0
        return (1.0 - d.pow(n)) / (1.0 - d)
    }
}
