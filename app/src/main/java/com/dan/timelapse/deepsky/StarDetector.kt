package com.dan.timelapse.deepsky

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Point-source ("star") detection for constellation registration.
 *
 * The detector deliberately works on a downscaled luminance image: alignment only
 * needs the constellation, not the full sensor resolution. On the real Pixel 4a
 * city burst it finds ~10 stars per frame; the Pixel 8 Pro dark-sky burst finds
 * ~19. ECC on a dot map of those stars then aligns frames to 0.04-0.6 px.
 */
data class StarField(
    val points: Array<Point>,
    val flux: DoubleArray,
    val detectionWidth: Int,
    val detectionHeight: Int,
    val sourceWidth: Int,
    val sourceHeight: Int
) {
    val count: Int get() = points.size
    val scale: Double
        get() = if (sourceWidth > 0) detectionWidth.toDouble() / sourceWidth else 1.0
}

/**
 * Median shape/quality of the detected stars, used by session segmentation.
 * FWHM is in PREVIEW pixels (the image passed to [StarDetector.detect]); the gate
 * compares frames to each other, so the unit only has to be consistent.
 */
data class StarQuality(
    val starCount: Int,
    val fwhmPx: Double,
    val eccentricity: Double,
    val skyMedian: Double
)

object StarDetector {

    private const val MAX_DIM = 1400
    private const val BINS = 1024

    fun detect(
        rgb8: Mat,
        maxDim: Int = MAX_DIM,
        kSigma: Double = 3.5,
        maxStars: Int = 120,
        exclude: Collection<Point> = emptyList(),
        excludeRadius: Double = 2.0
    ): StarField? {
        if (rgb8.empty() || rgb8.channels() != 3) return null
        val gray = Mat()
        val scaled = Mat()
        val luma = Mat()
        val dev = Mat()
        val smoothed = Mat()
        val mask = Mat()
        val mask8 = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            Imgproc.cvtColor(rgb8, gray, Imgproc.COLOR_RGB2GRAY)
            val srcW = gray.cols()
            val srcH = gray.rows()
            if (srcW <= 0 || srcH <= 0) return null
            val scale = minOf(1.0, maxDim.toDouble() / maxOf(srcW, srcH))
            val workW = (srcW * scale).toInt().coerceAtLeast(1)
            val workH = (srcH * scale).toInt().coerceAtLeast(1)
            val work = if (scale < 1.0) {
                Imgproc.resize(gray, scaled, Size(workW.toDouble(), workH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                scaled
            } else {
                gray
            }

            // sqrt() lifts faint stars above the 8-bit noise floor without amplifying
            // the skyglow gradient linearly.
            work.convertTo(luma, CvType.CV_32F, 1.0 / 255.0)
            Core.sqrt(luma, luma)
            val median = medianOf(luma)
            Core.absdiff(luma, org.opencv.core.Scalar(median), dev)
            val mad = medianOf(dev).coerceAtLeast(1e-6)
            val threshold = median + kSigma * 1.4826 * mad

            Imgproc.GaussianBlur(luma, smoothed, Size(3.0, 3.0), 1.1)
            Imgproc.threshold(smoothed, mask, threshold, 255.0, Imgproc.THRESH_BINARY)
            mask.convertTo(mask8, CvType.CV_8U)
            val n = Imgproc.connectedComponentsWithStats(
                mask8, labels, stats, centroids, 8, CvType.CV_32S
            )
            val kept = ArrayList<Triple<Point, Double, Int>>()
            val border = 10
            for (i in 1 until n) {
                val area = stats.get(i, 4)[0].toInt()
                if (area < 1 || area > 250) continue
                val bw = stats.get(i, 2)[0].toInt()
                val bh = stats.get(i, 3)[0].toInt()
                if (bw <= 0 || bh <= 0) continue
                val fill = area.toDouble() / (bw.toDouble() * bh)
                val aspect = maxOf(bw, bh).toDouble() / maxOf(1, minOf(bw, bh))
                if (fill < 0.22 || aspect > 3.5) continue
                val x = centroids.get(i, 0)[0]
                val y = centroids.get(i, 1)[0]
                if (x < border || y < border ||
                    x > workW - border || y > workH - border
                ) continue
                if (exclude.isNotEmpty() &&
                    isExcluded(x, y, exclude, excludeRadius, scale)
                ) continue
                kept.add(Triple(Point(x, y), area.toDouble(), area))
            }
            kept.sortByDescending { it.second }
            val selected = if (kept.size > maxStars) kept.subList(0, maxStars) else kept
            val points = Array(selected.size) { selected[it].first }
            val flux = DoubleArray(selected.size) { selected[it].second }
            return StarField(points, flux, workW, workH, srcW, srcH)
        } catch (e: Exception) {
            android.util.Log.w("StarDetector", "detect failed", e)
            return null
        } finally {
            centroids.release()
            stats.release()
            labels.release()
            mask8.release()
            mask.release()
            smoothed.release()
            dev.release()
            luma.release()
            if (scaled !== gray) scaled.release()
            gray.release()
        }
    }

    /**
     * Measure the median FWHM/eccentricity of the detected stars and the sky median.
     *
     * A 19x19 patch around each detection is thresholded at its 10th percentile (the
     * local sky) and the intensity-weighted second moments give the Gaussian sigma.
     * FWHM = 2.355 sigma_geometric and eccentricity = sqrt(1 - minor/major).
     * Median over up to 20 stars, so one blended pair cannot disqualify a frame.
     */
    fun measureQuality(rgb8: Mat, field: StarField): StarQuality {
        if (rgb8.empty() || field.points.isEmpty()) {
            return StarQuality(field.count, 0.0, 0.0, 0.0)
        }
        val gray = Mat()
        val asFloat = Mat()
        try {
            Imgproc.cvtColor(rgb8, gray, Imgproc.COLOR_RGB2GRAY)
            gray.convertTo(asFloat, CvType.CV_32F, 1.0 / 255.0)
            val sky = medianOf(asFloat)
            val w = gray.cols()
            val h = gray.rows()
            val scale = if (field.scale > 0.0) field.scale else 1.0
            val radius = 9
            val side = radius * 2 + 1
            val count = minOf(20, field.points.size)
            val fwhms = DoubleArray(count)
            val eccs = DoubleArray(count)
            val values = DoubleArray(side * side)
            var used = 0
            for (i in 0 until count) {
                val sx = (field.points[i].x / scale).toInt()
                val sy = (field.points[i].y / scale).toInt()
                if (sx - radius < 0 || sy - radius < 0 ||
                    sx + radius >= w || sy + radius >= h
                ) continue
                val patch = Mat(gray, Rect(sx - radius, sy - radius, side, side))
                try {
                    var k = 0
                    for (y in 0 until side) for (x in 0 until side) {
                        values[k++] = patch.get(y, x)[0]
                    }
                } finally {
                    patch.release()
                }
                val sorted = values.copyOf()
                sorted.sort()
                val background = sorted[(values.size * 0.10).toInt()
                    .coerceIn(0, values.size - 1)]
                var sumW = 0.0
                var cx = 0.0
                var cy = 0.0
                var mxx = 0.0
                var myy = 0.0
                var mxy = 0.0
                var idx = 0
                for (y in 0 until side) for (x in 0 until side) {
                    val v = values[idx++] - background
                    if (v <= 0.0) continue
                    sumW += v
                    cx += v * x
                    cy += v * y
                    mxx += v * x * x
                    myy += v * y * y
                    mxy += v * x * y
                }
                if (sumW < 1e-6) continue
                val mx = cx / sumW
                val my = cy / sumW
                val vxx = (mxx / sumW - mx * mx).coerceAtLeast(1e-6)
                val vyy = (myy / sumW - my * my).coerceAtLeast(1e-6)
                val vxy = mxy / sumW - mx * my
                val trace = vxx + vyy
                val det = vxx * vyy - vxy * vxy
                val disc = kotlin.math.sqrt((trace * trace / 4.0 - det).coerceAtLeast(0.0))
                val major = trace / 2.0 + disc
                val minor = (trace / 2.0 - disc).coerceAtLeast(1e-6)
                val sigma = kotlin.math.sqrt(kotlin.math.sqrt(major * minor))
                fwhms[used] = 2.355 * sigma
                eccs[used] = kotlin.math.sqrt(
                    (1.0 - minor / major).coerceIn(0.0, 1.0)
                )
                used++
            }
            if (used == 0) return StarQuality(field.count, 0.0, 0.0, sky)
            fwhms.sort(0, used)
            eccs.sort(0, used)
            val mid = used / 2
            val fwhm = if (used % 2 == 1) fwhms[mid]
            else 0.5 * (fwhms[mid - 1] + fwhms[mid])
            val ecc = if (used % 2 == 1) eccs[mid]
            else 0.5 * (eccs[mid - 1] + eccs[mid])
            return StarQuality(field.count, fwhm, ecc, sky)
        } catch (e: Exception) {
            android.util.Log.w("StarDetector", "measureQuality failed", e)
            return StarQuality(field.count, 0.0, 0.0, 0.0)
        } finally {
            asFloat.release()
            gray.release()
        }
    }

    /**
     * Gaussian dot map of a star field. Weighting each dot by the detected area
     * makes bright stars dominate the ECC correlation, as they should.
     */
    fun buildMap(field: StarField): Mat {
        val map = Mat.zeros(field.detectionHeight, field.detectionWidth, CvType.CV_32F)
        for (i in field.points.indices) {
            val p = field.points[i]
            val x = p.x.toInt()
            val y = p.y.toInt()
            if (x in 0 until field.detectionWidth && y in 0 until field.detectionHeight) {
                map.put(y, x, field.flux[i].coerceAtLeast(1.0))
            }
        }
        Imgproc.GaussianBlur(map, map, Size(0.0, 0.0), 1.6)
        val mm = Core.minMaxLoc(map)
        if (mm.maxVal > 0.0) {
            Core.multiply(map, org.opencv.core.Scalar(1.0 / mm.maxVal), map)
        }
        return map
    }

    /** Median of a CV_32F image via a 1024-bin histogram. Values are expected in [0,1]. */
    private fun isExcluded(
        x: Double,
        y: Double,
        exclude: Collection<Point>,
        radius: Double,
        scale: Double
    ): Boolean {
        val r2 = radius * radius
        for (p in exclude) {
            val dx = p.x * scale - x
            val dy = p.y * scale - y
            if (dx * dx + dy * dy <= r2) return true
        }
        return false
    }

    private fun medianOf(values: Mat): Double {
        val quant = Mat()
        val hist = Mat()
        val histSize = MatOfInt(BINS)
        val ranges = MatOfFloat(0f, BINS.toFloat())
        val channels = MatOfInt(0)
        val empty = Mat()
        try {
            values.convertTo(quant, CvType.CV_16U, (BINS - 1).toDouble())
            Imgproc.calcHist(
                listOf(quant), channels, empty, hist, histSize, ranges
            )
            var total = 0.0
            for (i in 0 until BINS) total += hist.get(i, 0)[0]
            if (total <= 0.0) return 0.0
            var acc = 0.0
            var bin = 0
            while (bin < BINS - 1) {
                acc += hist.get(bin, 0)[0]
                if (acc >= total / 2.0) break
                bin++
            }
            return (bin + 0.5) / (BINS - 1).toDouble()
        } finally {
            empty.release()
            channels.release()
            ranges.release()
            histSize.release()
            hist.release()
            quant.release()
        }
    }
}
