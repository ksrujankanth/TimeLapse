package com.dan.timelapse.deepsky

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Fixed-pattern hot-pixel handling.
 *
 * On the real bursts ~81% (Pixel 4a) and ~70% (Pixel 8 Pro) of isolated bright
 * defects recur at the SAME sensor coordinate in every frame, so they are a fixed
 * pattern, not noise. A full-resolution float median per frame costs ~146 MB and
 * 1-2 s; instead a persistent coordinate list is built from the small previews and
 * only those pixels are repaired in the linear pass.
 */
object HotPixelFilter {

    const val TAG = "HotPixelFilter"

    /** 8-bit level difference over a 3x3 median for a preview defect. */
    private const val PREVIEW_DELTA = 20.0

    /** Linear [0,1] distance over a 3x3 median for a full-res defect. */
    private const val LINEAR_DELTA = 0.020

    /**
     * Isolated bright points in an 8-bit RGB preview. Blobs larger than [maxArea]
     * are stars/edges, not hot pixels. Returned points are preview coordinates.
     */
    fun detectIsolated(rgb8: Mat, maxArea: Int = 2): List<Point> {
        if (rgb8.empty() || rgb8.channels() != 3) return emptyList()
        val gray = Mat()
        val med = Mat()
        val diff = Mat()
        val mask = Mat()
        val mask8 = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            Imgproc.cvtColor(rgb8, gray, Imgproc.COLOR_RGB2GRAY)
            Imgproc.medianBlur(gray, med, 3)
            Core.subtract(gray, med, diff)
            Imgproc.threshold(diff, mask, PREVIEW_DELTA, 255.0, Imgproc.THRESH_BINARY)
            mask.convertTo(mask8, CvType.CV_8U)
            val n = Imgproc.connectedComponentsWithStats(
                mask8, labels, stats, centroids, 8, CvType.CV_32S
            )
            val points = ArrayList<Point>()
            for (i in 1 until n) {
                val area = stats.get(i, 4)[0].toInt()
                if (area < 1 || area > maxArea) continue
                val w = stats.get(i, 2)[0].toInt()
                val h = stats.get(i, 3)[0].toInt()
                if (w > 5 || h > 5) continue
                val cx = centroids.get(i, 0)[0]
                val cy = centroids.get(i, 1)[0]
                val xi = cx.toInt().coerceIn(0, gray.cols() - 1)
                val yi = cy.toInt().coerceIn(0, gray.rows() - 1)
                if (gray.get(yi, xi)[0] < 24.0) continue
                points.add(Point(cx, cy))
            }
            return points
        } finally {
            centroids.release()
            stats.release()
            labels.release()
            mask8.release()
            mask.release()
            diff.release()
            med.release()
            gray.release()
        }
    }

    /**
     * Repair a preview in place so hot pixels are not mistaken for stars by the
     * detector. Preview-sized only; never used on the 12 MP linear frame.
     */
    fun repairPreview(rgb8: Mat, points: List<Point>) {
        if (points.isEmpty() || rgb8.empty()) return
        val mask = Mat.zeros(rgb8.rows(), rgb8.cols(), CvType.CV_8U)
        val med = Mat()
        try {
            for (p in points) {
                Imgproc.circle(mask, p, 1, Scalar(255.0), -1)
            }
            Imgproc.medianBlur(rgb8, med, 3)
            med.copyTo(rgb8, mask)
        } finally {
            med.release()
            mask.release()
        }
    }

    /**
     * Repair only [points] on a CV_32FC3 linear frame, in place.
     *
     * The replacement is the per-channel median of the 8 neighbours, excluding
     * neighbours that are themselves in the hot set. That keeps a 2-3 px defect
     * cluster from using its own hot pixels as the replacement value.
     */
    fun repairSparseLinear(frame: Mat, points: Collection<Point>) {
        if (points.isEmpty() || frame.empty() || frame.channels() != 3) return
        val w = frame.cols()
        val h = frame.rows()
        val hot = HashSet<Long>(points.size * 2)
        for (p in points) {
            val x = p.x.toInt()
            val y = p.y.toInt()
            if (x in 0 until w && y in 0 until h) hot.add(key(x, y, w))
        }
        val patchData = FloatArray(3 * 9)
        val center = DoubleArray(3)
        val values = DoubleArray(8)
        for (p in points) {
            val x = p.x.toInt()
            val y = p.y.toInt()
            if (x < 1 || y < 1 || x >= w - 1 || y >= h - 1) continue
            val roi = Rect(x - 1, y - 1, 3, 3)
            val patch = Mat(frame, roi)
            try {
                patch.get(0, 0, patchData)
                for (c in 0 until 3) {
                    var n = 0
                    for (i in 0 until 9) {
                        if (i == 4) continue
                        val px = x - 1 + (i % 3)
                        val py = y - 1 + (i / 3)
                        if (hot.contains(key(px, py, w))) continue
                        values[n++] = patchData[i * 3 + c].toDouble()
                    }
                    if (n < 3) {
                        n = 0
                        for (i in 0 until 9) {
                            if (i == 4) continue
                            values[n++] = patchData[i * 3 + c].toDouble()
                        }
                    }
                    center[c] = median(values, n)
                }
                frame.put(y, x, *center)
            } finally {
                patch.release()
            }
        }
    }

    /**
     * Convert a preview-scale hot-pixel map into full-resolution repair points.
     *
     * Each preview point is expanded to a 3x3 block: the preview is sampled 2-4x
     * down, and demosaic spreads a single sensor defect over a few pixels.
     */
    fun expandToFullRes(
        previewPoints: Collection<Point>,
        previewWidth: Int,
        previewHeight: Int,
        fullWidth: Int,
        fullHeight: Int
    ): List<Point> {
        if (previewPoints.isEmpty() || previewWidth <= 0 || previewHeight <= 0) return emptyList()
        val sx = fullWidth.toDouble() / previewWidth
        val sy = fullHeight.toDouble() / previewHeight
        val seen = HashSet<Long>(previewPoints.size * 16)
        val output = ArrayList<Point>(previewPoints.size * 9)
        for (p in previewPoints) {
            val cx = p.x * sx
            val cy = p.y * sy
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val x = (cx + dx).toInt()
                    val y = (cy + dy).toInt()
                    if (x < 1 || y < 1 || x >= fullWidth - 1 || y >= fullHeight - 1) continue
                    if (seen.add(key(x, y, fullWidth))) output.add(Point(x.toDouble(), y.toDouble()))
                }
            }
        }
        return output
    }

    /**
     * Linear-space fallback (used only by the synthetic test / an input without a
     * usable preview): detect isolated defects directly on a CV_32FC3 frame.
     */
    fun detectIsolatedLinear(frame: Mat, maxArea: Int = 4): List<Point> {
        if (frame.empty() || frame.channels() != 3) return emptyList()
        val gray = Mat()
        val med = Mat()
        val diff = Mat()
        val mask = Mat()
        val mask8 = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            Imgproc.cvtColor(frame, gray, Imgproc.COLOR_RGB2GRAY)
            Imgproc.medianBlur(gray, med, 3)
            Core.subtract(gray, med, diff)
            Imgproc.threshold(diff, mask, LINEAR_DELTA, 255.0, Imgproc.THRESH_BINARY)
            mask.convertTo(mask8, CvType.CV_8U)
            val n = Imgproc.connectedComponentsWithStats(mask8, labels, stats, centroids, 8, CvType.CV_32S)
            val points = ArrayList<Point>()
            for (i in 1 until n) {
                val area = stats.get(i, 4)[0].toInt()
                if (area < 1 || area > maxArea) continue
                if (stats.get(i, 2)[0] > 5 || stats.get(i, 3)[0] > 5) continue
                val cx = centroids.get(i, 0)[0]
                val cy = centroids.get(i, 1)[0]
                val xi = cx.toInt().coerceIn(0, gray.cols() - 1)
                val yi = cy.toInt().coerceIn(0, gray.rows() - 1)
                if (gray.get(yi, xi)[0] < 0.03) continue
                points.add(Point(cx, cy))
            }
            return points
        } finally {
            centroids.release()
            stats.release()
            labels.release()
            mask8.release()
            mask.release()
            diff.release()
            med.release()
            gray.release()
        }
    }

    /**
     * Remove the faint, isolated fixed-pattern trails the per-frame repair cannot
     * see.
     *
     * The preview map repairs the bright, stable warm pixels in sensor coordinates
     * BEFORE warping, which is where a fixed defect must be handled. But a warm
     * pixel only ~2 sigma above the sky is invisible in any single frame, while the
     * N-frame average lowers the noise so the defect becomes a 1-pixel dash. There
     * is no per-frame threshold that can separate that from noise without also
     * flagging fixed-pattern noise across 7% of the frame (measured: a 2 sigma
     * persistence map produced a 898k-pixel mask and brightened star halos).
     *
     * The stack is the right place to measure it: the defect is now ~4 sigma above
     * the averaged noise. Restrict the mask to a STRICTLY isolated pixel (at most
     * 2 of its 8 neighbours cross the same threshold), so star cores (whose
     * neighbours are bright) are never touched, and repair with a 3x3 median. The
     * 4 sigma / 1-pixel form measured 2,275 -> 354 spikes on the 8 Pro burst for a
     * 5% star-peak cost; a 5x5 median at 3.5 sigma repaired 224k pixels and
     * brightened halos, so do not widen it.
     */
    fun removeIsolatedDefects(stack: Mat, onLog: (String) -> Unit = {}): Int {
        if (stack.empty() || stack.channels() != 3) return 0
        val gray = Mat()
        val med = Mat()
        val diff = Mat()
        val absDiff = Mat()
        val maskF = Mat()
        val mask = Mat()
        val neighbours = Mat()
        val isolated = Mat()
        val isolatedF = Mat()
        val clean = Mat()
        try {
            Imgproc.cvtColor(stack, gray, Imgproc.COLOR_RGB2GRAY)
            Imgproc.medianBlur(gray, med, 5)
            Core.subtract(gray, med, diff)
            Core.absdiff(diff, Scalar(0.0), absDiff)
            // |diff| median == 0.6745 sigma for Gaussian noise.
            val sigma = StarStackStages.medianOf(absDiff) / 0.6745
            val threshold = maxOf(4.0 * sigma, 0.5 / 255.0)
            Imgproc.threshold(diff, maskF, threshold, 1.0, Imgproc.THRESH_BINARY)
            Imgproc.boxFilter(maskF, neighbours, CvType.CV_32F, Size(3.0, 3.0))
            Core.subtract(neighbours, maskF, neighbours)
            Core.compare(neighbours, Scalar(2.0), isolated, Core.CMP_LE)
            isolated.convertTo(isolatedF, CvType.CV_32F, 1.0 / 255.0)
            Core.multiply(maskF, isolatedF, maskF)
            maskF.convertTo(mask, CvType.CV_8U, 255.0)
            val kernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT, Size(3.0, 3.0)
            )
            Imgproc.dilate(mask, mask, kernel)
            kernel.release()
            Imgproc.medianBlur(stack, clean, 3)
            clean.copyTo(stack, mask)
            val repaired = Core.countNonZero(mask)
            onLog(
                "isolated defects sigma=${"%.5f".format(sigma)} " +
                    "threshold=${"%.5f".format(threshold)} repaired=$repaired"
            )
            return repaired
        } finally {
            clean.release()
            isolatedF.release()
            isolated.release()
            neighbours.release()
            mask.release()
            maskF.release()
            absDiff.release()
            diff.release()
            med.release()
            gray.release()
        }
    }

    /**
     * Compact, high-confidence defects in one UNALIGNED frame (sensor coordinates).
     *
     * Unlike [detectIsolatedLinear] this uses a high threshold and a strict area cap,
     * so only 1-2 pixel blobs qualify. Extended structures (a star core's rim, a
     * diffraction spike) are rejected by the area/width test even though they clear
     * the threshold, which is what lets this run on a 40-frame stack without eating
     * star edges.
     */
    fun detectCompactDefects(
        frame: Mat,
        kSigma: Double = 20.0,
        maxArea: Int = 2
    ): List<Point> {
        if (frame.empty() || frame.channels() != 3) return emptyList()
        val channels = ArrayList<Mat>(3)
        val med = Mat()
        val diff = Mat()
        val absDiff = Mat()
        val maxDev = Mat()
        val mask32 = Mat()
        val mask8 = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        try {
            // A single-channel red/blue defect is only ~1/3 as strong in luma, so
            // detect on the MAXIMUM absolute deviation of the three channels. The
            // threshold uses the green-channel noise (the dominant, representative
            // channel) instead of three full-resolution medians.
            Core.split(frame, channels)
            var sigma = 0.0
            for (c in 0 until 3) {
                Imgproc.medianBlur(channels[c], med, 3)
                Core.subtract(channels[c], med, diff)
                Core.absdiff(diff, Scalar(0.0), absDiff)
                if (c == 0) {
                    absDiff.copyTo(maxDev)
                } else {
                    Core.max(maxDev, absDiff, maxDev)
                }
                if (c == 1) {
                    sigma = StarStackStages.medianOf(absDiff) / 0.6745
                }
            }
            val threshold = maxOf(kSigma * sigma, 2.0 / 255.0)
            Imgproc.threshold(maxDev, mask32, threshold, 255.0, Imgproc.THRESH_BINARY)
            mask32.convertTo(mask8, CvType.CV_8U)
            val n = Imgproc.connectedComponentsWithStats(
                mask8, labels, stats, centroids, 8, CvType.CV_32S
            )
            val points = ArrayList<Point>()
            for (i in 1 until n) {
                val area = stats.get(i, 4)[0].toInt()
                if (area < 1 || area > maxArea) continue
                if (stats.get(i, 2)[0] > 3 || stats.get(i, 3)[0] > 3) continue
                points.add(Point(centroids.get(i, 0)[0], centroids.get(i, 1)[0]))
            }
            return points
        } finally {
            for (c in channels) c.release()
            centroids.release()
            stats.release()
            labels.release()
            mask8.release()
            mask32.release()
            maxDev.release()
            absDiff.release()
            diff.release()
            med.release()
        }
    }

    /**
     * Turn an accumulated sensor-coordinate count map into a dilated repair mask.
     * A defect must recur in at least half the frames (and at least 3).
     */
    fun persistentPointMask(
        counts: Mat,
        frames: Int,
        minCount: Int = 3,
        fraction: Double = 0.5
    ): Mat {
        val threshold = maxOf(minCount, kotlin.math.ceil(frames * fraction).toInt())
        val mask = Mat()
        Core.compare(counts, Scalar(threshold.toDouble()), mask, Core.CMP_GE)
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        Imgproc.dilate(mask, mask, kernel)
        kernel.release()
        return mask
    }

    /**
     * Remove isolated 1-2 pixel defects from a LARGE stack.
     *
     * For N >= 10 the averaged noise is so low that a fixed-pattern dot is tens of
     * sigma above it, but a neighbour-count test also flags the 1-pixel rim of every
     * star (the rim has one bright neighbour inside). A connected-component AREA
     * test separates them: a defect is a 1-2 px blob, a star rim is a long ring.
     * Measured on the 40-frame 4a stack: 7,725 -> 2,455 spikes and the star p99
     * actually rose (122 -> 130), i.e. no star dimming. A 3x3 median repairs the
     * accepted pixels; a star's area is far above the cap and is never touched.
     */
    fun removeCompactStackDefects(
        stack: Mat,
        kSigma: Double = 15.0,
        onLog: (String) -> Unit = {}
    ): Int {
        if (stack.empty() || stack.channels() != 3) return 0
        val w = stack.cols()
        val h = stack.rows()
        val channels = ArrayList<Mat>(3)
        val med = Mat()
        val diff = Mat()
        val absDiff = Mat()
        val maxDev = Mat()
        val mask32 = Mat()
        val mask8 = Mat()
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        val mask = Mat()
        val clean = Mat()
        try {
            Core.split(stack, channels)
            var sigma = 0.0
            for (c in 0 until 3) {
                Imgproc.medianBlur(channels[c], med, 3)
                Core.subtract(channels[c], med, diff)
                Core.absdiff(diff, Scalar(0.0), absDiff)
                if (c == 0) absDiff.copyTo(maxDev) else Core.max(maxDev, absDiff, maxDev)
                if (c == 1) sigma = StarStackStages.medianOf(absDiff) / 0.6745
            }
            val threshold = maxOf(kSigma * sigma, 1.0 / 255.0)
            Imgproc.threshold(maxDev, mask32, threshold, 255.0, Imgproc.THRESH_BINARY)
            mask32.convertTo(mask8, CvType.CV_8U)
            val n = Imgproc.connectedComponentsWithStats(
                mask8, labels, stats, centroids, 8, CvType.CV_32S
            )
            val keep = BooleanArray(n)
            var accepted = 0
            for (i in 1 until n) {
                val area = stats.get(i, 4)[0].toInt()
                if (area < 1 || area > 2) continue
                if (stats.get(i, 2)[0] > 3 || stats.get(i, 3)[0] > 3) continue
                keep[i] = true
                accepted++
            }
            val labelData = IntArray(w * h)
            labels.get(0, 0, labelData)
            val maskBytes = ByteArray(w * h)
            for (idx in maskBytes.indices) {
                if (keep[labelData[idx]]) maskBytes[idx] = 255.toByte()
            }
            mask.create(h, w, CvType.CV_8U)
            mask.put(0, 0, maskBytes)
            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
            Imgproc.dilate(mask, mask, kernel)
            kernel.release()
            Imgproc.medianBlur(stack, clean, 3)
            clean.copyTo(stack, mask)
            val repaired = Core.countNonZero(mask)
            onLog(
                "compact stack defects sigma=${"%.5f".format(sigma)} " +
                    "threshold=${"%.5f".format(threshold)} blobs=$accepted " +
                    "repaired=$repaired"
            )
            return repaired
        } finally {
            clean.release()
            mask.release()
            centroids.release()
            stats.release()
            labels.release()
            mask8.release()
            mask32.release()
            maxDev.release()
            absDiff.release()
            diff.release()
            med.release()
            for (c in channels) c.release()
        }
    }

    private fun median(values: DoubleArray, n: Int): Double {
        if (n <= 0) return 0.0
        val copy = values.copyOf(n)
        copy.sort()
        return if (n % 2 == 1) copy[n / 2] else 0.5 * (copy[n / 2 - 1] + copy[n / 2])
    }

    private fun key(x: Int, y: Int, width: Int): Long = y.toLong() * width + x
}
