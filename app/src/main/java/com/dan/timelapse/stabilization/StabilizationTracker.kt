package com.dan.timelapse.stabilization

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Frame-to-frame motion estimator.
 *
 * Estimates against a downscaled copy of the frame (960 px wide by default).
 * That is 3-4x cheaper than full resolution, rejects sensor noise better, and
 * costs nothing in accuracy because the result is lifted back to full-res
 * sub-pixel coordinates.
 *
 * Every estimate is gated:
 *  - forward-backward optical flow agreement (kills bad tracks),
 *  - minimum inlier count and ratio (kills textureless / occluded frames),
 *  - a sanity limit on translation and rotation (kills wild fits).
 * A frame that fails is reported invalid; the path then holds instead of
 * injecting invented motion.
 */
class StabilizationTracker(private val analysisWidth: Int = 960) {

    data class Estimate(
        val delta: Affine,
        val valid: Boolean,
        val inlierRatio: Double,
        val inliers: Int,
        val trackedPoints: Int
    )

    private var prevGray: Mat? = null
    private var prevPoints: MatOfPoint2f? = null
    private var analysisCols = 0
    private var analysisRows = 0
    private var starFieldMode = false
    private var pureStarFieldMode = false
    private var classified = false

    /** User-selected tracking target. Resets classification when it changes. */
    var target: StabilizationTrackTarget = StabilizationTrackTarget.AUTO
        private set

    fun setTarget(value: StabilizationTrackTarget) {
        if (value == target) return
        target = value
        reset()
    }

    // Star-field absolute reference: frame-0 star coordinates in analysis space and
    // the cumulative map current -> frame 0. Every frame is matched back to these
    // anchors so sub-pixel estimator bias cannot accumulate over a long timelapse.
    private var starRefPoints: List<Point>? = null
    private var analysisCumulative: Affine = Affine.IDENTITY

    /**
     * True when the analysed clip is a dark star field (detected on the first
     * frame). Star-field clips are tracked on detected point sources instead of
     * generic corners, so a static timestamp/caption cannot dominate the motion
     * model, and the planner locks the stars instead of preserving their smooth
     * celestial drift as a "pan".
     */
    val isStarField: Boolean get() = starFieldMode

    /**
     * True only when the star field covers the whole frame like the Maui sky clip:
     * the bottom quarter still contains stars and the bottom 10% is not a dark
     * horizon/silhouette. Smooth mode may auto-lock a pure sky, but a mixed
     * horizon/star scene must keep Smooth's pan-preserving behavior unless the
     * user explicitly chooses Lock or Panorama.
     */
    val isPureStarField: Boolean get() = starFieldMode && pureStarFieldMode

    fun reset() {
        prevGray?.release()
        prevGray = null
        prevPoints?.release()
        prevPoints = null
        analysisCols = 0
        analysisRows = 0
        starFieldMode = false
        pureStarFieldMode = false
        classified = false
        starRefPoints = null
        analysisCumulative = Affine.IDENTITY
    }

    /**
     * @param frame a processed frame (rotation and crop already applied)
     * @param mask optional analysis-sized mask; features are only taken inside it
     */
    fun analyze(frame: Mat, mask: Mat?): Estimate {
        if (frame.empty() || frame.cols() < 16 || frame.rows() < 16) {
            return Estimate(Affine.IDENTITY, false, 0.0, 0, 0)
        }

        val needsDownscale = frame.cols() > analysisWidth
        val scale = if (needsDownscale) analysisWidth.toDouble() / frame.cols() else 1.0
        val gray = Mat()
        if (needsDownscale) {
            val small = Mat()
            val w = analysisWidth
            val h = (frame.rows() * scale).toInt().coerceAtLeast(16)
            Imgproc.resize(frame, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGB2GRAY)
            small.release()
            analysisCols = w
            analysisRows = h
        } else {
            Imgproc.cvtColor(frame, gray, Imgproc.COLOR_RGB2GRAY)
            analysisCols = frame.cols()
            analysisRows = frame.rows()
        }

        val previousGray = prevGray
        val previousPoints = prevPoints
        if (previousGray == null || previousPoints == null || previousPoints.empty()) {
            seed(gray, mask)
            gray.release()
            return Estimate(Affine.IDENTITY, false, 0.0, 0, 0)
        }

        val nextPoints = MatOfPoint2f()
        val backPoints = MatOfPoint2f()
        val status = MatOfByte()
        val err = MatOfFloat()
        val statusBack = MatOfByte()
        val errBack = MatOfFloat()
        var estimate = Estimate(Affine.IDENTITY, false, 0.0, 0, 0)

        try {
            val win = 21
            val criteria = TermCriteria(
                TermCriteria.EPS or TermCriteria.MAX_ITER,
                30,
                0.01
            )
            // Four pyramid levels keep large head/stride jumps trackable without
            // shrinking the per-level window.
            Video.calcOpticalFlowPyrLK(
                previousGray, gray, previousPoints, nextPoints,
                status, err, Size(win.toDouble(), win.toDouble()), 4, criteria, 0, 1e-4
            )
            Video.calcOpticalFlowPyrLK(
                gray, previousGray, nextPoints, backPoints,
                statusBack, errBack, Size(win.toDouble(), win.toDouble()), 4, criteria, 0, 1e-4
            )

            val st = status.toArray()
            val stBack = statusBack.toArray()
            val prev = previousPoints.toArray()
            val next = nextPoints.toArray()
            val back = backPoints.toArray()

            val goodPrev = ArrayList<org.opencv.core.Point>(prev.size)
            val goodNext = ArrayList<org.opencv.core.Point>(prev.size)
            val maxFbError = 1.0
            for (i in prev.indices) {
                if (i >= st.size || i >= stBack.size || st[i].toInt() != 1 || stBack[i].toInt() != 1) continue
                val dx = prev[i].x - back[i].x
                val dy = prev[i].y - back[i].y
                if (hypot(dx, dy) > maxFbError) continue
                goodPrev.add(prev[i])
                goodNext.add(next[i])
            }

            if (goodPrev.size >= 12) {
                val thresholds = ArrayList<Double>(2)
                if (starFieldMode) {
                    // On a star field the per-frame drift can be far below one analysis
                    // pixel (a smooth timelapse moves the sky by ~0.2 px/frame). A 1 px
                    // RANSAC gate then accepts a static timestamp/caption as an inlier and
                    // the least-squares fit is pulled toward "no motion". Scale the gate
                    // to the observed flow so static overlays are rejected as outliers.
                    val n = goodPrev.size
                    val dxs = DoubleArray(n) { goodNext[it].x - goodPrev[it].x }
                    val dys = DoubleArray(n) { goodNext[it].y - goodPrev[it].y }
                    dxs.sort()
                    dys.sort()
                    val mag = hypot(dxs[n / 2], dys[n / 2])
                    thresholds.add((mag * 0.5).coerceIn(0.06, 1.0))
                } else {
                    // Generic scenes get a wider second-tier fit for large stride jumps
                    // or brief motion blur. Star mode keeps its adaptive gate only so
                    // static captions can never win a loose retry.
                    thresholds.add(1.0)
                    thresholds.add(2.5)
                }
                val prevMat = MatOfPoint2f(*goodPrev.toTypedArray())
                val nextMat = MatOfPoint2f(*goodNext.toTypedArray())
                try {
                    var lastCandidate: Estimate? = null
                    for (threshold in thresholds) {
                        val inliers = Mat()
                        val matrix = try {
                            Calib3d.estimateAffinePartial2D(
                                nextMat, prevMat, inliers, Calib3d.RANSAC, threshold
                            )
                        } catch (e: Exception) {
                            inliers.release()
                            throw e
                        }
                        try {
                            if (!matrix.empty()) {
                                val m00 = matrix.get(0, 0)[0]
                                val m10 = matrix.get(1, 0)[0]
                                val rawDx = matrix.get(0, 2)[0]
                                val rawDy = matrix.get(1, 2)[0]
                                val angle = kotlin.math.atan2(m10, m00)
                                val inlierCount = Core.countNonZero(inliers)
                                val ratio = inlierCount.toDouble() / goodPrev.size

                                val dx = rawDx / scale
                                val dy = rawDy / scale
                                val maxShift = frame.cols() * 0.15
                                val sane = abs(dx) <= maxShift &&
                                    abs(dy) <= maxShift &&
                                    abs(angle) <= Math.toRadians(5.0)
                                val valid = sane && inlierCount >= 10 && ratio >= 0.30
                                val candidate = Estimate(
                                    delta = Affine.fromRaw(dx, dy, angle),
                                    valid = valid,
                                    inlierRatio = ratio,
                                    inliers = inlierCount,
                                    trackedPoints = goodPrev.size
                                )
                                lastCandidate = candidate
                                if (valid) {
                                    estimate = candidate
                                    break
                                }
                            }
                        } finally {
                            matrix.release()
                            inliers.release()
                        }
                    }
                    if (!estimate.valid && lastCandidate != null) estimate = lastCandidate
                } finally {
                    prevMat.release()
                    nextMat.release()
                }
            }
            // Phase correlation is translation-only but robust to brief blur and big
            // jumps that kill LK tracks. It never runs for a valid LK fit.
            if (!estimate.valid) {
                val fallback = phaseCorrelationEstimate(previousGray, gray, scale, frame.cols())
                if (fallback != null) estimate = fallback
            }
        } catch (e: Exception) {
            android.util.Log.w("Stabilization", "Motion estimate failed", e)
            estimate = Estimate(Affine.IDENTITY, false, 0.0, 0, 0)
        } finally {
            nextPoints.release()
            backPoints.release()
            status.release()
            err.release()
            statusBack.release()
            errBack.release()
        }

        seed(gray, mask)
        if (starFieldMode && estimate.valid) {
            estimate = refineStarFieldReference(estimate, scale)
        }
        // This Mat is per-frame; without an explicit release the whole clip's worth of
        // native memory (≈1.5 MB × frames) is only reclaimed by the finalizer, which
        // can exhaust native memory on a long 4K render.
        gray.release()
        return estimate
    }

    /**
     * Translation-only fallback when LK cannot produce a valid fit.
     * Returns null when the peak is outside the sanity limit.
     */
    internal fun phaseCorrelationEstimate(
        previousGray: Mat,
        gray: Mat,
        scale: Double,
        frameWidth: Int
    ): Estimate? {
        val prev32 = Mat()
        val cur32 = Mat()
        val mean = org.opencv.core.MatOfDouble()
        val std = org.opencv.core.MatOfDouble()
        try {
            // A blank glitch frame must remain invalid; phase correlation has no
            // meaningful peak on a constant plate.
            Core.meanStdDev(gray, mean, std)
            if (std.get(0, 0)[0] < 1.0) return null
            Core.meanStdDev(previousGray, mean, std)
            if (std.get(0, 0)[0] < 1.0) return null
            previousGray.convertTo(prev32, CvType.CV_32F)
            gray.convertTo(cur32, CvType.CV_32F)
            val shift = Imgproc.phaseCorrelate(prev32, cur32) ?: return null
            // phaseCorrelate(prev, cur) returns the shift OF cur relative to prev;
            // the tracker delta must map cur back to prev, hence the negation.
            val dx = -shift.x / scale
            val dy = -shift.y / scale
            val maxShift = frameWidth * 0.15
            if (abs(dx) > maxShift || abs(dy) > maxShift) return null
            if (dx.isNaN() || dy.isNaN()) return null
            return Estimate(
                delta = Affine.fromRaw(dx, dy, 0.0),
                valid = true,
                inlierRatio = 0.0,
                inliers = 0,
                trackedPoints = 0
            )
        } catch (e: Exception) {
            android.util.Log.w("Stabilization", "Phase correlation fallback failed", e)
            return null
        } finally {
            prev32.release()
            cur32.release()
            mean.release()
            std.release()
        }
    }

    /**
     * Lock the frame-to-frame estimate to the frame-0 star constellation.
     *
     * LK/centroid sub-pixel bias is tiny per frame (~0.01 px) but accumulates
     * linearly over a multi-thousand-frame timelapse. Matching the current stars
     * against the reference constellation (transformed by the preliminary path)
     * removes that drift every frame; reference stars are refreshed from the
     * current frame whenever too few of them remain in the field of view.
     */
    private fun refineStarFieldReference(estimate: Estimate, scale: Double): Estimate {
        val current = prevPoints?.toArray() ?: return estimate
        if (current.size < 8) return estimate
        val previous = analysisCumulative
        // estimate.delta is in full-resolution coordinates; lift it back to analysis
        // coordinates so the reference anchors share one pixel space.
        val deltaAnalysis = Affine(
            estimate.delta.m00, estimate.delta.m01, estimate.delta.m02 * scale,
            estimate.delta.m10, estimate.delta.m11, estimate.delta.m12 * scale
        )
        var correctedDelta = deltaAnalysis
        var guess = previous.compose(deltaAnalysis)

        val ref = starRefPoints
        if (ref != null && ref.size >= 8) {
            val toCurrent = guess.inverse()
            val w = analysisCols.toDouble()
            val h = analysisRows.toDouble()
            val predicted = ArrayList<Point>(ref.size)
            for (p in ref) {
                val x = toCurrent.x(p.x, p.y)
                val y = toCurrent.y(p.x, p.y)
                if (x > 4.0 && y > 4.0 && x < w - 4.0 && y < h - 4.0) {
                    predicted.add(Point(x, y))
                }
            }
            val tol2 = 2.5 * 2.5
            val usedPred = BooleanArray(predicted.size)
            val src = ArrayList<Point>()
            val dst = ArrayList<Point>()
            for (i in current.indices) {
                val q = current[i]
                var bestJ = -1
                var bestD = tol2
                for (j in predicted.indices) {
                    val dx = predicted[j].x - q.x
                    val dy = predicted[j].y - q.y
                    val d = dx * dx + dy * dy
                    if (d < bestD) { bestD = d; bestJ = j }
                }
                if (bestJ < 0 || usedPred[bestJ]) continue
                // Mutual nearest: a predicted point must also pick this star.
                var nearestI = -1
                var nearestD = tol2
                for (k in current.indices) {
                    val dx = predicted[bestJ].x - current[k].x
                    val dy = predicted[bestJ].y - current[k].y
                    val d = dx * dx + dy * dy
                    if (d < nearestD) { nearestD = d; nearestI = k }
                }
                if (nearestI == i) {
                    usedPred[bestJ] = true
                    src.add(q)
                    dst.add(predicted[bestJ])
                }
            }
            if (src.size >= 20) {
                val fix = fitSimilarityTrimmed(src, dst)
                if (fix != null) {
                    val fixScale = hypot(fix.m00, fix.m10)
                    val fixAngle = abs(fix.angle)
                    val fixShift = hypot(fix.m02, fix.m12)
                    // A spurious match must never rotate/teleport the path.
                    if (fixScale in 0.995..1.005 &&
                        fixAngle < Math.toRadians(0.05) &&
                        fixShift < 1.0
                    ) {
                        correctedDelta = deltaAnalysis.compose(fix)
                        guess = previous.compose(correctedDelta)
                    }
                }
            }
            if (predicted.size < 40 || src.size < 20) {
                // The field of view drifted off the old reference stars: re-anchor
                // on the current frame in the SAME frame-0 coordinate system.
                starRefPoints = current.map { q ->
                    Point(guess.x(q.x, q.y), guess.y(q.x, q.y))
                }
            }
        } else {
            starRefPoints = current.map { q ->
                Point(guess.x(q.x, q.y), guess.y(q.x, q.y))
            }
        }
        analysisCumulative = guess
        val full = Affine(
            correctedDelta.m00, correctedDelta.m01, correctedDelta.m02 / scale,
            correctedDelta.m10, correctedDelta.m11, correctedDelta.m12 / scale
        )
        return estimate.copy(delta = full)
    }

    /**
     * Closed-form similarity fit with one median-residual trimming pass.
     *
     * RANSAC on a few noisy star centroids can lock onto a spurious rotation
     * subset; all matched pairs contribute here, and gross outliers are trimmed
     * once by the residual distribution.
     */
    private fun fitSimilarityTrimmed(src: List<Point>, dst: List<Point>): Affine? {
        if (src.size < 8 || src.size != dst.size) return null
        var indices = src.indices.toList()
        var result: Affine? = null
        for (pass in 0 until 2) {
            val n = indices.size
            if (n < 8) return null
            var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
            for (k in indices) {
                msx += src[k].x; msy += src[k].y
                mdx += dst[k].x; mdy += dst[k].y
            }
            msx /= n; msy /= n; mdx /= n; mdy /= n
            var a = 0.0; var b = 0.0; var den = 0.0
            for (k in indices) {
                val zx = src[k].x - msx
                val zy = src[k].y - msy
                val wx = dst[k].x - mdx
                val wy = dst[k].y - mdy
                a += zx * wx + zy * wy
                b += zx * wy - zy * wx
                den += zx * zx + zy * zy
            }
            if (den < 1e-6) return result
            val cr = a / den
            val ci = b / den
            val tx = mdx - (cr * msx - ci * msy)
            val ty = mdy - (ci * msx + cr * msy)
            val aff = Affine(cr, -ci, tx, ci, cr, ty)
            result = aff
            if (pass == 0) {
                val residuals = DoubleArray(n) { idx ->
                    val p = src[idx]
                    val dx = aff.x(p.x, p.y) - dst[idx].x
                    val dy = aff.y(p.x, p.y) - dst[idx].y
                    hypot(dx, dy)
                }
                val sorted = residuals.copyOf()
                sorted.sort()
                val median = sorted[n / 2]
                val limit = maxOf(0.35, median * 2.0)
                val kept = ArrayList<Int>(n)
                for (idx in indices.indices) {
                    if (residuals[idx] <= limit) kept.add(indices[idx])
                }
                if (kept.size < 8) return aff
                indices = kept
            }
        }
        return result
    }

    /** Detect features on the current frame for the next iteration. */

    private fun seed(gray: Mat, mask: Mat?) {
        val points = MatOfPoint()
        var resizedMask: Mat? = null
        var starPoints: MatOfPoint2f? = null
        try {
            // The mask arrives in FRAME coordinates; analysis runs on a downscaled grey
            // image. Resize it instead of silently dropping it (the previous behaviour
            // disabled mask exclusion at every width above the analysis width).
            val usableMask = if (mask != null && !mask.empty()) {
                if (mask.cols() == gray.cols() && mask.rows() == gray.rows()) {
                    mask
                } else {
                    resizedMask = Mat()
                    Imgproc.resize(
                        mask, resizedMask,
                        Size(gray.cols().toDouble(), gray.rows().toDouble()),
                        0.0, 0.0, Imgproc.INTER_NEAREST
                    )
                    resizedMask
                }
            } else {
                Mat()
            }

            if (!classified) {
                val meanGray = Core.mean(gray).`val`[0]
                val candidateStars = detectStarPoints(gray, usableMask)
                val starCount = candidateStars.total().toInt()
                when (target) {
                    StabilizationTrackTarget.STARS -> {
                        // Forced star tracking ignores frame-0 brightness and horizon.
                        starFieldMode = true
                        pureStarFieldMode = false
                        starPoints = candidateStars
                    }
                    StabilizationTrackTarget.SCENE,
                    StabilizationTrackTarget.MASK -> {
                        starFieldMode = false
                        pureStarFieldMode = false
                        candidateStars.release()
                    }
                    StabilizationTrackTarget.AUTO -> {
                        starFieldMode = meanGray <= 64.0 && starCount >= 16
                        if (starFieldMode) {
                            val pts = candidateStars.toArray()
                            val bottomQuarter = pts.count { it.y > gray.rows() * 0.75 }
                            val bottomDecile = pts.count { it.y > gray.rows() * 0.90 }
                            pureStarFieldMode = bottomQuarter >= maxOf(4, pts.size / 20) &&
                                bottomDecile >= 1
                            starPoints = candidateStars
                        } else {
                            pureStarFieldMode = false
                            candidateStars.release()
                        }
                    }
                }
                classified = true
            } else if (starFieldMode) {
                starPoints = detectStarPoints(gray, usableMask)
            }

            val points2f = if (starPoints != null) {
                starPoints
            } else {
                MatOfPoint2f()
            }
            if (starPoints == null) {
                // minDistance is in analysis pixels; 12 at 960px is ~24 at 1920.
                Imgproc.goodFeaturesToTrack(gray, points, 400, 0.01, 12.0, usableMask)
                if (!points.empty()) {
                    points.convertTo(points2f, CvType.CV_32FC2)
                }
            }
            prevPoints?.release()
            prevPoints = points2f
            if (starFieldMode && starRefPoints == null) {
                val initial = points2f.toArray()
                if (initial.size >= 8) starRefPoints = initial.toList()
            }

            prevGray?.release()
            prevGray = gray.clone()
        } finally {
            points.release()
            resizedMask?.release()
            if (starPoints != null && starPoints !== prevPoints) starPoints.release()
        }
    }

    /**
     * Detect small bright point sources (stars) in a dark frame.
     *
     * Otsu thresholding separates the sky from point sources at any exposure;
     * connected-component area/aspect filters reject long meteor streaks and large
     * foreground objects, while the tight shape gate keeps the seed list focused on
     * stars. Timestamp/caption strokes that slip through are rejected later by the
     * adaptive RANSAC gate because they do not share the stars' motion.
     */
    private fun detectStarPoints(gray: Mat, mask: Mat?): MatOfPoint2f {
        val blurred = Mat()
        val topHat = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0))
        val binary = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            Imgproc.GaussianBlur(gray, blurred, Size(3.0, 3.0), 0.8)
            // Local top-hat isolates compact point sources even on a bright twilight
            // sky or above a bright/horizon band where global Otsu would merge the
            // whole sky into one component.
            Imgproc.morphologyEx(blurred, topHat, Imgproc.MORPH_TOPHAT, kernel)
            val thresholdScan = Mat()
            try {
                val otsuThreshold = Imgproc.threshold(
                    topHat, thresholdScan, 0.0, 255.0,
                    Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU
                )
                val threshold = maxOf(12.0, otsuThreshold)
                Imgproc.threshold(topHat, binary, threshold, 255.0, Imgproc.THRESH_BINARY)
            } finally {
                thresholdScan.release()
            }
            val count = Imgproc.connectedComponentsWithStats(
                binary, labels, stats, centroids, 8, CvType.CV_32S
            )
            val w = gray.cols()
            val h = gray.rows()
            val pixels = ByteArray(w * h)
            gray.get(0, 0, pixels)
            val candidates = ArrayList<Pair<Point, Double>>()
            val border = 8.0
            val patch = 4
            val patchValues = IntArray((patch * 2 + 1) * (patch * 2 + 1))
            for (i in 1 until count) {
                val area = stats.get(i, 4)[0]
                if (area < 1.0 || area > 40.0) continue
                val bw = stats.get(i, 2)[0].toInt()
                val bh = stats.get(i, 3)[0].toInt()
                if (bw <= 0 || bh <= 0 || bw > 10 || bh > 10) continue
                val aspect = maxOf(bw, bh).toDouble() / maxOf(1, minOf(bw, bh)).toDouble()
                if (aspect > 3.0) continue
                val bx = centroids.get(i, 0)[0]
                val by = centroids.get(i, 1)[0]
                if (bx < border || by < border || bx > w - border || by > h - border) continue
                val cxInt = bx.toInt().coerceIn(patch, w - 1 - patch)
                val cyInt = by.toInt().coerceIn(patch, h - 1 - patch)
                if (mask != null && !mask.empty() &&
                    mask.cols() == w && mask.rows() == h
                ) {
                    val allowed = mask.get(cyInt, cxInt)[0]
                    if (allowed <= 0.0) continue
                }
                // Intensity-weighted sub-pixel centroid over a small patch: binary
                // centroids alone pixel-lock and add ~0.5 px noise to anchor matching.
                val x0 = cxInt - patch
                val y0 = cyInt - patch
                var k = 0
                for (py in y0..y0 + patch * 2) {
                    val row = py * w
                    for (px in x0..x0 + patch * 2) {
                        patchValues[k++] = pixels[row + px].toInt() and 0xFF
                    }
                }
                patchValues.sort()
                val bg = patchValues[patchValues.size / 2]
                var sumW = 0.0
                var sumX = 0.0
                var sumY = 0.0
                var peak = 0.0
                for (py in y0..y0 + patch * 2) {
                    val row = py * w
                    for (px in x0..x0 + patch * 2) {
                        val v = pixels[row + px].toInt() and 0xFF
                        val dv = (v - bg).coerceAtLeast(0)
                        if (dv > 0) {
                            sumW += dv
                            sumX += dv * px
                            sumY += dv * py
                            if (v > peak) peak = v.toDouble()
                        }
                    }
                }
                if (sumW <= 0.0) continue
                val cx = sumX / sumW
                val cy = sumY / sumW
                if (abs(cx - bx) > 2.5 || abs(cy - by) > 2.5) continue
                candidates.add(Pair(Point(cx, cy), peak * area))
            }
            if (candidates.isEmpty()) return MatOfPoint2f()
            candidates.sortByDescending { it.second }
            val limit = minOf(250, candidates.size)
            val selected = Array(limit) { candidates[it].first }
            return MatOfPoint2f(*selected)
        } finally {
            centroids.release()
            stats.release()
            labels.release()
            binary.release()
            blurred.release()
            topHat.release()
            kernel.release()
        }
    }

    val analysisSize: Pair<Int, Int>
        get() = Pair(analysisCols, analysisRows)
}
