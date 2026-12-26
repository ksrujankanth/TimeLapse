package com.dan.timelapse.deepsky

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/**
 * Splits an uncurated overnight folder into continuous, stackable runs.
 *
 * Pure Kotlin: the Android side supplies one [SessionObservation] per frame
 * (EXIF metadata + star quality + detected star positions) and this object only
 * does geometry. That keeps the whole segmentation policy JVM-testable.
 *
 * The rules are deliberately conservative:
 *  1. Never mix RAW/JPEG, sizes, exposures or ISOs in one group.
 *  2. Drop setup/cloudy/shaken frames before pairing.
 *  3. Remove stationary terrestrial lights (streetlights) before matching; they do
 *     not move with the sky and would otherwise pull the triangle matcher off.
 *  4. Split a run on a re-aim (poor pair match), a capture gap, more than 12
 *     degrees of field rotation from the run's temporal midpoint, or when a frame
 *     no longer shares half of its brightest stars with that midpoint anchor
 *     (adjacent-pair matching alone lets a long pan drift out of one field).
 */
object SessionSegmenter {

    const val MIN_STARS = 10
    const val MAX_FWHM_RATIO = 1.4
    const val MAX_ECCENTRICITY = 0.35
    const val MAX_SKY_RATIO = 1.35
    const val MIN_INLIERS = 8
    const val MAX_RESIDUAL_PX = 3.0
    const val GAP_FACTOR = 5.0
    const val MAX_ROTATION_DEG = 12.0
    private const val INLIER_RADIUS_PX = 3.0
    private const val MIN_OVERLAP_FRACTION = 0.5

    data class Meta(
        val index: Int,
        val timestampMs: Long,
        val exposureNs: Long,
        val iso: Int,
        val width: Int,
        val height: Int,
        val isRaw: Boolean
    )

    data class Quality(
        val starCount: Int,
        val fwhmPx: Double,
        val eccentricity: Double,
        val skyMedian: Double
    )

    data class Observation(
        val meta: Meta,
        val quality: Quality,
        val stars: List<StarTriangleMatcher.StarPos>
    )

    data class Run(
        val frames: List<Int>,
        val startMs: Long,
        val endMs: Long,
        val integrationMs: Long,
        val rotationDeg: Double,
        /** Metadata group (format/size/exposure/ISO) this run belongs to. */
        val groupId: Int = 0
    ) {
        val frameCount: Int get() = frames.size
    }

    data class Plan(
        val runs: List<Run>,
        val dropped: Map<Int, String>,
        val groups: Int
    ) {
        val longest: Run? get() = runs.maxByOrNull { it.integrationMs }
    }

    private data class GroupKey(
        val isRaw: Boolean,
        val width: Int,
        val height: Int,
        val exposureNs: Long,
        val iso: Int
    )

    fun segment(observations: List<Observation>): Plan {
        val dropped = LinkedHashMap<Int, String>()
        val groups = observations.groupBy {
            GroupKey(
                isRaw = it.meta.isRaw,
                width = it.meta.width,
                height = it.meta.height,
                exposureNs = it.meta.exposureNs,
                iso = it.meta.iso
            )
        }
        val runs = ArrayList<Run>()
        var groupId = 0
        for ((_, group) in groups) {
            val gated = gate(group, dropped)
            if (gated.size >= 2) {
                for (run in buildRuns(gated)) runs.add(run.copy(groupId = groupId))
            }
            groupId++
        }
        return Plan(runs, dropped, groups.size)
    }

    /**
     * Drop frames that cannot contribute: too few stars (setup/cloud), outliers in
     * size (clouds/defocus), trailing (eccentricity) or a bright sky (twilight).
     * The thresholds are relative to the group so a faint city burst and a dark-sky
     * burst are each judged against their own best frame.
     */
    private fun gate(
        group: List<Observation>,
        dropped: MutableMap<Int, String>
    ): List<Observation> {
        val withStars = group.filter { it.quality.starCount >= MIN_STARS }
        if (withStars.isEmpty()) {
            for (o in group) dropped[o.meta.index] = "too few stars"
            return emptyList()
        }
        val bestFwhm = withStars.minOf { it.quality.fwhmPx }.coerceAtLeast(0.1)
        val skies = withStars.map { it.quality.skyMedian }.filter { it > 0.0 }
        val medianSky = if (skies.isEmpty()) 0.0 else median(skies)

        val kept = ArrayList<Observation>(withStars.size)
        for (o in withStars) {
            val q = o.quality
            when {
                q.fwhmPx > bestFwhm * MAX_FWHM_RATIO ->
                    dropped[o.meta.index] = "soft (fwhm ${"%.2f".format(q.fwhmPx)})"
                q.eccentricity > MAX_ECCENTRICITY ->
                    dropped[o.meta.index] = "trailed (ecc ${"%.2f".format(q.eccentricity)})"
                medianSky > 0.0 && q.skyMedian > medianSky * MAX_SKY_RATIO ->
                    dropped[o.meta.index] = "bright sky"
                else -> kept.add(o)
            }
        }
        return kept.sortedWith(
            compareBy({ it.meta.timestampMs }, { it.meta.index })
        )
    }

    /**
     * Remove point sources that do not move with the field.
     *
     * Only attempted when the median displacement between consecutive frames is at
     * least 2 px (otherwise "fixed" and "sky" are indistinguishable). A mutual
     * nearest-neighbour pair whose displacement is under 0.5 px is a streetlight or
     * a reflection: it is removed from BOTH frames before the triangle matcher runs.
     */
    fun removeStationaryLights(
        previous: List<StarTriangleMatcher.StarPos>,
        current: List<StarTriangleMatcher.StarPos>
    ): Pair<List<StarTriangleMatcher.StarPos>, List<StarTriangleMatcher.StarPos>> {
        if (previous.size < 6 || current.size < 6) return previous to current
        data class Pair(val a: Int, val b: Int, val dx: Double, val dy: Double)
        val radius = 6.0
        val r2 = radius * radius
        val bestForB = IntArray(current.size) { -1 }
        val bestDistB = DoubleArray(current.size) { Double.MAX_VALUE }
        for (bi in current.indices) {
            val cx = current[bi].x
            val cy = current[bi].y
            for (ai in previous.indices) {
                val dx = cx - previous[ai].x
                val dy = cy - previous[ai].y
                val d2 = dx * dx + dy * dy
                if (d2 < bestDistB[bi] && d2 <= r2) {
                    bestDistB[bi] = d2
                    bestForB[bi] = ai
                }
            }
        }
        val pairs = ArrayList<Pair>()
        val usedA = HashSet<Int>()
        for (bi in current.indices) {
            val ai = bestForB[bi]
            if (ai < 0) continue
            // Mutual nearest neighbour: `ai` must also pick `bi`.
            var nearestB = -1
            var nearestD2 = Double.MAX_VALUE
            for (bj in current.indices) {
                val dx = current[bj].x - previous[ai].x
                val dy = current[bj].y - previous[ai].y
                val d2 = dx * dx + dy * dy
                if (d2 < nearestD2) {
                    nearestD2 = d2
                    nearestB = bj
                }
            }
            if (nearestB != bi || !usedA.add(ai)) continue
            pairs.add(Pair(ai, bi, current[bi].x - previous[ai].x, current[bi].y - previous[ai].y))
        }
        if (pairs.size < 3) return previous to current
        val medianDx = median(pairs.map { it.dx })
        val medianDy = median(pairs.map { it.dy })
        if (hypot(medianDx, medianDy) < 2.0) return previous to current

        val fixedA = HashSet<Int>()
        val fixedB = HashSet<Int>()
        for (p in pairs) {
            if (hypot(p.dx, p.dy) < 0.5) {
                fixedA.add(p.a)
                fixedB.add(p.b)
            }
        }
        // If most of the field looks "fixed", the assumption is wrong (no drift);
        // removing it would throw away the stars.
        if (fixedA.size > previous.size / 3) return previous to current
        return previous.filterIndexed { i, _ -> i !in fixedA } to
            current.filterIndexed { i, _ -> i !in fixedB }
    }

    private fun buildRuns(gated: List<Observation>): List<Run> {
        if (gated.size < 2) return emptyList()
        val intervals = gated.zipWithNext { a, b ->
            b.meta.timestampMs - a.meta.timestampMs
        }.filter { it > 0 }
        val medianInterval = if (intervals.isEmpty()) 0L
        else median(intervals.map { it.toDouble() }).toLong().coerceAtLeast(1L)

        val runs = ArrayList<Run>()
        var start = 0
        val cumulative = DoubleArray(gated.size)
        // Frame i -> run-start similarity, composed from adjacent pair matches.
        // Used to verify that every member still overlaps the run's temporal
        // midpoint, not merely its immediate neighbour.
        val transforms = Array<DoubleArray?>(gated.size) { null }
        transforms[0] = StarMosaicMath.identity()
        for (i in 1 until gated.size) {
            val previous = gated[i - 1]
            val current = gated[i]
            var split = false
            val gap = current.meta.timestampMs - previous.meta.timestampMs
            if (medianInterval > 0 && gap > medianInterval * GAP_FACTOR) {
                split = true
            }
            if (!split) {
                val (a, b) = removeStationaryLights(previous.stars, current.stars)
                val match = StarTriangleMatcher.matchDetailed(a, b)
                if (match == null ||
                    match.inliers < MIN_INLIERS ||
                    match.residualPx > MAX_RESIDUAL_PX
                ) {
                    split = true
                } else {
                    val previousTransform = transforms[i - 1] ?: StarMosaicMath.identity()
                    val currentTransform = StarMosaicMath.compose(previousTransform, match.model)
                    transforms[i] = currentTransform
                    val angle = Math.toDegrees(atan2(match.model[3], match.model[0]))
                    cumulative[i] = cumulative[i - 1] + angle
                    // The anchor moves as the run grows: every member must share
                    // enough stars with the temporal midpoint that the stacker can
                    // align it to the run's single reference frame. Adjacent-pair
                    // matching alone lets a long pan/rotation stay one run even when
                    // its first and last frames have no overlap.
                    val anchor = (start + i) / 2
                    var maxDeviation = 0.0
                    for (k in start..i) {
                        maxDeviation = max(maxDeviation, abs(cumulative[k] - cumulative[anchor]))
                    }
                    if (maxDeviation > MAX_ROTATION_DEG) {
                        split = true
                    } else {
                        val anchorTransform = transforms[anchor]
                        val inverseAnchor = anchorTransform?.let { StarMosaicMath.invert(it) }
                        if (inverseAnchor == null) {
                            split = true
                        } else {
                            val currentToAnchor =
                                StarMosaicMath.compose(inverseAnchor, currentTransform)
                            val (inliers, residual) = overlapScore(
                                gated[anchor].stars,
                                current.stars,
                                currentToAnchor
                            )
                            val required = max(
                                MIN_INLIERS,
                                kotlin.math.ceil(
                                    minOf(
                                        gated[anchor].stars.size.coerceAtMost(StarTriangleMatcher.MAX_STARS),
                                        current.stars.size.coerceAtMost(StarTriangleMatcher.MAX_STARS)
                                    ) * MIN_OVERLAP_FRACTION
                                ).toInt()
                            )
                            if (inliers < required || residual > MAX_RESIDUAL_PX) {
                                split = true
                            }
                        }
                    }
                }
            }
            if (split) {
                if (i - start >= 2) runs.add(makeRun(gated, start, i - 1, cumulative))
                start = i
                cumulative[i] = 0.0
                transforms[i] = StarMosaicMath.identity()
            }
        }
        if (gated.size - start >= 2) {
            runs.add(makeRun(gated, start, gated.size - 1, cumulative))
        }
        return runs
    }

    /**
     * Count current stars that land within [INLIER_RADIUS_PX] of an anchor star
     * after [currentToAnchor], and return the median residual. Mirrors the
     * matcher's scoring without rerunning the triangle search.
     */
    private fun overlapScore(
        anchor: List<StarTriangleMatcher.StarPos>,
        current: List<StarTriangleMatcher.StarPos>,
        currentToAnchor: DoubleArray
    ): Pair<Int, Double> {
        if (anchor.isEmpty() || current.isEmpty()) {
            return 0 to Double.POSITIVE_INFINITY
        }
        // Mirror StarTriangleMatcher: it only searches the brightest MAX_STARS.
        val reference = anchor.take(StarTriangleMatcher.MAX_STARS)
        val candidate = current.take(StarTriangleMatcher.MAX_STARS)
        val used = BooleanArray(reference.size)
        val residuals = DoubleArray(candidate.size)
        var inliers = 0
        for (star in candidate) {
            val p = StarTriangleMatcher.apply(currentToAnchor, star)
            var best = -1
            var bestD2 = INLIER_RADIUS_PX * INLIER_RADIUS_PX
            for (j in reference.indices) {
                if (used[j]) continue
                val dx = reference[j].x - p.x
                val dy = reference[j].y - p.y
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    best = j
                }
            }
            if (best >= 0) {
                used[best] = true
                residuals[inliers++] = kotlin.math.sqrt(bestD2)
            }
        }
        if (inliers == 0) return 0 to Double.POSITIVE_INFINITY
        val sorted = residuals.copyOf(inliers)
        sorted.sort()
        return inliers to sorted[inliers / 2]
    }

    private fun makeRun(
        frames: List<Observation>,
        start: Int,
        end: Int,
        cumulative: DoubleArray
    ): Run {
        val slice = frames.subList(start, end + 1)
        val exposureSum = slice.sumOf { it.meta.exposureNs }
        val span = (slice.last().meta.timestampMs - slice.first().meta.timestampMs)
            .coerceAtLeast(0L)
        val integration = if (exposureSum > 0) exposureSum / 1_000_000L else span
        val anchor = (start + end) / 2
        var rotation = 0.0
        for (k in start..end) {
            rotation = max(rotation, abs(cumulative[k] - cumulative[anchor]))
        }
        return Run(
            frames = slice.map { it.meta.index },
            startMs = slice.first().meta.timestampMs,
            endMs = slice.last().meta.timestampMs,
            integrationMs = integration,
            rotationDeg = rotation
        )
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid]
        else 0.5 * (sorted[mid - 1] + sorted[mid])
    }
}
