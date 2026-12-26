package com.dan.timelapse.deepsky

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rotation/scale/translation-invariant star constellation matching.
 *
 * The fast phase-correlation + nearest-neighbour path works while the field
 * rotation is small. A full 90-minute DNG burst rotates ~20 degrees, which moves
 * corner stars by hundreds of pixels and defeats a translation initial guess.
 * This matcher hashes triangles by their two side ratios (the classic Astroalign
 * / Astrometry.net invariant), so a rotated field maps to the same hashes.
 *
 * Pure Kotlin: no OpenCV types, so the geometry is unit-tested on the JVM.
 */
object StarTriangleMatcher {

    /** Brightest stars the matcher searches; shared with SessionSegmenter's overlap check. */
    const val MAX_STARS = 30
    private const val BIN = 0.02
    private const val BIN_COUNT = 1000
    private const val MAX_EVALUATED = 40_000
    private const val INLIER_RADIUS = 3.0
    private const val MIN_INLIERS = 6

    data class StarPos(val x: Double, val y: Double)

    /** A matched similarity plus the evidence that accepted it. */
    data class Match(
        val model: DoubleArray,
        val inliers: Int,
        val residualPx: Double
    )

    /** Returns a 2x3 [a,b,tx,c,d,ty] similarity mapping current -> reference. */
    fun match(reference: List<StarPos>, current: List<StarPos>): DoubleArray? =
        matchDetailed(reference, current)?.model

    /**
     * Same search as [match], but also returns the inlier count and median residual.
     * Session segmentation needs both to decide whether two adjacent frames belong
     * to the same continuous run.
     */
    fun matchDetailed(reference: List<StarPos>, current: List<StarPos>): Match? {
        if (reference.size < 6 || current.size < 6) return null
        val ref = reference.take(MAX_STARS)
        val cur = current.take(MAX_STARS)
        val refMap = HashMap<Int, MutableList<Triangle>>(ref.size * ref.size)
        for (tri in triangles(ref)) {
            refMap.getOrPut(key(tri.r1, tri.r2, tri.orient)) { ArrayList(2) }.add(tri)
        }
        val requiredInliers = max(
            MIN_INLIERS,
            kotlin.math.ceil(min(ref.size, cur.size) * 0.50).toInt()
        )
        var best: Candidate? = null
        var evaluated = 0
        outer@ for (ct in triangles(cur)) {
            val q1 = (ct.r1 / BIN).toInt()
            val q2 = (ct.r2 / BIN).toInt()
            for (d1 in -1..1) {
                for (d2 in -1..1) {
                    val bucket = refMap[key(
                        (q1 + d1) * BIN, (q2 + d2) * BIN, ct.orient
                    )] ?: continue
                    for (rt in bucket) {
                        if (rt.orient != ct.orient) continue
                        val model = similarityFromTriangles(cur, ref, ct, rt) ?: continue
                        val score = score(model, cur, ref)
                        if (score.inliers >= requiredInliers &&
                            score.residual <= 2.0 &&
                            (best == null || score.inliers > best!!.inliers ||
                                (score.inliers == best!!.inliers && score.residual < best!!.residual))
                        ) {
                            best = Candidate(model, score.inliers, score.residual)
                        }
                        evaluated++
                        if (evaluated >= MAX_EVALUATED) break@outer
                        val currentBest = best
                        if (currentBest != null && currentBest.inliers >= ref.size * 0.85) {
                            break@outer
                        }
                    }
                }
            }
        }
        val candidate = best ?: return null
        // Refine on every matched pair, not just the seed triangle. Keep the
        // refined model only if it still explains at least half the field; a
        // chance seed can otherwise drift into a worse fit.
        val refined = refine(candidate.model, cur, ref)
        if (refined != null) {
            val refinedScore = score(refined, cur, ref)
            if (refinedScore.inliers >= requiredInliers && refinedScore.residual <= 2.0) {
                return Match(refined, refinedScore.inliers, refinedScore.residual)
            }
        }
        return Match(candidate.model, candidate.inliers, candidate.residual)
    }

    private data class Triangle(
        val a: Int,
        val b: Int,
        val c: Int,
        val r1: Double,
        val r2: Double,
        val orient: Int
    )

    private data class Candidate(
        val model: DoubleArray,
        val inliers: Int,
        val residual: Double
    )

    private data class Score(val inliers: Int, val residual: Double)

    /**
     * Enumerate triangles and canonicalise their vertices by the opposite side
     * length. Two similar triangles then have a 1:1 vertex correspondence.
     */
    private fun triangles(points: List<StarPos>): List<Triangle> {
        val output = ArrayList<Triangle>((points.size * (points.size - 1) * (points.size - 2)) / 6)
        for (i in 0 until points.size - 2) {
            for (j in i + 1 until points.size - 1) {
                for (k in j + 1 until points.size) {
                    val p0 = points[i]
                    val p1 = points[j]
                    val p2 = points[k]
                    val d01 = dist2(p0, p1)
                    val d12 = dist2(p1, p2)
                    val d20 = dist2(p2, p0)
                    if (d01 < 9.0 || d12 < 9.0 || d20 < 9.0) continue
                    val opp = doubleArrayOf(d12, d20, d01) // opposite i, j, k
                    val order = intArrayOf(0, 1, 2).sortedBy { opp[it] }
                    val longest = opp[order[2]]
                    val middle = opp[order[1]]
                    val shortest = opp[order[0]]
                    // Reject nearly collinear triangles: their ratios are unstable.
                    if (area2(p0, p1, p2) < 0.02 * longest) continue
                    val v0 = order[0]
                    val v1 = order[1]
                    val v2 = order[2]
                    val orient = if (cross(
                            point(points, i, j, k, v0),
                            point(points, i, j, k, v1),
                            point(points, i, j, k, v2)
                        ) >= 0.0
                    ) 1 else -1
                    output.add(
                        Triangle(
                            index(i, j, k, v0),
                            index(i, j, k, v1),
                            index(i, j, k, v2),
                            sqrt(shortest / longest),
                            sqrt(middle / longest),
                            orient
                        )
                    )
                }
            }
        }
        return output
    }

    private fun index(i: Int, j: Int, k: Int, which: Int): Int = when (which) {
        0 -> i
        1 -> j
        else -> k
    }

    private fun point(points: List<StarPos>, i: Int, j: Int, k: Int, which: Int): StarPos =
        points[index(i, j, k, which)]

    private fun key(r1: Double, r2: Double, orient: Int): Int {
        val q1 = (r1 / BIN).toInt().coerceIn(0, BIN_COUNT - 1)
        val q2 = (r2 / BIN).toInt().coerceIn(0, BIN_COUNT - 1)
        return (q1 * BIN_COUNT + q2) * 2 + if (orient > 0) 1 else 0
    }

    private fun similarityFromTriangles(
        cur: List<StarPos>,
        ref: List<StarPos>,
        ct: Triangle,
        rt: Triangle
    ): DoubleArray? {
        val src = listOf(cur[ct.a], cur[ct.b], cur[ct.c])
        val dst = listOf(ref[rt.a], ref[rt.b], ref[rt.c])
        return similarity(src, dst)
    }

    /**
     * Least-squares similarity z_dst = a*z_src + b in complex form.
     * Three points overdetermine the four real degrees of freedom.
     */
    private fun similarity(src: List<StarPos>, dst: List<StarPos>): DoubleArray? {
        if (src.size != dst.size || src.size < 3) return null
        val n = src.size
        var msx = 0.0
        var msy = 0.0
        var mdx = 0.0
        var mdy = 0.0
        for (i in 0 until n) {
            msx += src[i].x
            msy += src[i].y
            mdx += dst[i].x
            mdy += dst[i].y
        }
        msx /= n
        msy /= n
        mdx /= n
        mdy /= n
        var numRe = 0.0
        var numIm = 0.0
        var den = 0.0
        for (i in 0 until n) {
            val sx = src[i].x - msx
            val sy = src[i].y - msy
            val dx = dst[i].x - mdx
            val dy = dst[i].y - mdy
            // conj(s) * d = (sx - i sy)(dx + i dy) = (sx*dx + sy*dy) + i(sx*dy - sy*dx)
            numRe += sx * dx + sy * dy
            numIm += sx * dy - sy * dx
            den += sx * sx + sy * sy
        }
        if (den < 1e-6) return null
        val aRe = numRe / den
        val aIm = numIm / den
        val scale = hypot(aRe, aIm)
        if (scale < 0.2 || scale > 5.0) return null
        val bRe = mdx - (aRe * msx - aIm * msy)
        val bIm = mdy - (aIm * msx + aRe * msy)
        // z_dst = a*z_src + b  =>  x' = aRe*x - aIm*y + bRe, y' = aIm*x + aRe*y + bIm
        return doubleArrayOf(aRe, -aIm, bRe, aIm, aRe, bIm)
    }

    private fun score(model: DoubleArray, cur: List<StarPos>, ref: List<StarPos>): Score {
        val used = BooleanArray(ref.size)
        var inliers = 0
        val residuals = DoubleArray(cur.size)
        for (i in cur.indices) {
            val p = apply(model, cur[i])
            var best = -1
            var bestD2 = INLIER_RADIUS * INLIER_RADIUS
            for (j in ref.indices) {
                if (used[j]) continue
                val dx = ref[j].x - p.x
                val dy = ref[j].y - p.y
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    best = j
                }
            }
            if (best >= 0) {
                used[best] = true
                residuals[inliers++] = sqrt(bestD2)
            }
        }
        if (inliers == 0) return Score(0, Double.POSITIVE_INFINITY)
        val sorted = residuals.copyOf(inliers)
        sorted.sort()
        return Score(inliers, sorted[inliers / 2])
    }

    private fun refine(model: DoubleArray, cur: List<StarPos>, ref: List<StarPos>): DoubleArray? {
        val used = BooleanArray(ref.size)
        val src = ArrayList<StarPos>()
        val dst = ArrayList<StarPos>()
        for (p in cur) {
            val q = apply(model, p)
            var best = -1
            var bestD2 = INLIER_RADIUS * INLIER_RADIUS
            for (j in ref.indices) {
                if (used[j]) continue
                val dx = ref[j].x - q.x
                val dy = ref[j].y - q.y
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    best = j
                }
            }
            if (best >= 0) {
                used[best] = true
                src.add(p)
                dst.add(ref[best])
            }
        }
        if (src.size < MIN_INLIERS) return null
        return similarity(src, dst)
    }

    fun apply(model: DoubleArray, p: StarPos): StarPos =
        StarPos(
            model[0] * p.x + model[1] * p.y + model[2],
            model[3] * p.x + model[4] * p.y + model[5]
        )

    /** Rotation angle of a similarity, degrees. */
    fun rotationDegrees(model: DoubleArray): Double =
        Math.toDegrees(atan2(model[3], model[0]))

    private fun dist2(a: StarPos, b: StarPos): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    private fun area2(a: StarPos, b: StarPos, c: StarPos): Double =
        abs(cross(a, b, c))

    private fun cross(a: StarPos, b: StarPos, c: StarPos): Double =
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
}
