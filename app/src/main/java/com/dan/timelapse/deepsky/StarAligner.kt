package com.dan.timelapse.deepsky

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video

/**
 * Constellation registration on Gaussian star maps.
 *
 * Phase correlation supplies a translation initial guess; ECC then refines a
 * 6-DOF affine. When the affine residual is not sub-pixel (or the user is stacking
 * more than 15 frames), a RANSAC homography is fitted to the matched star pairs and
 * kept only if it measurably tightens the corners.
 *
 * `findTransformECC(template, input)` returns a warp from template -> input, so the
 * matrix is inverted before it is used to bring a frame ONTO the reference.
 */
data class StarAlignResult(
    val matrix: Mat,
    val homography: Boolean,
    val cc: Double,
    val residualPx: Double
)

object StarAligner {

    private const val TAG = "StarAligner"

    fun align(
        refMap: Mat,
        curMap: Mat,
        refPoints: Array<Point>,
        curPoints: Array<Point>,
        preferHomography: Boolean
    ): StarAlignResult? {
        if (refMap.empty() || curMap.empty() || refPoints.size < 4 || curPoints.size < 4) return null
        val phase = try {
            Imgproc.phaseCorrelate(refMap, curMap)
        } catch (e: Exception) {
            Point(0.0, 0.0)
        }
        // Constellation registration first: phase correlation supplies the
        // correspondence, RANSAC fits a similarity from the matched star pairs.
        // This is ~milliseconds, versus 25-50 s per frame for full ECC on device.
        var pointBest: StarAlignResult? = null
        for (init in listOf(phase, Point(-phase.x, -phase.y))) {
            val candidate = alignByPoints(refPoints, curPoints, init) ?: continue
            val best = pointBest
            if (best == null || candidate.residualPx < best.residualPx ||
                (candidate.residualPx == best.residualPx && candidate.cc > best.cc)
            ) {
                best?.matrix?.release()
                pointBest = candidate
            } else {
                candidate.matrix.release()
            }
            val current = pointBest
            if (current != null && current.residualPx <= 0.5 && current.cc >= 0.7) break
        }
        val points = pointBest
        if (points != null && points.residualPx <= 1.2 && points.cc >= 0.5) {
            if (preferHomography && points.residualPx > 0.6) {
                val h = refineHomography(points.matrix, refPoints, curPoints)
                if (h != null && h.residualPx < points.residualPx * 0.9 && h.residualPx <= 1.5) {
                    points.matrix.release()
                    return h
                }
                h?.matrix?.release()
            }
            return points
        }

        // A long burst can rotate the field far beyond the translation capture
        // range. Try rotation-invariant triangle matching before the expensive
        // ECC fallback; it needs no initial guess.
        val triangleStart = System.currentTimeMillis()
        val triangleModel = StarTriangleMatcher.match(
            refPoints.map { StarTriangleMatcher.StarPos(it.x, it.y) },
            curPoints.map { StarTriangleMatcher.StarPos(it.x, it.y) }
        )
        if (triangleModel != null) {
            val m = Mat(2, 3, CvType.CV_32F)
            m.put(0, 0, *triangleModel)
            val residual = medianResidual(refPoints, curPoints, m, false)
            if (residual <= 2.0) {
                pointBest?.matrix?.release()
                android.util.Log.i(
                    TAG,
                    "triangle match: residual=${"%.2f".format(residual)} px, " +
                        "rotation=${"%.1f".format(StarTriangleMatcher.rotationDegrees(triangleModel))} deg, " +
                        "${System.currentTimeMillis() - triangleStart} ms"
                )
                return StarAlignResult(m, false, 0.9, residual)
            }
            m.release()
        }

        // Fallback: ECC affine, initialized from the point fit when one exists.
        var affineBest = pointBest
        val eccInitials = if (points != null) {
            listOf(
                Point(points.matrix.get(0, 2)[0], points.matrix.get(1, 2)[0]),
                Point(-phase.x, -phase.y)
            )
        } else {
            listOf(phase, Point(-phase.x, -phase.y))
        }
        for (init in eccInitials) {
            val candidate = alignAffine(refMap, curMap, refPoints, curPoints, init) ?: continue
            val best = affineBest
            if (best == null || candidate.residualPx < best.residualPx) {
                if (best !== pointBest) best?.matrix?.release()
                affineBest = candidate
            } else {
                candidate.matrix.release()
            }
            val current = affineBest
            if (current != null && current.residualPx <= 0.45) break
        }
        val affine = affineBest ?: return null
        if (affine !== pointBest && pointBest != null) pointBest.matrix.release()
        if (!preferHomography && affine.residualPx <= 0.75) return affine

        val homography = refineHomography(affine.matrix, refPoints, curPoints)
        if (homography != null &&
            homography.residualPx < affine.residualPx * 0.9 &&
            homography.residualPx <= 1.5
        ) {
            affine.matrix.release()
            return homography
        }
        homography?.matrix?.release()
        return affine
    }

    /**
     * Match the current stars to the reference after the phase-correlation shift
     * and fit a similarity (rotation + uniform scale + translation) with RANSAC.
     */
    private fun alignByPoints(
        refPoints: Array<Point>,
        curPoints: Array<Point>,
        shift: Point
    ): StarAlignResult? {
        val used = BooleanArray(refPoints.size)
        val src = ArrayList<Point>(curPoints.size)
        val dst = ArrayList<Point>(curPoints.size)
        for (cur in curPoints) {
            val tx = cur.x + shift.x
            val ty = cur.y + shift.y
            var best = -1
            var bestD2 = 6.0 * 6.0
            for (j in refPoints.indices) {
                if (used[j]) continue
                val dx = refPoints[j].x - tx
                val dy = refPoints[j].y - ty
                val d2 = dx * dx + dy * dy
                if (d2 < bestD2) {
                    bestD2 = d2
                    best = j
                }
            }
            if (best >= 0) {
                used[best] = true
                src.add(cur)
                dst.add(refPoints[best])
            }
        }
        if (src.size < 6) return null
        val srcMat = MatOfPoint2f(*src.toTypedArray())
        val dstMat = MatOfPoint2f(*dst.toTypedArray())
        val inliers = Mat()
        val model = Mat()
        try {
            val estimate = Calib3d.estimateAffinePartial2D(
                srcMat, dstMat, inliers, Calib3d.RANSAC, 1.5
            ) ?: return null
            if (estimate.empty()) {
                estimate.release()
                return null
            }
            estimate.convertTo(model, CvType.CV_32F)
            estimate.release()
            val residual = medianResidual(refPoints, curPoints, model, false)
            val inlierCount = Core.countNonZero(inliers)
            val cc = inlierCount.toDouble() / src.size.coerceAtLeast(1)
            return StarAlignResult(model.clone(), false, cc, residual)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "point alignment failed", e)
            return null
        } finally {
            model.release()
            inliers.release()
            dstMat.release()
            srcMat.release()
        }
    }

    private fun alignAffine(
        refMap: Mat,
        curMap: Mat,
        refPoints: Array<Point>,
        curPoints: Array<Point>,
        initial: Point
    ): StarAlignResult? {
        val warp = Mat(2, 3, CvType.CV_32F)
        val inverse = Mat()
        return try {
            warp.put(
                0, 0,
                1.0, 0.0, initial.x,
                0.0, 1.0, initial.y
            )
            val criteria = TermCriteria(
                TermCriteria.EPS + TermCriteria.COUNT, 120, 1e-5
            )
            val cc = try {
                Video.findTransformECC(
                    refMap, curMap, warp, Video.MOTION_AFFINE, criteria, Mat(), 5
                )
            } catch (e: Exception) {
                android.util.Log.w(TAG, "ECC affine failed", e)
                return null
            }
            Imgproc.invertAffineTransform(warp, inverse)
            val residual = medianResidual(refPoints, curPoints, inverse, false)
            StarAlignResult(inverse.clone(), false, cc, residual)
        } finally {
            warp.release()
            inverse.release()
        }
    }

    private fun refineHomography(
        affine: Mat,
        refPoints: Array<Point>,
        curPoints: Array<Point>
    ): StarAlignResult? {
        val src = MatOfPoint2f()
        val dst = MatOfPoint2f()
        val h = Mat()
        try {
            val srcList = ArrayList<Point>()
            val dstList = ArrayList<Point>()
            for (i in curPoints.indices) {
                val transformed = transformPoint(curPoints[i], affine, false)
                var best = -1
                var bestDist = 3.0
                for (j in refPoints.indices) {
                    val d = Math.hypot(refPoints[j].x - transformed.x, refPoints[j].y - transformed.y)
                    if (d < bestDist) {
                        bestDist = d
                        best = j
                    }
                }
                if (best >= 0) {
                    srcList.add(curPoints[i])
                    dstList.add(refPoints[best])
                }
            }
            if (srcList.size < 6) return null
            src.fromList(srcList)
            dst.fromList(dstList)
            val result = Calib3d.findHomography(src, dst, Calib3d.RANSAC, 1.5) ?: return null
            if (result.empty()) {
                result.release()
                return null
            }
            result.copyTo(h)
            result.release()
            if (h.rows() != 3 || h.cols() != 3) return null
            // Normalise h22 so the scale terms are comparable.
            val h22 = h.get(2, 2)[0]
            if (h22 == 0.0) return null
            val data = DoubleArray(9)
            var k = 0
            for (r in 0 until 3) for (c in 0 until 3) data[k++] = h.get(r, c)[0] / h22
            val normal = Mat(3, 3, CvType.CV_32F)
            normal.put(0, 0, *data)
            val residual = medianResidual(refPoints, curPoints, normal, true)
            val cc = 1.0 // homography is a geometric fit; ECC cc is not defined here
            return StarAlignResult(normal, true, cc, residual)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "homography refinement failed", e)
            return null
        } finally {
            h.release()
            dst.release()
            src.release()
        }
    }

    /** Median nearest-neighbour residual after transforming current points. */
    fun medianResidual(
        refPoints: Array<Point>,
        curPoints: Array<Point>,
        matrix: Mat,
        homography: Boolean
    ): Double {
        if (refPoints.isEmpty() || curPoints.isEmpty()) return Double.POSITIVE_INFINITY
        val distances = ArrayList<Double>(refPoints.size)
        for (ref in refPoints) {
            var best = Double.POSITIVE_INFINITY
            for (cur in curPoints) {
                val p = transformPoint(cur, matrix, homography)
                val d = Math.hypot(ref.x - p.x, ref.y - p.y)
                if (d < best) best = d
            }
            if (best.isFinite()) distances.add(best)
        }
        if (distances.isEmpty()) return Double.POSITIVE_INFINITY
        distances.sort()
        return distances[distances.size / 2]
    }

    fun transformPoint(p: Point, m: Mat, homography: Boolean): Point {
        return if (homography) {
            val x = m.get(0, 0)[0] * p.x + m.get(0, 1)[0] * p.y + m.get(0, 2)[0]
            val y = m.get(1, 0)[0] * p.x + m.get(1, 1)[0] * p.y + m.get(1, 2)[0]
            val w = m.get(2, 0)[0] * p.x + m.get(2, 1)[0] * p.y + m.get(2, 2)[0]
            if (w == 0.0) Point(x, y) else Point(x / w, y / w)
        } else {
            Point(
                m.get(0, 0)[0] * p.x + m.get(0, 1)[0] * p.y + m.get(0, 2)[0],
                m.get(1, 0)[0] * p.x + m.get(1, 1)[0] * p.y + m.get(1, 2)[0]
            )
        }
    }
}
