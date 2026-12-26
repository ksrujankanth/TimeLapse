package com.dan.timelapse.deepsky

import com.dan.timelapse.raw.RawDecoder
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.asinh
import kotlin.math.max

/**
 * The linear-space stages of Star Stack, split out so they can be driven directly
 * by an instrumented test without a FramesInput.
 */
object StarStackStages {

    /**
     * Skyglow removal + colour neutralisation.
     *
     * The 1/4-res proxy is morphologically opened BEFORE the Gaussian sees it, so
     * stars and compact bright structures cannot pull the background model down
     * (which produced dark halos around bright stars in the first prototype).
     * The model is per-channel and the sky is neutralised with a residual offset,
     * not a source gain: multiplying the already-flat residual by, say, 1.95 for
     * blue only amplified blue noise on a sodium sky and made the result blue.
     *
     * @return the residual per-channel offsets applied.
     */
    fun removeSkyglowAndNeutralize(
        stack: Mat,
        onLog: (String) -> Unit = {}
    ): DoubleArray {
        val w = stack.cols()
        val h = stack.rows()
        val sw = max(1, w / 4)
        val sh = max(1, h / 4)
        val small = Mat()
        val opened = Mat()
        val blurred = Mat()
        val model = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(9.0, 9.0))
        try {
            Imgproc.resize(
                stack, small, Size(sw.toDouble(), sh.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            Imgproc.morphologyEx(small, opened, Imgproc.MORPH_OPEN, kernel)
            Imgproc.GaussianBlur(
                opened, blurred, Size(0.0, 0.0),
                0.06 * max(sw, sh).toDouble()
            )
            Imgproc.resize(
                blurred, model, Size(w.toDouble(), h.toDouble()),
                0.0, 0.0, Imgproc.INTER_CUBIC
            )
            Core.subtract(stack, model, stack)
            Core.add(stack, Scalar(0.002, 0.002, 0.002), stack)

            // The model is per-channel, so it already removes the colour cast of the
            // skyglow. A multiplicative source gain would then amplify the channel
            // with the smallest background (blue on a sodium sky) and make the sky
            // blue. Neutralise the residual instead: a per-channel mean offset.
            val residualSmall = Mat()
            val residualMeans = try {
                Imgproc.resize(
                    stack, residualSmall, Size(sw.toDouble(), sh.toDouble()),
                    0.0, 0.0, Imgproc.INTER_AREA
                )
                Core.mean(residualSmall)
            } finally {
                residualSmall.release()
            }
            val refMean = residualMeans.`val`[1]
            val offsets = doubleArrayOf(
                residualMeans.`val`[0] - refMean,
                0.0,
                residualMeans.`val`[2] - refMean
            )
            Core.subtract(
                stack, Scalar(offsets[0], offsets[1], offsets[2]), stack
            )
            onLog(
                "skyglow ${sw}x$sh sigma=${"%.1f".format(0.06 * max(sw, sh))}; " +
                    "residual offsets=${"%.5f".format(offsets[0])}/" +
                    "${"%.5f".format(offsets[2])}"
            )
            return offsets
        } finally {
            kernel.release()
            model.release()
            blurred.release()
            opened.release()
            small.release()
        }
    }

    /**
     * Apply the camera white balance and the camera -> linear sRGB matrix ONCE,
     * after the frames have been averaged.
     *
     * LibRaw normally applies both per frame. On a phone RAW burst that multiplies
     * single-frame noise by roughly 2-3x (WB gains on R/B, then a matrix with large
     * negative off-diagonal terms) and turns a one-channel warm pixel into a
     * saturated RGB speckle that no per-channel outlier rejection can attribute to
     * a single defect. Averaging in camera colour space and transforming the
     * finished stack keeps the same colour, with far less noise.
     */
    fun applyCameraColor(
        stack: Mat,
        color: RawDecoder.CameraColor?,
        onLog: (String) -> Unit = {}
    ) {
        if (color == null) return
        val wb = color.wb
        val matrixValues = color.matrix
        if (wb.size < 3 || wb.any { !it.isFinite() || it <= 0f }) return
        if (matrixValues.size != 9 || matrixValues.any { !it.isFinite() }) return
        val maxWb = (wb[0].coerceAtLeast(wb[1])).coerceAtLeast(wb[2])
        if (maxWb <= 0f) return
        val gains = doubleArrayOf(
            (wb[0] / maxWb).toDouble(),
            (wb[1] / maxWb).toDouble(),
            (wb[2] / maxWb).toDouble()
        )
        val matrix = Mat(3, 3, CvType.CV_32F)
        val out = Mat()
        try {
            Core.multiply(stack, Scalar(gains[0], gains[1], gains[2]), stack)
            matrix.put(0, 0, matrixValues)
            Core.transform(stack, out, matrix)
            out.copyTo(stack)
            Core.max(stack, Scalar(0.0, 0.0, 0.0), stack)
            onLog(
                "camera colour wb=${"%.3f".format(gains[0])}/" +
                    "${"%.3f".format(gains[1])}/${"%.3f".format(gains[2])} " +
                    "matrix=${"%.2f".format(matrixValues[0])},..." +
                    "${"%.2f".format(matrixValues[8])}"
            )
        } finally {
            matrix.release()
            out.release()
        }
    }

    /** Black-point alignment + asinh stretch. Mutates [stack] in place. */
    fun stretch(
        stack: Mat,
        skyTarget: Double = StarStackMath.TARGET_SKY,
        onLog: (String) -> Unit = {}
    ): Double {
        val gray = Mat()
        val dev = Mat()
        // Full-resolution CV_32FC3 scratch. It MUST be released: on 32-bit
        // armeabi-v7a this single ~150 MB buffer per call fragmented the native
        // address space when several full-res stage tests ran in one process
        // (the backgroundExtraction... class-order flake).
        val sq = Mat()
        try {
            Imgproc.cvtColor(stack, gray, Imgproc.COLOR_RGB2GRAY)
            // The city skyline is bright and occupies ~10-15% of a phone frame.
            // A global mean/stddev is pulled upward by those lights: on the 4a
            // 40-frame stack it produced sd=0.021 and a black point of -0.0128,
            // which lifted the whole sky to grey. The median/MAD of luminance are
            // sky-dominated, so the foreground cannot move the black point.
            val median = medianOf(gray)
            Core.absdiff(gray, Scalar(median), dev)
            val mad = medianOf(dev)
            val sigma = (1.4826 * mad).coerceAtLeast(1e-6)
            // Sky-anchored stretch. The old solver aimed the 99.5th percentile at
            // 0.75; on a city frame that percentile is a streetlight (0.085), so it
            // demanded beta ~10000, hit the 200 cap, and mapped the sky to 5/255.
            // Anchor on the sky median instead: black at -2.1 sigma keeps the
            // noise trough quiet, and beta puts the sky at ~14/255 regardless of
            // how bright the lights are.
            val black = StarStackMath.blackPoint(median, sigma)
            val beta = StarStackMath.autoBeta(median, sigma, target = skyTarget)
            val sky = StarStackMath.asinhValue(median, black, beta)

            Core.subtract(stack, Scalar(black, black, black), stack)
            val norm = 1.0 / (1.0 - black).coerceAtLeast(1e-6)
            Core.multiply(stack, Scalar(norm, norm, norm), stack)
            Core.max(stack, Scalar(0.0, 0.0, 0.0), stack)
            Core.multiply(stack, Scalar(beta, beta, beta), stack)
            Core.multiply(stack, stack, sq)
            Core.add(sq, Scalar(1.0, 1.0, 1.0), sq)
            Core.sqrt(sq, sq)
            Core.add(stack, sq, stack)
            Core.log(stack, stack)
            val inv = 1.0 / asinh(beta)
            Core.multiply(stack, Scalar(inv, inv, inv), stack)
            Core.min(stack, Scalar(1.0, 1.0, 1.0), stack)
            onLog(
                "stretch median=${"%.5f".format(median)} sigma=${"%.5f".format(sigma)} " +
                    "black=${"%.5f".format(black)} beta=${"%.0f".format(beta)} " +
                    "sky=${"%.3f".format(sky)} target=${"%.3f".format(skyTarget)}"
            )
            return beta
        } finally {
            sq.release()
            dev.release()
            gray.release()
        }
    }

    /**
     * Chroma-only 3x3 median. The 4a's ISO 55 sky still carries single-pixel red/
     * blue speckle after stacking; smoothing Cr/Cb removes it without touching the
     * luminance, so stars keep their sharpness.
     */
    fun denoiseChroma(stack: Mat, onLog: (String) -> Unit = {}) {
        val ycrcb = Mat()
        val channels = ArrayList<Mat>(3)
        val cr = Mat()
        val cb = Mat()
        try {
            Imgproc.cvtColor(stack, ycrcb, Imgproc.COLOR_RGB2YCrCb)
            Core.split(ycrcb, channels)
            Imgproc.medianBlur(channels[1], cr, 3)
            Imgproc.medianBlur(channels[2], cb, 3)
            channels[1].release()
            channels[2].release()
            channels[1] = cr
            channels[2] = cb
            Core.merge(channels, ycrcb)
            Imgproc.cvtColor(ycrcb, stack, Imgproc.COLOR_YCrCb2RGB)
            Core.min(stack, Scalar(1.0, 1.0, 1.0), stack)
            Core.max(stack, Scalar(0.0, 0.0, 0.0), stack)
            onLog("chroma denoise 3x3 applied")
        } finally {
            cb.release()
            cr.release()
            for (c in channels) c.release()
            ycrcb.release()
        }
    }

    /**
     * Median of a CV_32F image via a 4096-bin histogram. Handles negative values
     * (the background-subtracted sky can dip below zero).
     */
    internal fun medianOf(values: Mat): Double {
        val bins = 4096
        val mm = Core.minMaxLoc(values)
        val lo = mm.minVal
        val hi = mm.maxVal
        if (!hi.isFinite() || hi - lo < 1e-12) return lo
        val scale = (bins - 1).toDouble() / (hi - lo)
        val quant = Mat()
        val hist = Mat()
        val histSize = MatOfInt(bins)
        val ranges = MatOfFloat(0f, bins.toFloat())
        val channels = MatOfInt(0)
        val empty = Mat()
        try {
            values.convertTo(quant, CvType.CV_16U, scale, -lo * scale)
            Imgproc.calcHist(listOf(quant), channels, empty, hist, histSize, ranges)
            var total = 0.0
            for (i in 0 until bins) total += hist.get(i, 0)[0]
            if (total <= 0.0) return lo
            var acc = 0.0
            var bin = 0
            while (bin < bins - 1) {
                acc += hist.get(bin, 0)[0]
                if (acc >= total / 2.0) break
                bin++
            }
            return lo + (bin + 0.5) / scale
        } finally {
            empty.release()
            channels.release()
            ranges.release()
            histSize.release()
            hist.release()
            quant.release()
        }
    }

    /**
     * Crop to the rectangle covered by every warped frame. Row/column sums of a
     * coverage mask avoid findNonZero's ~96 MB point matrix at 12 MP.
     */
    fun cropToCoverage(
        stack: Mat,
        coverage: Mat,
        onLog: (String) -> Unit = {}
    ): Mat {
        val w = stack.cols()
        val h = stack.rows()
        val colSum = Mat()
        val rowSum = Mat()
        try {
            Core.reduce(coverage, colSum, 0, Core.REDUCE_SUM, CvType.CV_64F)
            Core.reduce(coverage, rowSum, 1, Core.REDUCE_SUM, CvType.CV_64F)
            val fullCol = h * 255.0
            val fullRow = w * 255.0
            var left = 0
            while (left < w && colSum.get(0, left)[0] < fullCol - 1.0) left++
            var right = w - 1
            while (right > left && colSum.get(0, right)[0] < fullCol - 1.0) right--
            var top = 0
            while (top < h && rowSum.get(top, 0)[0] < fullRow - 1.0) top++
            var bottom = h - 1
            while (bottom > top && rowSum.get(bottom, 0)[0] < fullRow - 1.0) bottom--
            val inset = 2
            left += inset
            top += inset
            right -= inset
            bottom -= inset
            if (right - left < w / 2 || bottom - top < h / 2) return stack
            val rect = Rect(left, top, right - left + 1, bottom - top + 1)
            if (rect.x == 0 && rect.y == 0 && rect.width == w && rect.height == h) return stack
            val cropped = Mat(stack, rect).clone()
            onLog("cropped to coverage ${rect.width}x${rect.height} at (${rect.x},${rect.y})")
            return cropped
        } finally {
            rowSum.release()
            colSum.release()
        }
    }
}
