package com.dan.timelapse.deepsky

import android.util.Log
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.VideoFramesInput
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.output.StillFrameWriter
import com.dan.timelapse.raw.RawDecoder
import com.dan.timelapse.stabilization.Affine
import com.dan.timelapse.stabilization.DEFAULT_CROP_ZOOM
import com.dan.timelapse.stabilization.StackCanvasMath
import com.dan.timelapse.stabilization.StackCanvasPlan
import com.dan.timelapse.stabilization.StabilizationCanvasMode
import com.dan.timelapse.stabilization.StabilizationCropOverflow
import com.dan.timelapse.utils.TransformMath
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Star Stack — a deep-sky still from a photo sequence.
 *
 * Six deterministic stages, all in linear float32 until the final asinh stretch:
 *  1. linear decode in CAMERA colour space (LibRaw gamma 1,1 / no_auto_bright,
 *     unit WB, no sRGB matrix),
 *  2. fixed-pattern hot-pixel repair (persistent sparse map from the previews),
 *  3. constellation registration (phase correlation + ECC affine, RANSAC
 *     homography when the corners need it),
 *  4. two-pass per-pixel Winsorized mean (mean + variance, then a clipped mean),
 *  5. as-shot WB + camera->sRGB matrix applied once to the finished stack,
 *  6. star-free skyglow extraction (morphological opening + Gaussian), background
 *     median colour neutralisation, and a sky-anchored asinh stretch.
 *
 * Measured on the real Pixel 4a city burst (10-13 px star FWHM) and Pixel 8 Pro
 * dark-sky burst (3-4 px), alignment residuals were 0.04-0.61 px.
 *
 * Multi-run mosaic (Dec 14 2026) stacks each session run independently in linear
 * space, normalises its background, registers the run reference fields, matches
 * overlap median/MAD, warps onto a clamped common canvas and feathers with a
 * distance transform before one shared stretch/denoise pass.
 */
class StarStackProcessor(
    private val framesInput: FramesInput,
    private val anchorIndex: Int,
    private val maxFrames: Int = 16
) {
    private companion object {
        const val TAG = "StarStack"
        const val MIN_FRAMES = 2
        const val MAX_FRAMES = 600
        const val PREVIEW_MAX_DIM = 1400
        const val MAX_HOT_POINTS = 5_000

        /** Keep a multi-run stitch bounded on a phone. The longest run pair wins. */
        const val MAX_MOSAIC_RUNS = 8
        const val MOSAIC_PROXY_LONG_EDGE = 640.0
        const val MIN_OVERLAP_PROXY_PIXELS = 100

        /**
         * Stop walking away from the reference after this many consecutive
         * rejections on BOTH sides. A run whose field drifted/re-aimed cannot
         * produce more matches far away; testing all 421 frames wasted minutes.
         */
        const val MAX_ALIGN_REJECT_STREAK = 16
        const val MIN_ALIGN_ATTEMPTS_BEFORE_FAIL = 24
    }

    var onProgress: ((current: Int, total: Int, status: String) -> Unit)? = null
    var cancelCheck: (() -> Boolean)? = null
    var writtenOutputFile: File? = null
    var failureMessage: String? = null

    /**
     * Debug hook: when set, the pre-stretch linear stack (after WB + colour
     * matrix, before skyglow removal) is written here as a 16-bit TIFF. Used by
     * the instrumented test to measure the true pixel sigma against Siril.
     */
    var linearDumpFile: File? = null

    /**
     * Explicit frames to stack, in source order. Set by the session run selector;
     * null keeps the automatic window around [anchorIndex]. The indices are
     * filtered to the RAW candidates so a DNG/JPEG folder still stacks only RAW.
     */
    var selectedFrameIndices: List<Int>? = null

    /** Number of runs blended into the last successful mosaic (1 = best-run fallback). */
    var lastMosaicRunCount: Int = 0

    /** The Transform tab (rotation + centre crop) applied to the fused result. */
    var outputTransform: MainViewModel.TransformState? = null

    /** Canvas policy from the Transform tab (unified for built-in alignment effects). */
    var canvasMode: StabilizationCanvasMode = StabilizationCanvasMode.CROP_TO_FILL
    var cropOverflow: StabilizationCropOverflow = StabilizationCropOverflow.EXPAND_CANVAS
    var maxCropZoom: Double = DEFAULT_CROP_ZOOM.toDouble()

    /** Per-effect controls from the Studio tray (defaults preserve measured output). */
    var repairHotPixels: Boolean = true
    var removeSkyglow: Boolean = true
    var denoiseChroma: Boolean = true

    /**
     * Display brightness the sky is stretched to (asinh target). 0.055 = 14/255 is
     * the tuned default; driven by the Studio "Sky brightness" slider.
     */
    var skyTarget: Double = StarStackMath.TARGET_SKY

    // ── Internal session-run preparation/stacking data ─────────────────────────
    private data class PreviewInfo(val index: Int, val field: StarField)

    private data class AlignedFrame(
        val index: Int,
        val matrix: Mat,
        val homography: Boolean,
        val residual: Double
    )

    private data class PreparedRun(
        val indices: List<Int>,
        val previewW: Int,
        val previewH: Int,
        val previewFrames: Int,
        val hotCounts: Mat?,
        val refInfo: PreviewInfo,
        val aligned: List<AlignedFrame>,
        val fullScale: Double,
        val referenceStars: List<StarTriangleMatcher.StarPos>,
        val width: Int,
        val height: Int,
        val canvasPlan: StackCanvasPlan
    ) {
        private var released = false

        fun release() {
            if (released) return
            released = true
            hotCounts?.release()
            for (a in aligned) a.matrix.release()
        }
    }

    private data class StackedRun(
        val stack: Mat,
        val coverage: Mat,
        val stacked: Int,
        val referenceIndex: Int,
        val referenceStars: List<StarTriangleMatcher.StarPos>,
        val width: Int,
        val height: Int
    )

    fun process(
        outputFile: File,
        format: ImageOutputFormat = ImageOutputFormat.TIFF
    ): Boolean {
        failureMessage = null
        writtenOutputFile = null
        lastMosaicRunCount = 0
        val total = framesInput.size
        if (total < MIN_FRAMES) {
            failureMessage = "Star Stack needs at least $MIN_FRAMES frames."
            return false
        }

        // A phone folder usually contains each shot as a DNG and a JPEG companion.
        // Stacking the JPEG as well would mix different exposures and processing;
        // use only RAW frames when the folder has any, otherwise use everything.
        val allRaw = (0 until total).filter { framesInput.isRawFrame(it) }
        // rawFrameCount counts RAW files only, so a JPEG-only sequence used to cap
        // the render at ONE frame (0 -> coerceAtLeast(1)) and fail with "Could not
        // find enough stars". Only use it when the selection is actually RAW.
        val available = if (allRaw.isNotEmpty()) framesInput.rawFrameCount else total
        val count = maxFrames.coerceIn(MIN_FRAMES, MAX_FRAMES)
            .coerceAtMost(available.coerceAtLeast(1))
        val candidates = if (allRaw.isNotEmpty()) allRaw else (0 until total).toList()
        if (candidates.size < MIN_FRAMES) {
            failureMessage = "Star Stack needs at least $MIN_FRAMES " +
                (if (allRaw.isNotEmpty()) "RAW frames." else "frames.")
            return false
        }
        val effectiveCount = count.coerceAtMost(candidates.size)
        val selected = selectedFrameIndices
        val indices: List<Int>
        val effectiveAnchor: Int
        val middleStart: Int
        val middleEnd: Int
        if (selected != null) {
            // A session run is an explicit list: stack exactly it (still filtered to
            // RAW when the folder has RAW, so its JPEG companions are not mixed in).
            val chosen = selected.asSequence()
                .filter { it in 0 until total }
                .filter { allRaw.isEmpty() || framesInput.isRawFrame(it) }
                .distinct()
                .sorted()
                .toList()
            if (chosen.size < MIN_FRAMES) {
                failureMessage = "The selected run has only ${chosen.size} usable frames."
                return false
            }
            indices = chosen
            effectiveAnchor = chosen[chosen.size / 2]
            middleStart = chosen[chosen.size / 4]
            middleEnd = chosen[(chosen.size * 3) / 4]
        } else {
            val anchorPos = candidates.indexOf(anchorIndex)
                .takeIf { it >= 0 } ?: (candidates.size / 2)
            var start = (anchorPos - effectiveCount / 2).coerceAtLeast(0)
            if (start + effectiveCount > candidates.size) {
                start = (candidates.size - effectiveCount).coerceAtLeast(0)
            }
            indices = candidates.subList(start, start + effectiveCount).toList()
            effectiveAnchor = if (anchorIndex in indices) anchorIndex
            else indices[indices.size / 2]
            middleStart = start + count / 4
            middleEnd = start + (count * 3) / 4
        }
        Log.i(
            TAG, "selection: ${indices.size}/${candidates.size} " +
                (if (allRaw.isNotEmpty()) "RAW" else "image") +
                " frames (max=$maxFrames, run=${selected != null}, anchor=$effectiveAnchor)"
        )

        // Four per-frame passes (find stars, align, measure, stack) plus finalize
        // and save. The old total omitted one pass, so the dialog hit 100% partway
        // through the stacking pass and stayed there during the final TIFF write.
        val progressTotal = indices.size * 4 + 4
        var progress = 0
        fun report(status: String) {
            onProgress?.invoke(progress.coerceAtMost(progressTotal), progressTotal, status)
        }
        fun advance() {
            progress++
        }
        fun cancelled(): Boolean = cancelCheck?.invoke() == true

        val prepared = prepareRun(
            indices, effectiveAnchor, middleStart, middleEnd, count,
            ::advance, ::report, ::cancelled, useCanvasPolicy = true
        ) ?: return false
        val runStack: StackedRun?
        try {
            runStack = stackPreparedRun(prepared, ::advance, ::report, ::cancelled)
        } finally {
            prepared.release()
        }
        if (runStack == null) return false
        return finishSingleRun(
            runStack, outputFile, format, ::advance, ::report, ::cancelled
        ) {
            progress = progressTotal
            report("Saved")
        }
    }

    /**
     * Stitch overlapping session runs into one wider linear-space mosaic.
     *
     * Each run is stacked independently, colour-transformed and 2D-background
     * removed. Run reference fields are registered with the triangle matcher;
     * only the connected overlapping cluster containing the largest run is
     * blended. If no other run overlaps, the largest run is written normally
     * (best-run fallback), never silently averaged with a different sky field.
     */
    fun processMosaic(
        runFrameSets: List<List<Int>>,
        outputFile: File,
        format: ImageOutputFormat = ImageOutputFormat.TIFF
    ): Boolean {
        failureMessage = null
        writtenOutputFile = null
        lastMosaicRunCount = 0
        val total = framesInput.size
        if (total < MIN_FRAMES) {
            failureMessage = "Star Stack needs at least $MIN_FRAMES frames."
            return false
        }
        val allRaw = (0 until total).filter { framesInput.isRawFrame(it) }
        val rawSet = if (allRaw.isNotEmpty()) allRaw.toHashSet() else null
        val rawCount = rawSet?.size ?: total
        if (rawCount < MIN_FRAMES) {
            failureMessage = "Star Stack needs at least $MIN_FRAMES " +
                (if (allRaw.isNotEmpty()) "RAW frames." else "frames.")
            return false
        }
        val normalized = runFrameSets.asSequence()
            .map { frames ->
                frames.asSequence()
                    .filter { it in 0 until total }
                    .filter { rawSet == null || it in rawSet }
                    .distinct()
                    .sorted()
                    .toList()
            }
            .filter { it.size >= MIN_FRAMES }
            .distinct()
            .toList()
        if (normalized.isEmpty()) {
            failureMessage = "No run has at least $MIN_FRAMES usable frames."
            return false
        }
        val runs = if (normalized.size > MAX_MOSAIC_RUNS) {
            Log.w(TAG, "mosaic capped at $MAX_MOSAIC_RUNS of ${normalized.size} runs")
            // Keep the longest runs and preserve their source order for determinism.
            val longest = normalized.sortedByDescending { it.size }
                .take(MAX_MOSAIC_RUNS).map { it.toSet() }.toSet()
            normalized.filter { it.toSet() in longest }
        } else normalized
        val totalFrames = runs.sumOf { it.size }
        val progressTotal = totalFrames * 4 + 4
        var progress = 0
        fun report(status: String) {
            onProgress?.invoke(progress.coerceAtMost(progressTotal), progressTotal, status)
        }
        fun advance() {
            progress++
        }
        fun cancelled(): Boolean = cancelCheck?.invoke() == true

        data class Candidate(val indices: List<Int>, val prepared: PreparedRun)
        val candidates = ArrayList<Candidate>()
        var firstFailure: String? = null
        try {
            for (runIndices in runs) {
                if (cancelled()) {
                    failureMessage = "Cancelled"
                    return false
                }
                val anchor = runIndices[runIndices.size / 2]
                val middleStart = runIndices[runIndices.size / 4]
                val middleEnd = runIndices[(runIndices.size * 3) / 4]
                val prep = prepareRun(
                    runIndices, anchor, middleStart, middleEnd, runIndices.size,
                    ::advance, ::report, ::cancelled, useCanvasPolicy = false
                )
                if (prep == null) {
                    Log.w(TAG, "mosaic skip ${runIndices.size}-frame run: $failureMessage")
                    if (firstFailure == null) firstFailure = failureMessage
                    failureMessage = null
                    continue
                }
                if (candidates.isNotEmpty() &&
                    (prep.width != candidates[0].prepared.width ||
                        prep.height != candidates[0].prepared.height)
                ) {
                    Log.w(
                        TAG,
                        "mosaic skip ${prep.width}x${prep.height} run != " +
                            "${candidates[0].prepared.width}x${candidates[0].prepared.height}"
                    )
                    prep.release()
                    continue
                }
                candidates.add(Candidate(runIndices, prep))
            }
            if (candidates.isEmpty()) {
                failureMessage = firstFailure ?: "Could not prepare any run for stacking."
                return false
            }

            // The base is the longest (most integrated) run; its coordinate frame is
            // the common canvas coordinate system before clamping.
            var basePos = 0
            for (i in candidates.indices) {
                if (candidates[i].indices.size > candidates[basePos].indices.size) basePos = i
            }

            // Pairwise constellation matches; each edge maps the neighbour INTO the
            // current run's coordinates.
            data class Edge(val to: Int, val toTransform: DoubleArray)
            val edges = Array(candidates.size) { ArrayList<Edge>() }
            for (i in candidates.indices) {
                for (j in i + 1 until candidates.size) {
                    val pi = candidates[i].prepared
                    val pj = candidates[j].prepared
                    if (pi.width != pj.width || pi.height != pj.height) continue
                    val jToI = StarMosaicMath.runToReferenceTransform(
                        pi.referenceStars, pj.referenceStars
                    )
                    if (jToI == null) continue
                    edges[i].add(Edge(j, jToI.model.copyOf()))
                    val inverse = StarMosaicMath.invert(jToI.model)
                    if (inverse != null) edges[j].add(Edge(i, inverse))
                    Log.i(
                        TAG,
                        "mosaic match run$i<-run$j inliers=${jToI.inliers} " +
                            "residual=${"%.2f".format(jToI.residualPx)} px " +
                            "rotation=${"%.1f".format(StarTriangleMatcher.rotationDegrees(jToI.model))} deg"
                    )
                }
            }

            val transforms = arrayOfNulls<DoubleArray>(candidates.size)
            val order = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            transforms[basePos] = StarMosaicMath.identity()
            queue.add(basePos)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                order.add(cur)
                for (e in edges[cur]) {
                    if (transforms[e.to] != null) continue
                    transforms[e.to] = StarMosaicMath.compose(
                        transforms[cur]!!, e.toTransform
                    )
                    queue.add(e.to)
                }
            }
            Log.i(
                TAG,
                "mosaic cluster ${order.size}/${candidates.size} runs " +
                    "frameCounts=${order.map { candidates[it].indices.size }}"
            )

            if (order.size < 2) {
                Log.i(
                    TAG,
                    "mosaic: no overlapping runs; stacking best run " +
                        "(${candidates[basePos].indices.size} frames)"
                )
                val prep = candidates[basePos].prepared
                val runStack = stackPreparedRun(prep, ::advance, ::report, ::cancelled)
                    ?: return false
                lastMosaicRunCount = 1
                return finishSingleRun(
                    runStack, outputFile, format, ::advance, ::report, ::cancelled
                ) {
                    progress = progressTotal
                    report("Saved")
                }
            }

            val canvasTransforms = order.map { transforms[it]!! }
            val w = candidates[basePos].prepared.width
            val h = candidates[basePos].prepared.height
            val canvas = StarMosaicMath.policyCanvasPlan(
                w, h, canvasTransforms, canvasMode, maxCropZoom, cropOverflow
            )
            Log.i(
                TAG,
                "mosaic canvas ${canvas.width}x${canvas.height} " +
                    "(bounds ${"%.0f".format(canvas.boundsWidth)}x" +
                    "${"%.0f".format(canvas.boundsHeight)}, scale=" +
                    "${"%.3f".format(canvas.scale)}, mode=$canvasMode, feather=" +
                    "${"%.0f".format(StarMosaicMath.FEATHER_PX)} px)"
            )
            val colorInfo = try {
                framesInput.linearColorInfo()
            } catch (e: Exception) {
                Log.w(TAG, "camera colour info unavailable for mosaic", e)
                null
            }

            val sumChannels = ArrayList<Mat>(3)
            for (c in 0 until 3) {
                sumChannels.add(Mat(canvas.height, canvas.width, CvType.CV_32FC1, Scalar(0.0)))
            }
            val weights = Mat(canvas.height, canvas.width, CvType.CV_32FC1, Scalar(0.0))
            var processed = 0
            try {
                for ((slot, candPos) in order.withIndex()) {
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return false
                    }
                    val prep = candidates[candPos].prepared
                    val runStack = stackPreparedRun(prep, ::advance, ::report, ::cancelled)
                    if (runStack == null) {
                        Log.w(TAG, "mosaic run$candPos failed to stack")
                        continue
                    }
                    val stackMat = runStack.stack
                    val coverage = runStack.coverage
                    var working: Mat? = null
                    try {
                        working = prepareMosaicLinear(runStack, colorInfo)
                        if (processed > 0) {
                            normalizeRunAgainstComposite(
                                working, coverage, canvas.transforms[slot],
                                canvas, sumChannels, weights
                            ) { Log.i(TAG, it) }
                        }
                        val blended = blendRunToCanvas(
                            working, coverage, canvas.transforms[slot],
                            canvas.width, canvas.height, sumChannels, weights
                        )
                        if (blended) processed++
                    } finally {
                        (working ?: stackMat).release()
                        coverage.release()
                    }
                }
                if (processed < 1) {
                    failureMessage = "Mosaic stitching produced no run."
                    return false
                }

                val weightsSafe = Mat()
                try {
                    Core.max(weights, Scalar(1e-6), weightsSafe)
                    for (ch in sumChannels) Core.divide(ch, weightsSafe, ch)
                } finally {
                    weightsSafe.release()
                }
                val cover = Mat()
                Core.compare(weights, Scalar(1e-6), cover, Core.CMP_GT)
                weights.release()
                val mosaic = Mat()
                Core.merge(sumChannels, mosaic)
                for (ch in sumChannels) ch.release()
                val fillMask = Mat()
                try {
                    Core.bitwise_not(cover, fillMask)
                    val stats = StarMosaicStages.skyStats(mosaic, cover, 20_000)
                    if (stats != null) {
                        mosaic.setTo(
                            Scalar(stats.medians[0], stats.medians[1], stats.medians[2]),
                            fillMask
                        )
                    } else {
                        mosaic.setTo(Scalar(0.002, 0.002, 0.002), fillMask)
                    }
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return false
                    }
                    // Final global background pass evens any residual run-to-run
                    // skyglow; per-run removal/normalization already happened before
                    // the warp, so the seam areas themselves are matched.
                    if (removeSkyglow) {
                        StarStackStages.removeSkyglowAndNeutralize(mosaic) { Log.i(TAG, it) }
                    }
                    advance()
                    report("Removing mosaic skyglow")
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return false
                    }
                    StarStackStages.stretch(mosaic, skyTarget = skyTarget) { Log.i(TAG, it) }
                    advance()
                    report("Cleaning mosaic colour")
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return false
                    }
                    if (denoiseChroma) {
                        StarStackStages.denoiseChroma(mosaic) { Log.i(TAG, it) }
                    }
                    // Uncovered canvas pixels are honest black outside the union.
                    mosaic.setTo(Scalar(0.0, 0.0, 0.0), fillMask)
                    report(saveStatus(format))
                    advance()
                    if (!writeFinal(mosaic, outputFile, format)) return false
                    writtenOutputFile = outputFile
                    lastMosaicRunCount = processed
                    progress = progressTotal
                    report("Saved")
                    Log.i(
                        TAG,
                        "saved mosaic ${outputFile.absolutePath} " +
                            "(${mosaic.cols()}x${mosaic.rows()}, runs=$processed, format=$format)"
                    )
                    return true
                } finally {
                    fillMask.release()
                    cover.release()
                    mosaic.release()
                }
            } finally {
                for (ch in sumChannels) if (!ch.empty()) ch.release()
                if (!weights.empty()) weights.release()
            }
        } finally {
            for (c in candidates) c.prepared.release()
        }
    }

    // ── Pass 1: previews, reference selection and within-run registration ──────
    private fun prepareRun(
        indices: List<Int>,
        effectiveAnchor: Int,
        middleStart: Int,
        middleEnd: Int,
        count: Int,
        advance: () -> Unit,
        report: (String) -> Unit,
        cancelled: () -> Boolean,
        useCanvasPolicy: Boolean
    ): PreparedRun? {
        val previews = ArrayList<PreviewInfo>(indices.size)
        val aligned = ArrayList<AlignedFrame>()
        var previewW = 0
        var previewH = 0
        var previewFrames = 0
        var hotCounts: Mat? = null
        var success = false
        try {
            for ((k, idx) in indices.withIndex()) {
                if (cancelled()) {
                    failureMessage = "Cancelled"
                    return null
                }
                var preview = framesInput.getStarPreviewFrame(idx)
                    ?: framesInput.getPreviewFrame(idx)
                    ?: readRgbFrame(idx)
                if (preview != null && !preview.empty() && framesInput is VideoFramesInput) {
                    val rgb = Mat()
                    try {
                        Imgproc.cvtColor(preview, rgb, Imgproc.COLOR_BGR2RGB)
                    } finally {
                        preview.release()
                    }
                    preview = rgb
                }
                if (preview == null || preview.empty()) {
                    preview?.release()
                    Log.w(TAG, "skip undecodable preview $idx")
                    advance()
                    continue
                }
                try {
                    if (previewW == 0) {
                        previewW = preview.cols()
                        previewH = preview.rows()
                        hotCounts = Mat.zeros(previewH, previewW, CvType.CV_32S)
                    }
                    if (preview.cols() != previewW || preview.rows() != previewH) {
                        Log.w(
                            TAG,
                            "preview $idx size ${preview.cols()}x${preview.rows()} " +
                                "!= ${previewW}x$previewH; skipped"
                        )
                        advance()
                        continue
                    }
                    previewFrames++
                    val hot = HotPixelFilter.detectIsolated(preview)
                    val counts = hotCounts
                    if (counts != null) {
                        for (p in hot) {
                            val x = p.x.toInt().coerceIn(0, previewW - 1)
                            val y = p.y.toInt().coerceIn(0, previewH - 1)
                            counts.put(y, x, counts.get(y, x)[0] + 1.0)
                        }
                    }
                    // Do NOT median-repair the preview before detection: the 8 Pro's
                    // stars are only ~1.7 px at preview scale and a 3x3 median
                    // erases their cores. The detected hot-pixel coordinates are
                    // excluded from the star list instead, and the persistent map is
                    // repaired only in the linear pass.
                    val field = StarDetector.detect(
                        preview,
                        maxDim = PREVIEW_MAX_DIM,
                        exclude = hot
                    )
                    Log.i(
                        TAG, "star preview $idx ${preview.cols()}x${preview.rows()} " +
                            "hot=${hot.size} stars=${field?.count ?: -1}"
                    )
                    if (field != null && field.count >= 3) previews.add(PreviewInfo(idx, field))
                } finally {
                    preview.release()
                }
                advance()
                report("Finding stars ${k + 1}/${indices.size}")
            }

            if (previews.size < 2) {
                failureMessage = "Could not find enough stars to align the sequence."
                return null
            }

            // Reference: the picked frame when it has a usable pattern, otherwise the
            // middle-half frame with the most stars (minimises the warp distance).
            val byIndex = previews.associateBy { it.index }
            val anchor = byIndex[effectiveAnchor]
            val middleBest = previews
                .filter { it.index in middleStart..middleEnd }
                .maxByOrNull { it.field.count }
            val refInfo = when {
                anchor != null && anchor.field.count >= 6 -> anchor
                middleBest != null -> middleBest
                else -> previews.maxByOrNull { it.field.count }
            } ?: run {
                failureMessage = "Could not select a reference frame."
                return null
            }
            if (refInfo.field.count < 5) {
                failureMessage = "Only ${refInfo.field.count} stars in the reference frame; " +
                    "Star Stack needs at least 5. Try a darker sky or a longer exposure."
                return null
            }

            val refMap = StarDetector.buildMap(refInfo.field)
            try {
                val identity = Mat(2, 3, CvType.CV_32F)
                identity.put(0, 0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
                aligned.add(AlignedFrame(refInfo.index, identity, false, 0.0))
                val fullScale = refInfo.field.detectionWidth.toDouble() /
                    framesInput.width.coerceAtLeast(1)

                // Try frames nearest the reference first. If a run has drifted or
                // was re-aimed, the coherent cluster is found immediately and the
                // walk can stop after a rejection streak instead of testing every
                // distant frame. The later stack still sorts by source index.
                val refPos = previews.indexOfFirst { it.index == refInfo.index }
                val alignOrder = if (refPos < 0) {
                    previews.indices.toList()
                } else {
                    previews.indices.filter { it != refPos }
                        .sortedBy { kotlin.math.abs(it - refPos) }
                }
                val alignTotal = alignOrder.size
                var attempted = 0
                var leftRejects = 0
                var rightRejects = 0
                report("Aligning 0/$alignTotal (${aligned.size} matched)")
                for (pos in alignOrder) {
                    val info = previews[pos]
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return null
                    }
                    val curMap = StarDetector.buildMap(info.field)
                    var accepted = false
                    try {
                        val result = StarAligner.align(
                            refMap, curMap, refInfo.field.points, info.field.points,
                            preferHomography = count > 15 || previews.size > 20
                        )
                        accepted = result != null &&
                            StarStackMath.alignmentUsable(result.cc, result.residualPx)
                        if (!accepted) {
                            Log.w(
                                TAG, "frame ${info.index} rejected: " +
                                    "cc=${result?.cc ?: -1.0} residual=${result?.residualPx ?: -1.0}"
                            )
                            result?.matrix?.release()
                        } else {
                            val scaled = scaleWarp(result!!.matrix, result.homography, fullScale)
                            result.matrix.release()
                            aligned.add(
                                AlignedFrame(info.index, scaled, result.homography, result.residualPx)
                            )
                            Log.i(
                                TAG, "frame ${info.index}: cc=${"%.3f".format(result.cc)} " +
                                    "residual=${"%.2f".format(result.residualPx)} px " +
                                    "homography=${result.homography}"
                            )
                        }
                    } finally {
                        curMap.release()
                    }
                    attempted++
                    if (pos < refPos) {
                        leftRejects = if (accepted) 0 else leftRejects + 1
                    } else {
                        rightRejects = if (accepted) 0 else rightRejects + 1
                    }
                    advance()
                    report("Aligning $attempted/$alignTotal (${aligned.size} matched)")

                    if (attempted >= MIN_ALIGN_ATTEMPTS_BEFORE_FAIL && aligned.size < 2) {
                        failureMessage = "Only ${aligned.size} frame aligned; the selection " +
                            "does not share one star field. Try Runs to pick a shorter run."
                        Log.w(
                            TAG,
                            "stopping alignment early: ${aligned.size} matched after " +
                                "$attempted/$alignTotal attempts"
                        )
                        return null
                    }
                    if (leftRejects >= MAX_ALIGN_REJECT_STREAK &&
                        rightRejects >= MAX_ALIGN_REJECT_STREAK
                    ) {
                        Log.w(
                            TAG, "stopping alignment after $attempted/$alignTotal attempts: " +
                                "${aligned.size} matched, " +
                                "$leftRejects/$rightRejects consecutive rejects"
                        )
                        break
                    }
                }
            } finally {
                refMap.release()
            }

            if (aligned.size < 2) {
                failureMessage = "Only ${aligned.size} frame aligned; need at least 2."
                return null
            }
            aligned.sortBy { it.index }

            val fullScale = refInfo.field.detectionWidth.toDouble() /
                framesInput.width.coerceAtLeast(1)
            val referenceStars = if (fullScale > 1e-9) {
                refInfo.field.points.map {
                    StarTriangleMatcher.StarPos(it.x / fullScale, it.y / fullScale)
                }
            } else {
                refInfo.field.points.map {
                    StarTriangleMatcher.StarPos(it.x, it.y)
                }
            }
            val planInput = if (useCanvasPolicy) {
                aligned.map { a ->
                    val m = a.matrix
                    Affine(
                        m.get(0, 0)[0].toDouble(), m.get(0, 1)[0].toDouble(),
                        m.get(0, 2)[0].toDouble(), m.get(1, 0)[0].toDouble(),
                        m.get(1, 1)[0].toDouble(), m.get(1, 2)[0].toDouble()
                    )
                }
            } else {
                emptyList()
            }
            val canvasPlan = if (useCanvasPolicy) {
                StackCanvasMath.plan(
                    width = framesInput.width,
                    height = framesInput.height,
                    transforms = planInput,
                    mode = canvasMode,
                    maxCropZoom = maxCropZoom,
                    cropOverflow = cropOverflow
                )
            } else {
                StackCanvasMath.plan(
                    width = framesInput.width,
                    height = framesInput.height,
                    transforms = emptyList(),
                    mode = StabilizationCanvasMode.FIXED_FRAME,
                    maxCropZoom = 1.0,
                    cropOverflow = StabilizationCropOverflow.REDUCE_TO_FIT
                )
            }
            Log.i(
                TAG,
                "canvas ${canvasMode}: ${canvasPlan.outputWidth}x${canvasPlan.outputHeight} " +
                    "expanded=${canvasPlan.expanded} scaledDown=${canvasPlan.scaledDown} " +
                    "zoom=${"%.3f".format(canvasPlan.zoom)} " +
                    "required=${"%.3f".format(canvasPlan.requiredZoom)}"
            )
            success = true
            return PreparedRun(
                indices = indices,
                previewW = previewW,
                previewH = previewH,
                previewFrames = previewFrames,
                hotCounts = hotCounts,
                refInfo = refInfo,
                aligned = aligned,
                fullScale = fullScale,
                referenceStars = referenceStars,
                width = framesInput.width,
                height = framesInput.height,
                canvasPlan = canvasPlan
            )
        } finally {
            if (!success) {
                for (a in aligned) a.matrix.release()
                hotCounts?.release()
            }
        }
    }

    // ── Pass 2: linear decode, hot-pixel repair, two-pass stack ────────────────
    private fun stackPreparedRun(
        prepared: PreparedRun,
        advance: () -> Unit,
        report: (String) -> Unit,
        cancelled: () -> Boolean
    ): StackedRun? {
        val aligned = prepared.aligned
        val hotFull = if (repairHotPixels) {
            buildFullResHotPoints(
                prepared.hotCounts, prepared.previewW, prepared.previewH, prepared.previewFrames
            )
        } else {
            Log.i(TAG, "hot-pixel repair disabled")
            emptyList()
        }
        Log.i(TAG, "hot pixels: ${hotFull.size} full-res coordinates")
        val w = prepared.width
        val h = prepared.height
        val cw = prepared.canvasPlan.outputWidth
        val ch = prepared.canvasPlan.outputHeight
        var sum: Mat? = null
        var sumSq: Mat? = null
        var mean: Mat? = null
        var sigma: Mat? = null
        var clipped: Mat? = null
        var clippedCount: Mat? = null
        var returnStack: Mat? = null
        var stacked = 0
        val coverage = Mat(ch, cw, CvType.CV_8U, Scalar(0.0))
        val validCount = Mat(ch, cw, CvType.CV_32F, Scalar(0.0))
        val srcMask = Mat(h, w, CvType.CV_8UC1, Scalar(255.0))
        val frameOffsets = DoubleArray(aligned.size)
        val valid = BooleanArray(aligned.size)
        var referenceMean = Double.NaN
        // Full-res sensor-coordinate map of COMPACT defects (1-2 px). Built
        // from the unaligned frames: a warm pixel stays at (x, y), a star moves.
        val hotCountsFull = if (repairHotPixels) {
            Mat.zeros(h, w, CvType.CV_16U)
        } else {
            Mat()
        }
        var sensorMask: Mat? = null
        var low: Mat? = null
        var high: Mat? = null
        var survivorCount: Mat? = null
        var meanGray: Mat? = null
        var sigmaLimitGray: Mat? = null
        var validF: Mat? = null
        var result: StackedRun? = null
        try {
            // Decode, repair, photometrically normalise and warp one frame onto
            // the chosen canvas. The valid mask marks pixels actually covered by
            // the warped frame, so uncovered margins never dilute the stack.
            fun warpOne(pos: Int, measure: Boolean): Pair<Mat, Mat>? {
                val a = aligned[pos]
                val linear = decodeLinearFrame(a.index)
                if (linear == null || linear.empty()) {
                    Log.w(TAG, "skip undecodable linear frame ${a.index}")
                    return null
                }
                if (linear.cols() != w || linear.rows() != h ||
                    linear.type() != CvType.CV_32FC3
                ) {
                    Log.w(
                        TAG, "frame ${a.index} geometry ${linear.cols()}x${linear.rows()} " +
                            "type=${linear.type()} != ${w}x$h CV_32FC3; skipped"
                    )
                    linear.release()
                    return null
                }
                try {
                    if (hotFull.isNotEmpty()) {
                        HotPixelFilter.repairSparseLinear(linear, hotFull)
                    }
                    if (measure) {
                        if (repairHotPixels && hotCountsFull.empty() == false) {
                            // Second-chance map at full resolution: the half-size preview
                            // map loses defects whose amplitude is split across the bin.
                            // Only compact 1-2 px blobs are counted, so star rims cannot
                            // enter the map.
                            val compact = HotPixelFilter.detectCompactDefects(linear)
                            for (p in compact) {
                                val x = p.x.toInt().coerceIn(0, w - 1)
                                val y = p.y.toInt().coerceIn(0, h - 1)
                                hotCountsFull.put(
                                    y, x, hotCountsFull.get(y, x)[0] + 1.0
                                )
                            }
                        }
                    } else {
                        // Repair the recurring compact defects in SENSOR coordinates,
                        // BEFORE the warp. Repairing after the warp is what turns a
                        // fixed pixel into a 3-8 px coloured dash.
                        if (repairHotPixels) sensorMask?.let { mask ->
                            if (!mask.empty()) {
                                val med3 = Mat()
                                Imgproc.medianBlur(linear, med3, 3)
                                med3.copyTo(linear, mask)
                                med3.release()
                            }
                        }
                    }
                    if (measure) {
                        val m = Core.mean(linear)
                        val frameMean = (m.`val`[0] + m.`val`[1] + m.`val`[2]) / 3.0
                        if (referenceMean.isNaN()) referenceMean = frameMean
                        frameOffsets[pos] =
                            StarStackMath.photometricOffset(frameMean, referenceMean)
                    }
                    val offset = frameOffsets[pos]
                    if (kotlin.math.abs(offset) > 1e-6) {
                        Core.subtract(linear, Scalar(offset, offset, offset), linear)
                    }

                    val warped = Mat()
                    val validMask = Mat()
                    val destination = Size(cw.toDouble(), ch.toDouble())
                    val canvas = prepared.canvasPlan.canvasTransform
                    if (a.homography) {
                        val hd = DoubleArray(9) { k ->
                            a.matrix.get(k / 3, k % 3)[0].toDouble()
                        }
                        val composed = StackCanvasMath.composeWithHomography(canvas, hd)
                        val hm = Mat(3, 3, CvType.CV_32F)
                        try {
                            hm.put(0, 0, FloatArray(9) { composed[it].toFloat() })
                            Imgproc.warpPerspective(
                                linear, warped, hm, destination,
                                Imgproc.INTER_LANCZOS4, Core.BORDER_CONSTANT, Scalar(0.0)
                            )
                            Imgproc.warpPerspective(
                                srcMask, validMask, hm, destination,
                                Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
                            )
                        } finally {
                            hm.release()
                        }
                    } else {
                        val frameToRef = Affine(
                            a.matrix.get(0, 0)[0].toDouble(), a.matrix.get(0, 1)[0].toDouble(),
                            a.matrix.get(0, 2)[0].toDouble(), a.matrix.get(1, 0)[0].toDouble(),
                            a.matrix.get(1, 1)[0].toDouble(), a.matrix.get(1, 2)[0].toDouble()
                        )
                        val composed = StackCanvasMath.compose(canvas, frameToRef)
                        val am = Mat(2, 3, CvType.CV_32F)
                        try {
                            am.put(0, 0, StackCanvasMath.rowMajor(composed))
                            Imgproc.warpAffine(
                                linear, warped, am, destination,
                                Imgproc.INTER_LANCZOS4, Core.BORDER_CONSTANT, Scalar(0.0)
                            )
                            Imgproc.warpAffine(
                                srcMask, validMask, am, destination,
                                Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
                            )
                        } finally {
                            am.release()
                        }
                    }
                    return warped to validMask
                } finally {
                    linear.release()
                }
            }

            try {
                // ── Pass 2a: per-pixel mean and variance ───────────────────────
                for (pos in aligned.indices) {
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return null
                    }
                    val pair = warpOne(pos, measure = true)
                    if (pair == null) {
                        advance()
                        continue
                    }
                    val warped = pair.first
                    val validMask = pair.second
                    try {
                        if (sum == null) {
                            sum = warped.clone()
                            sumSq = Mat(ch, cw, CvType.CV_32FC3, Scalar(0.0))
                            val sq = Mat()
                            Core.multiply(warped, warped, sq)
                            Core.add(sumSq, sq, sumSq)
                            sq.release()
                            stacked = 1
                        } else {
                            Core.add(sum, warped, sum)
                            val sq = Mat()
                            Core.multiply(warped, warped, sq)
                            Core.add(sumSq, sq, sumSq)
                            sq.release()
                            stacked++
                        }
                        val mf = Mat()
                        validMask.convertTo(mf, CvType.CV_32F, 1.0 / 255.0)
                        Core.add(validCount, mf, validCount)
                        mf.release()
                        valid[pos] = true
                    } finally {
                        warped.release()
                        validMask.release()
                    }
                    advance()
                    report("Measuring $stacked/${aligned.size}")
                }

                if (stacked < 2 || sum == null || sumSq == null) {
                    failureMessage = "Only $stacked frame could be stacked; need at least 2."
                    return null
                }

                // Compact defects that recur in >= half the frames, in sensor
                // coordinates. Built before any warp.
                if (repairHotPixels) {
                    sensorMask = HotPixelFilter.persistentPointMask(hotCountsFull, stacked)
                    Log.i(
                        TAG, "sensor defects: ${Core.countNonZero(sensorMask!!)} " +
                            "mask pixels (dilated, from $stacked frames)"
                    )
                } else {
                    Log.i(TAG, "sensor defect mask skipped (hot-pixel repair off)")
                }
                hotCountsFull.release()

                Core.compare(validCount, Scalar(0.0), coverage, Core.CMP_GT)

                // Per-pixel valid sample count: canvas margins are covered by fewer
                // frames, so dividing by the global frame count would darken them.
                val countSafe = Mat()
                Core.max(validCount, Scalar(1.0), countSafe)
                val count3 = Mat()
                Core.merge(listOf(countSafe, countSafe, countSafe), count3)

                // mean = sum / per-pixel count, then reuse sum as the mean buffer.
                val meanMat = sum!!
                Core.divide(meanMat, count3, meanMat)
                mean = meanMat
                sum = null

                // sigma = sqrt(E[x^2] - mean^2), floored so a constant pixel
                // cannot produce a zero-width clip window.
                val sqMat = sumSq!!
                Core.divide(sqMat, count3, sqMat)
                count3.release()
                countSafe.release()
                val meanSq = Mat()
                Core.multiply(meanMat, meanMat, meanSq)
                Core.subtract(sqMat, meanSq, sqMat)
                meanSq.release()
                Core.max(sqMat, Scalar(1e-12, 1e-12, 1e-12), sqMat)
                val sigmaMat = Mat()
                Core.sqrt(sqMat, sigmaMat)
                sigma = sigmaMat
                sqMat.release()
                sumSq = null

                // A pixel containing a warm pixel in 1 of 5 frames has an inflated
                // temporal sigma (e.g. mean 4sigma, sigma 8sigma), so a 2sigma clip
                // window reaches 20sigma and the defect masks itself. Clamp the
                // per-pixel sigma to 0.5..2.5x the image median sigma: genuine
                // per-pixel noise variation survives, while a handful of defects
                // can no longer widen their own window.
                val sigmaGray = Mat()
                Imgproc.cvtColor(sigmaMat, sigmaGray, Imgproc.COLOR_RGB2GRAY)
                val medianSigma = StarStackStages.medianOf(sigmaGray)
                sigmaGray.release()
                if (medianSigma.isFinite() && medianSigma > 1e-9) {
                    val cap = 2.5 * medianSigma
                    val floor = 0.5 * medianSigma
                    Core.min(sigmaMat, Scalar(cap, cap, cap), sigmaMat)
                    Core.max(sigmaMat, Scalar(floor, floor, floor), sigmaMat)
                }
                Log.i(TAG, "sigma median=${"%.6f".format(medianSigma)}")

                // ── Pass 2b: reject outliers ───────────────────────────────────
                // N < 10: EXCLUDE rather than clamp. A Winsorized mean still averages
                // a clamped +2.5σ sample, so on 5 frames every position of a warm
                // trail keeps a faint +0.5σ bump. Dropping the sample removes it.
                // N >= 10: Winsorized clamping keeps the survivor count uniform.
                val exclude = stacked < 10
                val kLow = if (stacked < 4) 2.5 else 3.0
                val kHigh = if (stacked < 4) 2.0 else 2.5

                if (exclude) {
                    survivorCount = Mat(ch, cw, CvType.CV_32F, Scalar(0.0))
                    meanGray = Mat()
                    Imgproc.cvtColor(meanMat, meanGray, Imgproc.COLOR_RGB2GRAY)
                    val sigmaGray = Mat()
                    Imgproc.cvtColor(sigmaMat, sigmaGray, Imgproc.COLOR_RGB2GRAY)
                    sigmaLimitGray = Mat()
                    Core.multiply(sigmaGray, Scalar(kHigh), sigmaLimitGray)
                    sigmaGray.release()
                    validF = Mat()
                } else {
                    low = Mat()
                    high = Mat()
                    val lowOff = Mat()
                    val highOff = Mat()
                    Core.multiply(sigmaMat, Scalar(kLow, kLow, kLow), lowOff)
                    Core.multiply(sigmaMat, Scalar(kHigh, kHigh, kHigh), highOff)
                    Core.subtract(meanMat, lowOff, low)
                    Core.add(meanMat, highOff, high)
                    lowOff.release()
                    highOff.release()
                }

                clipped = Mat(ch, cw, CvType.CV_32FC3, Scalar(0.0))
                if (!exclude) {
                    clippedCount = Mat(ch, cw, CvType.CV_32FC1, Scalar(0.0))
                }
                var used = 0
                for (pos in aligned.indices) {
                    if (cancelled()) {
                        failureMessage = "Cancelled"
                        return null
                    }
                    if (!valid[pos]) {
                        advance()
                        continue
                    }
                    val pair = warpOne(pos, measure = false)
                    if (pair == null) {
                        advance()
                        continue
                    }
                    val warped = pair.first
                    val validMask = pair.second
                    try {
                        val notValid = Mat()
                        val mf = Mat()
                        try {
                            Core.compare(validMask, Scalar(0.0), notValid, Core.CMP_EQ)
                            if (exclude) {
                                val warpedGray = Mat()
                                val dev = Mat()
                                val invalid = Mat()
                                val valid8 = Mat()
                                try {
                                    Imgproc.cvtColor(warped, warpedGray, Imgproc.COLOR_RGB2GRAY)
                                    Core.absdiff(warpedGray, meanGray!!, dev)
                                    Core.compare(dev, sigmaLimitGray!!, invalid, Core.CMP_GT)
                                    Core.bitwise_or(invalid, notValid, invalid)
                                    // setTo zero on a 3-channel Mat with a 1-channel mask
                                    warped.setTo(Scalar(0.0, 0.0, 0.0), invalid)
                                    Core.compare(dev, sigmaLimitGray!!, valid8, Core.CMP_LE)
                                    Core.bitwise_and(valid8, validMask, valid8)
                                    valid8.convertTo(validF!!, CvType.CV_32F, 1.0 / 255.0)
                                    Core.add(survivorCount!!, validF!!, survivorCount!!)
                                } finally {
                                    valid8.release()
                                    invalid.release()
                                    dev.release()
                                    warpedGray.release()
                                }
                            } else {
                                warped.setTo(Scalar(0.0, 0.0, 0.0), notValid)
                                Core.max(warped, low!!, warped)
                                Core.min(warped, high!!, warped)
                                validMask.convertTo(mf, CvType.CV_32F, 1.0 / 255.0)
                                Core.add(clippedCount!!, mf, clippedCount!!)
                            }
                        } finally {
                            mf.release()
                            notValid.release()
                        }
                        Core.add(clipped, warped, clipped)
                        used++
                    } finally {
                        warped.release()
                        validMask.release()
                    }
                    advance()
                    report("Stacking $used/${aligned.size}")
                }

                if (used < 2 || clipped == null) {
                    failureMessage = "Only $used frame could be stacked; need at least 2."
                    return null
                }
                val stack = clipped!!
                if (exclude) {
                    val countSafe = Mat()
                    Core.max(survivorCount!!, Scalar(1.0), countSafe)
                    val channels = ArrayList<Mat>(3)
                    Core.split(stack, channels)
                    for (ch in channels) Core.divide(ch, countSafe, ch)
                    Core.merge(channels, stack)
                    for (ch in channels) ch.release()
                    // Fewer than 3 survivors: keep the pass-1 mean (all samples)
                    // instead of a value built from one or two pixels.
                    val tooFew = Mat()
                    Core.compare(survivorCount!!, Scalar(3.0), tooFew, Core.CMP_LT)
                    meanMat.copyTo(stack, tooFew)
                    tooFew.release()
                    countSafe.release()
                    Log.i(
                        TAG, "stacked $used frames at ${cw}x$ch " +
                            "(reject >${"%.1f".format(kHigh)}σ)"
                    )
                } else {
                    val countSafe = Mat()
                    Core.max(clippedCount!!, Scalar(1.0), countSafe)
                    val count3 = Mat()
                    Core.merge(listOf(countSafe, countSafe, countSafe), count3)
                    Core.divide(stack, count3, stack)
                    count3.release()
                    countSafe.release()
                    clippedCount?.release()
                    clippedCount = null
                    Log.i(
                        TAG, "stacked $used frames at ${cw}x$ch " +
                            "(clip -${"%.1f".format(kLow)}σ..+${"%.1f".format(kHigh)}σ)"
                    )
                }
                clipped = null
                mean?.release()
                mean = null
                sigma?.release()
                sigma = null
                low?.release()
                high?.release()
                survivorCount?.release()
                meanGray?.release()
                sigmaLimitGray?.release()
                validF?.release()
                returnStack = stack
                result = StackedRun(
                    stack = stack,
                    coverage = coverage,
                    stacked = stacked,
                    referenceIndex = prepared.refInfo.index,
                    referenceStars = prepared.referenceStars,
                    width = cw,
                    height = ch
                )
                return result
            } finally {
                sum?.release()
                sumSq?.release()
                mean?.release()
                sigma?.release()
                clipped?.release()
                clippedCount?.release()
            }
        } finally {
            hotCountsFull.release()
            sensorMask?.release()
            low?.release()
            high?.release()
            survivorCount?.release()
            meanGray?.release()
            sigmaLimitGray?.release()
            validF?.release()
            validCount.release()
            srcMask.release()
            if (result == null) {
                coverage.release()
                returnStack?.release()
            }
        }
    }

    // ── Per-run mosaic linear preparation ───────────────────────────────────────
    private fun prepareMosaicLinear(
        runStack: StackedRun,
        colorInfo: RawDecoder.CameraColor?
    ): Mat {
        val working = runStack.stack
        if (repairHotPixels && runStack.stacked < 10) {
            HotPixelFilter.removeIsolatedDefects(working) { Log.i(TAG, it) }
        }
        colorInfo?.let {
            StarStackStages.applyCameraColor(working, it) { Log.i(TAG, it) }
        }
        if (repairHotPixels && runStack.stacked >= 10) {
            HotPixelFilter.removeCompactStackDefects(working) { Log.i(TAG, it) }
        }
        if (removeSkyglow) {
            StarStackStages.removeSkyglowAndNeutralize(working) { Log.i(TAG, it) }
        }
        return working
    }

    /**
     * Match a run to the already-started mosaic in their overlap using downscaled
     * proxies, then apply the per-channel gain/offset to the FULL-RES run stack
     * BEFORE it is warped onto the canvas.
     */
    private fun normalizeRunAgainstComposite(
        runLinear: Mat,
        coverage: Mat,
        toCanvas: DoubleArray,
        canvas: StarMosaicMath.CanvasPlan,
        sumChannels: List<Mat>,
        weights: Mat,
        onLog: (String) -> Unit
    ) {
        val proxyScale = min(
            1.0,
            MOSAIC_PROXY_LONG_EDGE / max(canvas.width, canvas.height).coerceAtLeast(1)
        )
        if (proxyScale <= 0.0) return
        val proxyW = max(1, (canvas.width * proxyScale).roundToInt())
        val proxyH = max(1, (canvas.height * proxyScale).roundToInt())
        val pScaleX = proxyW.toDouble() / canvas.width
        val pScaleY = proxyH.toDouble() / canvas.height
        val temp = ArrayList<Mat>()
        try {
            val sumProxy = ArrayList<Mat>(3)
            for (c in 0 until 3) {
                val sp = Mat()
                temp.add(sp)
                Imgproc.resize(
                    sumChannels[c], sp, Size(proxyW.toDouble(), proxyH.toDouble()),
                    0.0, 0.0, Imgproc.INTER_AREA
                )
                sumProxy.add(sp)
            }
            val weightsProxy = Mat()
            temp.add(weightsProxy)
            Imgproc.resize(
                weights, weightsProxy, Size(proxyW.toDouble(), proxyH.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            val weightSafe = Mat()
            temp.add(weightSafe)
            Core.max(weightsProxy, Scalar(1e-6), weightSafe)
            for (ch in sumProxy) Core.divide(ch, weightSafe, ch)
            val compMask = Mat()
            temp.add(compMask)
            Core.compare(weightsProxy, Scalar(1e-5), compMask, Core.CMP_GT)
            val avgProxy = Mat()
            temp.add(avgProxy)
            Core.merge(sumProxy, avgProxy)

            val sSrc = canvas.scale * proxyScale
            val srcPW = max(1, (runLinear.cols() * sSrc).roundToInt())
            val srcPH = max(1, (runLinear.rows() * sSrc).roundToInt())
            val actualSx = srcPW.toDouble() / runLinear.cols().coerceAtLeast(1)
            val actualSy = srcPH.toDouble() / runLinear.rows().coerceAtLeast(1)
            val runProxy = Mat()
            temp.add(runProxy)
            Imgproc.resize(
                runLinear, runProxy, Size(srcPW.toDouble(), srcPH.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            val covProxy = Mat()
            temp.add(covProxy)
            Imgproc.resize(
                coverage, covProxy, Size(srcPW.toDouble(), srcPH.toDouble()),
                0.0, 0.0, Imgproc.INTER_NEAREST
            )
            val m = doubleArrayOf(
                toCanvas[0] * pScaleX / actualSx,
                toCanvas[1] * pScaleX / actualSy,
                toCanvas[2] * pScaleX,
                toCanvas[3] * pScaleY / actualSx,
                toCanvas[4] * pScaleY / actualSy,
                toCanvas[5] * pScaleY
            )
            val mMat = Mat(2, 3, CvType.CV_32F)
            temp.add(mMat)
            mMat.put(0, 0, *m)
            val runWarp = Mat()
            temp.add(runWarp)
            Imgproc.warpAffine(
                runProxy, runWarp, mMat, Size(proxyW.toDouble(), proxyH.toDouble()),
                Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0)
            )
            val covWarp = Mat()
            temp.add(covWarp)
            Imgproc.warpAffine(
                covProxy, covWarp, mMat, Size(proxyW.toDouble(), proxyH.toDouble()),
                Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
            )
            val covBinary = StarMosaicStages.binaryMask(covWarp)
            temp.add(covBinary)
            val overlap = Mat()
            temp.add(overlap)
            Core.bitwise_and(covBinary, compMask, overlap)
            val overlapPixels = Core.countNonZero(overlap)
            if (overlapPixels >= MIN_OVERLAP_PROXY_PIXELS) {
                val srcStats = StarMosaicStages.skyStats(runWarp, overlap, 20_000)
                val refStats = StarMosaicStages.skyStats(avgProxy, overlap, 20_000)
                if (srcStats != null && refStats != null) {
                    val match = StarMosaicMath.skyMatch(
                        srcStats.medians, srcStats.mads,
                        refStats.medians, refStats.mads
                    )
                    StarMosaicStages.applyGainsOffsets(
                        runLinear, match.gains, match.offsets
                    )
                    onLog(
                        "mosaic sky match overlap=${overlapPixels}px " +
                            "gains=${"%.3f".format(match.gains[0])}/" +
                            "${"%.3f".format(match.gains[1])}/" +
                            "${"%.3f".format(match.gains[2])} " +
                            "offsets=${"%.5f".format(match.offsets[0])}/" +
                            "${"%.5f".format(match.offsets[2])}"
                    )
                }
            } else {
                Log.w(
                    TAG,
                    "mosaic sky match skipped: overlap only $overlapPixels proxy px"
                )
            }
        } finally {
            for (m in temp) m.release()
        }
    }

    /** Warp one normalized run onto its canvas ROI and feather-blend into the accumulators. */
    private fun blendRunToCanvas(
        runLinear: Mat,
        coverage: Mat,
        toCanvas: DoubleArray,
        canvasW: Int,
        canvasH: Int,
        sumChannels: List<Mat>,
        weights: Mat
    ): Boolean {
        val rect = StarMosaicMath.canvasRect(
            runLinear.cols(), runLinear.rows(), toCanvas, canvasW, canvasH
        ) ?: return false
        val local = doubleArrayOf(
            toCanvas[0], toCanvas[1], toCanvas[2] - rect[0],
            toCanvas[3], toCanvas[4], toCanvas[5] - rect[1]
        )
        val affine = Mat(2, 3, CvType.CV_32F)
        val warped = Mat()
        val mask = Mat()
        val roiWeights = Mat()
        val warpedChannels = ArrayList<Mat>(3)
        try {
            affine.put(0, 0, *local)
            val size = Size(rect[2].toDouble(), rect[3].toDouble())
            Imgproc.warpAffine(
                runLinear, warped, affine, size,
                Imgproc.INTER_LANCZOS4, Core.BORDER_REFLECT
            )
            Imgproc.warpAffine(
                coverage, mask, affine, size,
                Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
            )
            val w = StarMosaicStages.blendWeights(mask, StarMosaicMath.FEATHER_PX)
            w.copyTo(roiWeights)
            w.release()
            val rectCv = Rect(rect[0], rect[1], rect[2], rect[3])
            val weightRoi = Mat(weights, rectCv)
            try {
                Core.add(weightRoi, roiWeights, weightRoi)
            } finally {
                weightRoi.release()
            }
            Core.split(warped, warpedChannels)
            for (c in 0..2) {
                val ch = warpedChannels[c]
                Core.multiply(ch, roiWeights, ch)
                val sumRoi = Mat(sumChannels[c], rectCv)
                try {
                    Core.add(sumRoi, ch, sumRoi)
                } finally {
                    sumRoi.release()
                }
            }
            return true
        } finally {
            for (ch in warpedChannels) ch.release()
            warped.release()
            mask.release()
            roiWeights.release()
            affine.release()
        }
    }

    // ── Single-run final stages + shared writer ────────────────────────────────
    private fun finishSingleRun(
        runStack: StackedRun,
        outputFile: File,
        format: ImageOutputFormat,
        advance: () -> Unit,
        report: (String) -> Unit,
        cancelled: () -> Boolean,
        onSaved: () -> Unit
    ): Boolean {
        val coverage = runStack.coverage
        var working = runStack.stack
        val fillMask = Mat()
        try {
            // The canvas plan has already produced the requested framing (crop,
            // fixed reference frame, or expanded union). Only an expanded canvas
            // can have uncovered margins: fill them temporarily so skyglow/stretch
            // statistics stay on the sky, then restore honest black at the end.
            Core.bitwise_not(coverage, fillMask)
            val hasHoles = Core.countNonZero(fillMask) > 0
            if (hasHoles) {
                val stats = StarMosaicStages.skyStats(working, coverage, 20_000)
                if (stats != null) {
                    working.setTo(
                        Scalar(stats.medians[0], stats.medians[1], stats.medians[2]),
                        fillMask
                    )
                } else {
                    working.setTo(Scalar(0.002, 0.002, 0.002), fillMask)
                }
            }
            if (cancelled()) {
                failureMessage = "Cancelled"
                return false
            }
            // Faint fixed-pattern trails are below the per-frame noise but
            // far above the averaged noise:
            //  - N < 10: a 1-px neighbour test before the colour transform;
            //  - N >= 10: a connected-component AREA test AFTER the colour
            //    transform, at ~30 sigma of the linear-sRGB noise.
            if (repairHotPixels && runStack.stacked < 10) {
                HotPixelFilter.removeIsolatedDefects(working) { Log.i(TAG, it) }
            }
            framesInput.linearColorInfo()?.let { color ->
                StarStackStages.applyCameraColor(working, color) { Log.i(TAG, it) }
            }
            if (repairHotPixels && runStack.stacked >= 10) {
                HotPixelFilter.removeCompactStackDefects(working) { Log.i(TAG, it) }
            }
            linearDumpFile?.let { dump ->
                var dumpMat: Mat? = null
                try {
                    dump.parentFile?.mkdirs()
                    dumpMat = Mat()
                    working.convertTo(dumpMat, CvType.CV_16UC3, 65535.0)
                    Imgcodecs.imwrite(dump.absolutePath, dumpMat)
                    Log.i(TAG, "linear dump: ${dump.absolutePath}")
                } catch (e: Exception) {
                    Log.w(TAG, "linear dump failed (non-fatal)", e)
                } finally {
                    dumpMat?.release()
                }
            }
            if (cancelled()) {
                failureMessage = "Cancelled"
                return false
            }
            if (removeSkyglow) {
                StarStackStages.removeSkyglowAndNeutralize(working) { Log.i(TAG, it) }
            }
            advance()
            report("Removing skyglow")
            if (cancelled()) {
                failureMessage = "Cancelled"
                return false
            }
            StarStackStages.stretch(working, skyTarget = skyTarget) { Log.i(TAG, it) }
            advance()
            report("Cleaning colour")
            if (cancelled()) {
                failureMessage = "Cancelled"
                return false
            }
            if (denoiseChroma) {
                StarStackStages.denoiseChroma(working) { Log.i(TAG, it) }
            }
            if (hasHoles) working.setTo(Scalar(0.0, 0.0, 0.0), fillMask)
            report(saveStatus(format))
            advance()
            if (!writeFinal(working, outputFile, format)) return false
            writtenOutputFile = outputFile
            onSaved()
            Log.i(
                TAG,
                "saved ${outputFile.absolutePath} " +
                    "(${working.cols()}x${working.rows()}, format=$format)"
            )
            return true
        } finally {
            fillMask.release()
            working.release()
            coverage.release()
        }
    }

    private fun saveStatus(format: ImageOutputFormat): String = when (format) {
        ImageOutputFormat.AUTO, ImageOutputFormat.JPEG -> "Saving JPEG"
        ImageOutputFormat.PNG -> "Saving 16-bit PNG"
        ImageOutputFormat.TIFF -> "Saving 16-bit TIFF"
        ImageOutputFormat.DNG -> "Saving DNG"
    }

    private fun writeFinal(
        working: Mat,
        outputFile: File,
        format: ImageOutputFormat
    ): Boolean {
        val transformed = applyOutputTransform(working)
        val toWrite = transformed ?: working
        val outFormat = if (format == ImageOutputFormat.AUTO) {
            ImageOutputFormat.JPEG
        } else {
            format
        }
        val isJpeg = outFormat == ImageOutputFormat.JPEG
        val out = Mat()
        try {
            if (isJpeg) {
                toWrite.convertTo(out, CvType.CV_8UC3, 255.0)
            } else {
                toWrite.convertTo(out, CvType.CV_16UC3, 65535.0)
            }
            val saved = StillFrameWriter.write(
                outputFile, out, outFormat, framesInput.rawMetadataSource
            )
            if (!saved) {
                failureMessage = "Could not write ${outputFile.name}."
                return false
            }
            if (!isJpeg) writePreview(outputFile, toWrite)
            return true
        } finally {
            out.release()
            transformed?.release()
        }
    }

    /**
     * Decode one linear frame. RAW uses LibRaw's true linear output. Non-RAW
     * sources are converted with the inverse sRGB curve. The 16-bit fallback is
     * still better than 8-bit when the direct path is unavailable.
     */
    private fun decodeLinearFrame(index: Int): Mat? {
        var mat: Mat? = null
        try {
            mat = framesInput.getLinearFrame(index)
            if (mat != null && !mat.empty()) return mat
            mat?.release()
            mat = null

            val f16 = framesInput.getFrame16(index, fixedExposure = true)
            if (f16 != null && !f16.empty()) {
                val linear = SrgbLinear.toLinear(f16)
                f16.release()
                if (linear != null && !linear.empty()) return linear
                linear?.release()
            } else {
                f16?.release()
            }

            val f8 = readRgbFrame(index) ?: return null
            val linear = SrgbLinear.toLinear(f8)
            f8.release()
            if (linear != null && !linear.empty()) return linear
            linear?.release()
            return null
        } catch (e: Exception) {
            Log.w(TAG, "linear decode failed for $index", e)
            mat?.release()
            return null
        }
    }

    /** App-order RGB frame; OpenCV video frames arrive BGR and are swapped once here. */
    private fun readRgbFrame(index: Int): Mat? {
        val frame = framesInput.getFrame(index) ?: return null
        if (framesInput !is VideoFramesInput) return frame
        val rgb = Mat()
        try {
            Imgproc.cvtColor(frame, rgb, Imgproc.COLOR_BGR2RGB)
        } catch (e: Exception) {
            Log.w(TAG, "BGR->RGB conversion failed for frame $index", e)
            rgb.release()
            frame.release()
            return null
        } finally {
            frame.release()
        }
        if (rgb.empty()) {
            rgb.release()
            return null
        }
        return rgb
    }

    /** Scale a detection-space affine/homography to full-resolution coordinates. */
    private fun scaleWarp(m: Mat, homography: Boolean, scale: Double): Mat {
        return if (homography) {
            val data = DoubleArray(9)
            var k = 0
            for (r in 0 until 3) for (c in 0 until 3) data[k++] = m.get(r, c)[0]
            val scaled = StarStackMath.scaleHomographyToFullRes(data, scale)
            Mat(3, 3, CvType.CV_32F).also { it.put(0, 0, *scaled) }
        } else {
            val data = DoubleArray(6)
            var k = 0
            for (r in 0 until 2) for (c in 0 until 3) data[k++] = m.get(r, c)[0]
            val scaled = StarStackMath.scaleAffineToFullRes(data, scale)
            Mat(2, 3, CvType.CV_32F).also { it.put(0, 0, *scaled) }
        }
    }

    /**
     * Persistent hot-pixel map: a preview pixel that is defective in at least half
     * the frames becomes a full-resolution 3x3 repair block. This is the fix for
     * per-frame float medianBlur (~146 MB + 1-2 s per frame on a 4 GB phone).
     */
    private fun buildFullResHotPoints(
        counts: Mat?,
        previewW: Int,
        previewH: Int,
        previewFrames: Int
    ): List<Point> {
        if (counts == null || counts.empty() || previewW <= 0 || previewH <= 0) {
            return emptyList()
        }
        val previewCount = previewFrames.coerceAtLeast(1)
        val threshold = max(2, kotlin.math.ceil(previewCount * 0.6).toInt())
        val mask = Mat()
        val points = Mat()
        try {
            Core.compare(counts, Scalar(threshold.toDouble()), mask, Core.CMP_GE)
            Core.findNonZero(mask, points)
            if (points.empty()) return emptyList()
            val list = ArrayList<Pair<Point, Double>>(points.rows())
            for (i in 0 until points.rows()) {
                val p = points.get(i, 0)
                val x = p[0].toInt()
                val y = p[1].toInt()
                val count = counts.get(y, x)[0]
                list.add(Point(x.toDouble(), y.toDouble()) to count)
            }
            list.sortByDescending { it.second }
            val selected = if (list.size > MAX_HOT_POINTS) list.subList(0, MAX_HOT_POINTS) else list
            val expanded = HotPixelFilter.expandToFullRes(
                selected.map { it.first },
                previewW, previewH, framesInput.width, framesInput.height
            )
            if (selected.size >= MAX_HOT_POINTS) {
                Log.w(TAG, "hot map capped at $MAX_HOT_POINTS preview points")
            }
            return expanded
        } finally {
            points.release()
            mask.release()
        }
    }

    /** Same contract as CleanStackProcessor.applyOutputTransform. */
    private fun applyOutputTransform(mat: Mat): Mat? {
        val transform = outputTransform ?: return null
        var current: Mat? = null
        val rotationCode = TransformMath.rotationCode(transform.rotation)
        if (rotationCode != null) {
            val rotated = Mat()
            Core.rotate(mat, rotated, rotationCode)
            current = rotated
        }
        val ratio = transform.getAspectRatio()
        if (ratio != null && ratio > 0f) {
            val source = current ?: mat
            val (w, h) = TransformMath.centerCropSize(source.cols(), source.rows(), ratio)
            if (w != source.cols() || h != source.rows()) {
                val (x, y) = TransformMath.centerCropOrigin(source.cols(), source.rows(), w, h)
                val roi = Mat(source, Rect(x, y, w, h))
                val cropped = roi.clone()
                roi.release()
                current?.release()
                current = cropped
            }
        }
        return current
    }

    private fun writePreview(target: File, rgb: Mat) {
        var small: Mat? = null
        var bgr: Mat? = null
        val params = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 90)
        try {
            val scale = min(
                1.0,
                2048.0 / max(rgb.cols(), rgb.rows()).coerceAtLeast(1)
            )
            val w = (rgb.cols() * scale).toInt().coerceAtLeast(1)
            val h = (rgb.rows() * scale).toInt().coerceAtLeast(1)
            val source = if (w == rgb.cols() && h == rgb.rows()) {
                rgb
            } else {
                Mat().also {
                    small = it
                    Imgproc.resize(
                        rgb, it, Size(w.toDouble(), h.toDouble()),
                        0.0, 0.0, Imgproc.INTER_AREA
                    )
                }
            }
            val src8 = Mat()
            bgr = Mat()
            try {
                // OpenCV's JPEG encoder does not accept CV_32F. The stage output is
                // display-encoded [0,1], so a direct 255x conversion is correct.
                source.convertTo(src8, CvType.CV_8UC3, 255.0)
                Imgproc.cvtColor(src8, bgr, Imgproc.COLOR_RGB2BGR)
                val preview = File(target.parent, "${target.nameWithoutExtension}_preview.jpg")
                Imgcodecs.imwrite(preview.absolutePath, bgr, params)
                Log.i(TAG, "preview: ${preview.absolutePath} (${w}x$h)")
            } finally {
                src8.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "preview failed (non-fatal)", e)
        } finally {
            params.release()
            bgr?.release()
            small?.release()
        }
    }
}
