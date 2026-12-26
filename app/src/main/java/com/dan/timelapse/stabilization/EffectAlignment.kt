package com.dan.timelapse.stabilization

/**
 * Alignment choice for Light Trails.
 *
 * OFF keeps the historical per-pixel max over raw frames. SCENE locks the
 * correction to the landscape; STARS locks it to the star field so stars stay
 * sharp while the foreground drifts. Both alignment modes reuse the same
 * two-pass tracker and crop-to-fill plan as external stabilization.
 */
enum class LightTrailsAlignTarget {
    OFF,
    SCENE,
    STARS
}
