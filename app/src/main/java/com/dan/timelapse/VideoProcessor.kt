package com.dan.timelapse

import android.content.Context
import android.os.Environment
import android.util.Log
import com.dan.timelapse.filters.*
import com.dan.timelapse.stabilization.Affine
import com.dan.timelapse.stabilization.CamState
import com.dan.timelapse.stabilization.DEFAULT_CROP_ZOOM
import com.dan.timelapse.stabilization.LightTrailsAlignTarget
import com.dan.timelapse.stabilization.MAX_AUTO_CROP_ZOOM
import com.dan.timelapse.stabilization.STABILIZATION_SMOOTHING_DEFAULT_MS
import com.dan.timelapse.stabilization.PRE_STRIDE_MAX_SOURCE_FRAMES
import com.dan.timelapse.stabilization.StabilizationCanvasMode
import com.dan.timelapse.stabilization.StabilizationCropOverflow
import com.dan.timelapse.stabilization.StabilizationReferenceFrame
import com.dan.timelapse.stabilization.StabilizationTrackTarget
import com.dan.timelapse.stabilization.StabilizationTracker
import com.dan.timelapse.stabilization.appendTrackedState
import com.dan.timelapse.stabilization.buildPlan
import com.dan.timelapse.stabilization.rebaseCumulativePath
import com.dan.timelapse.stabilization.stabilizationSampling
import com.dan.timelapse.stabilization.stabilizationWindowFrames
import com.dan.timelapse.stabilization.toCamState
import com.dan.timelapse.video.RenderOutput
import com.dan.timelapse.video.VideoWriter
import com.dan.timelapse.images.ImageTools
import com.dan.timelapse.framesinput.ImagesFramesInput
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.VideoFramesInput
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.output.ImageFormatConverter
import com.dan.timelapse.raw.RawDecoder
import com.dan.timelapse.eta.EtaJob
import com.dan.timelapse.eta.EtaUnits
import com.dan.timelapse.utils.HardwareUtils
import com.dan.timelapse.utils.DeviceTier
import com.dan.timelapse.utils.InputSpeed
import com.dan.timelapse.utils.RenderOverrides
import com.dan.timelapse.utils.StillStackWindow
import com.dan.timelapse.utils.TransformMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import org.opencv.calib3d.Calib3d
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.core.Mat
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class VideoProcessor(
    private val model: MainViewModel,
    private val context: Context,
    private val width: Int,
    private val height: Int,
    /**
     * One-shot parameters for a non-interactive export (batch video export).
     * Null means the normal Studio LiveData values are used. The fields take
     * precedence over LiveData without ever mutating the user's settings.
     */
    private val renderOverrides: RenderOverrides? = null
) {
    var onProgress: ((Int, Int) -> Unit)? = null
    var onProgressWithStatus: ((Int, Int, String) -> Unit)? = null // (current, total, statusText)
    var onProgressWithETA: ((Int, Int, String, Long) -> Unit)? = null // (current, total, statusText, remainingTimeMillis)
    var onBusyStateChanged: ((Boolean) -> Unit)? = null

    /**
     * The learned-ETA job for the render currently running, if any.
     *
     * Created inside [startRendering] (it is the only place that knows the
     * delivered frame count and the final output size) and deliberately NOT
     * finished there: the caller still performs the audio mux and the gallery
     * write, which are real phases of the same job. The caller must therefore
     * call `finish(true)` on success or `abandon()` on cancel/failure.
     */
    var etaJob: EtaJob? = null
        private set

    /**
     * Why the last [startRendering] returned false, in words the user can act on.
     * Null when the failure has no better explanation than "Processing Failed".
     */
    var failureMessage: String? = null
        private set

    // Single global watchdog (replaces per-frame Thread allocation to avoid pthread exhaustion)
    @Volatile private var lastFrameStartMs = 0L
    @Volatile private var lastFrameDebugInfo = ""
    @Volatile private var isRendering = false

    // ---------------- Stabilization (single-pass: preview, still export) ----------------
    // The video render builds an exact plan from the same primitives instead of
    // using this cache; see buildRenderPlan().
    private val stabilizerTracker = StabilizationTracker()
    private val stabilizationPath = ArrayList<CamState>()
    private var stabilizationLastIndex = -1
    private var stabilizationMaskCache: Mat? = null
    private var stabilizationMaskSource: Long = 0L
    private var stabilizationMaskInvert: Boolean = false
    
    /**
     * Reset filter chain state for a clean workspace.
     * Called before and after each render to prevent stale state leaking between renders.
     */
    private fun resetFilterChain(framesConsumer: FramesConsumer?) {
        try {
            when (framesConsumer) {
                is MultiFramesFilter -> framesConsumer.reset()
                is EndlessMedianFramesFilter -> framesConsumer.reset()
                is EndlessAverageFramesFilter -> framesConsumer.reset()
                is EndlessAddFramesFilter -> framesConsumer.reset()
                is EndlessCumulativeMotionFramesFilter -> framesConsumer.reset()
                is EndlessLightestPixelsFramesFilter -> framesConsumer.reset()
                is EndlessDarkestPixelsFramesFilter -> framesConsumer.reset()
                is EndlessAverageWeightedForLastFramesFilter -> framesConsumer.reset()
                is EndlessAverageWeightedForLightFramesFilter -> framesConsumer.reset()
            }
        } catch (_: Exception) {
            // Some filters like VideoWriter don't have reset() - that's fine
        }
    }

    private fun applyEffects(frame: Mat): Mat {
        var processedFrame = frame.clone() // Take ownership from provider

        // Get TransformState for rotation and aspect ratio
        val transformState = model.transformState.value ?: MainViewModel.TransformState()
        val rotation = transformState.rotation
        val aspectRatio = transformState.getAspectRatio()
        
        // Step 1: Apply rotation using Core.rotate
        val rotationCode = TransformMath.rotationCode(rotation)
        if (rotationCode != null) {
            val rotated = Mat()
            Core.rotate(processedFrame, rotated, rotationCode)
            processedFrame.release()
            processedFrame = rotated
        }
        
        // Step 2: Apply aspect ratio crop (center-crop) if specified
        if (aspectRatio != null && aspectRatio > 0) {
            val cropped = applyCenterCrop(processedFrame, aspectRatio)
            if (cropped.nativeObj != processedFrame.nativeObj) {
                processedFrame.release()
                processedFrame = cropped
            }
        }
        
        return processedFrame
    }
    
    /**
     * Apply center-crop to achieve target aspect ratio.
     * Maintains maximum possible area while matching target ratio.
     */
    private fun applyCenterCrop(frame: Mat, targetRatio: Float): Mat {
        val srcWidth = frame.cols()
        val srcHeight = frame.rows()
        
        // Calculate crop dimensions (shared with the MFSR path)
        val (cropWidth, cropHeight) = TransformMath.centerCropSize(
            srcWidth, srcHeight, targetRatio
        )
        
        // Ensure even dimensions for encoder compatibility
        val finalCropWidth = (cropWidth / 2) * 2
        val finalCropHeight = (cropHeight / 2) * 2
        
        // Calculate center position
        val (x, y) = TransformMath.centerCropOrigin(
            srcWidth, srcHeight, finalCropWidth, finalCropHeight
        )
        
        // Apply submat crop
        return if (finalCropWidth < srcWidth || finalCropHeight < srcHeight) {
            val cropRect = Rect(x, y, finalCropWidth, finalCropHeight)
            Mat(frame, cropRect)
        } else {
            // No crop needed, return as-is
            frame
        }
    }

    // ==========================================================================
    // Stabilization
    // ==========================================================================

    /**
     * Causal fallback path (used when the two-pass render plan is unavailable).
     *
     * Frames arrive one at a time, so the smoothing is causal and the crop is the
     * user's configured budget. The video and stacked-still paths normally use
     * [buildRenderPlan]: it sees the whole range, so it can smooth with zero phase
     * and solve the exact crop/expanded canvas. Both paths share the tracker and
     * geometry in stabilization/StabilizationMath.kt.
     */
    private fun applyStabilization(frame: Mat, frameIndex: Int): Mat {
        if (frame.empty() || model.isStabilized.value != true) return frame
        val target = model.stabilizationTarget.value ?: StabilizationTrackTarget.AUTO
        val invertMask = model.stabilizationInvertMask.value == true
        stabilizerTracker.setTarget(target)
        val autoStarLock =
            target == StabilizationTrackTarget.AUTO && stabilizerTracker.isPureStarField

        // A backwards or repeated index means the caller restarted or scrubbed.
        if (frameIndex <= 0 || frameIndex <= stabilizationLastIndex) resetStabilizationState()
        stabilizationLastIndex = frameIndex

        val cx = frame.cols() / 2.0
        val cy = frame.rows() / 2.0
        val anchor = model.alignToFirstFrame.value ?: false
        val outFps = (model.outputFps.value ?: model.previewFps.value ?: 30).coerceAtLeast(1)
        val window = stabilizationWindowFrames(
            model.stabilizationSmoothingMs.value ?: STABILIZATION_SMOOTHING_DEFAULT_MS,
            outFps
        )
        val maxCrop = userCropBudget()
        val configuredMode =
            model.stabilizationCanvasMode.value ?: StabilizationCanvasMode.CROP_TO_FILL
        // The causal fallback computes one frame at a time and cannot grow a canvas
        // deterministically; fall back to crop-to-fill and say so in the status line.
        val fallbackMode = if (configuredMode == StabilizationCanvasMode.EXPAND_CANVAS) {
            StabilizationCanvasMode.CROP_TO_FILL
        } else {
            configuredMode
        }

        val estimate = stabilizerTracker.analyze(
            frame,
            processedMask(frame.cols(), frame.rows(), invertMask)
        )
        // A rejected-but-fitted frame still carries the bogus dx/dy/angle (only an
        // outright tracker failure returns identity). Composing that onto the path
        // baked a permanent offset into every later frame — holdInvalid repairs the
        // invalid slot only, not the frames accumulated from it. appendTrackedState
        // holds the last VALID state instead (unit-tested).
        stabilizationPath.add(appendTrackedState(stabilizationPath, estimate.delta, estimate.valid, cx, cy))

        val plan = buildPlan(
            cumulative = stabilizationPath,
            width = frame.cols(),
            height = frame.rows(),
            anchor = anchor || autoStarLock,
            smoothingWindow = window,
            maxCrop = maxCrop,
            centerX = cx,
            centerY = cy,
            canvasMode = fallbackMode,
            cropOverflow = StabilizationCropOverflow.REDUCE_TO_FIT,
            rollStabilization = model.stabilizationRoll.value != false
        )
        val warp = plan.warps.lastOrNull() ?: return frame
        return warpFrame(frame, warp, blackEdges = plan.blackEdges)
    }

    /**
     * Analyze the whole clip, then return one warp per rendered frame.
     *
     * This is the offline path: smoothing runs over the full path (zero phase, no
     * lag, no edge settle) and the crop is solved from the actual correction
     * envelope, capped by the user's budget. Frames that fail the tracker are
     * held, never extrapolated.
     */
    private fun buildRenderPlan(
        input: FramesInput,
        startFrame: Int,
        endFrame: Int,
        step: Int,
        renderWidth: Int,
        renderHeight: Int,
        /** Null = the user's Transform-tab Stabilize settings; non-null = an
         *  effect-owned alignment request (Light Trails / HDR / Motion Extract). */
        settings: AlignmentSettings? = null,
        onAnalysisProgress: ((Int, Int) -> Unit)? = null
    ): RenderStabilizationPlan? {
        val align = settings ?: externalAlignmentSettings()
        val anchor = align.lockToReference
        val target = align.target
        val invertMask = align.invertMask
        val rollStabilization = align.rollStabilization
        val canvasMode = align.canvasMode
        val cropOverflow = align.cropOverflow
        val maxCrop = align.maxCropZoom
        val smoothingMs = align.smoothingMs
        val referenceChoice = align.reference
        val outFps = (model.outputFps.value ?: model.previewFps.value ?: 30).coerceAtLeast(1)

        stabilizerTracker.setTarget(target)
        stabilizerTracker.reset()

        val span = (endFrame - startFrame + 1).coerceAtLeast(1)
        // Low-stride video gets a full pre-stride analysis so LK sees source-frame
        // motion instead of N-frame jumps. High stride and image sequences keep
        // delivered-frame analysis; the tracker's 4-level LK, RANSAC retry and phase
        // correlation fallback cover those larger jumps.
        val sampling = stabilizationSampling(
            step = step,
            sourceFrames = span,
            isVideo = input is VideoFramesInput,
            maxPreStrideSourceFrames = PRE_STRIDE_MAX_SOURCE_FRAMES
        )
        val preStride = sampling.preStride
        val analysisStep = sampling.analysisStep
        val pathStride = sampling.pathStride
        val window = stabilizationWindowFrames(smoothingMs, outFps, pathStride)

        val cumulativeStates = ArrayList<CamState>()
        val analysisIndices = ArrayList<Int>()
        var processedWidth = 0
        var analyzed = 0
        var accepted = 0

        try {
            input.forEachAnalysisFrame(startFrame, ANALYSIS_WIDTH, step = analysisStep) { index, rawFrame ->
                if (model.isProcessingCancelled.value == true) return@forEachAnalysisFrame false
                if (index > endFrame) return@forEachAnalysisFrame false
                // Sampling is relative to startFrame, not an absolute `index % step`,
                // so the first kept frame is always startFrame and both passes see
                // the same indices.
                if (!InputSpeed.keeps(index - startFrame, analysisStep)) return@forEachAnalysisFrame true
                // Analysis can run for a while; keep the hang watchdog quiet.
                lastFrameStartMs = System.currentTimeMillis()

                // applyEffects owns its result.
                val processed = applyEffects(rawFrame)
                // Pass 2 consumes a stabilization ordinal only for a non-empty frame
                // (`if (!frame.empty())`). Appending a state for an empty frame here
                // would shift every later frame onto the previous frame's warp, i.e. a
                // permanent one-frame lag. Skip it so the two passes stay 1:1.
                if (processed.empty()) {
                    processed.release()
                    return@forEachAnalysisFrame true
                }
                try {
                    val estimate = stabilizerTracker.analyze(
                        processed,
                        processedMask(processed.cols(), processed.rows(), invertMask)
                    )
                    if (processedWidth == 0) processedWidth = processed.cols()
                    if (processedWidth == 0) return@forEachAnalysisFrame true

                    // The analysis pass may have decoded at a reduced resolution.
                    // Lift the delta into render pixels before accumulating.
                    val toRender = renderWidth.toDouble() / processedWidth
                    val delta = if (kotlin.math.abs(toRender - 1.0) < 1e-9) {
                        estimate.delta
                    } else {
                        Affine.fromRaw(
                            estimate.delta.m02 * toRender,
                            estimate.delta.m12 * toRender,
                            estimate.delta.angle
                        )
                    }

                    val cx = renderWidth / 2.0
                    val cy = renderHeight / 2.0
                    // Same rule as the causal path (see appendTrackedState): one bad fit
                    // must not be compounded into every later frame.
                    cumulativeStates.add(
                        appendTrackedState(cumulativeStates, delta, estimate.valid, cx, cy)
                    )
                    analysisIndices.add(index)
                    analyzed++
                    if (estimate.valid) accepted++
                    onAnalysisProgress?.invoke(index, endFrame)
                } finally {
                    processed.release()
                }
                true
            }

            if (cumulativeStates.isEmpty()) {
                if (model.isProcessingCancelled.value != true) {
                    model.updateStabilizationStatus("Stabilization analysis produced no frames; using fallback.")
                }
                return null
            }

            // A PURE star field keeps the historical auto-lock in Auto/Smooth; an
            // explicit target or canvas mode never silently changes the motion mode.
            val starField = stabilizerTracker.isStarField
            val pureStarField = stabilizerTracker.isPureStarField
            val effectiveAnchor = anchor ||
                (target == StabilizationTrackTarget.AUTO && starField && pureStarField)

            val cx = renderWidth / 2.0
            val cy = renderHeight / 2.0
            val referenceOrdinal = if (effectiveAnchor) {
                resolveReferenceOrdinal(
                    referenceChoice,
                    analysisIndices,
                    startFrame,
                    endFrame,
                    model.resolveSelectedSourceFrameIndex()
                )
            } else 0
            val pathForPlan = if (effectiveAnchor && referenceOrdinal > 0) {
                rebaseCumulativePath(cumulativeStates, referenceOrdinal, cx, cy)
            } else {
                cumulativeStates
            }

            val plan = buildPlan(
                cumulative = pathForPlan,
                width = renderWidth,
                height = renderHeight,
                anchor = effectiveAnchor,
                smoothingWindow = window,
                maxCrop = maxCrop,
                centerX = cx,
                centerY = cy,
                canvasMode = canvasMode,
                cropOverflow = cropOverflow,
                rollStabilization = rollStabilization
            )

            // Pre-stride analysis collects every source frame; sample only the
            // delivered render ordinals so pass 2 still keys by ordinal.
            val deliveredWarps = if (preStride && step > 1) {
                val selected = ArrayList<Affine>(plan.warps.size)
                for (i in analysisIndices.indices) {
                    if (InputSpeed.keeps(analysisIndices[i] - startFrame, step)) {
                        selected.add(plan.warps[i])
                    }
                }
                selected
            } else {
                plan.warps
            }

            val targetLabel = when (target) {
                StabilizationTrackTarget.SCENE -> "Scene"
                StabilizationTrackTarget.STARS -> "Stars"
                StabilizationTrackTarget.MASK -> "Mask"
                StabilizationTrackTarget.AUTO -> if (starField) "Stars" else "Scene"
            }
            val canvasText = when {
                plan.expanded ->
                    "expanded ${plan.canvasWidth}×${plan.canvasHeight}" +
                        if (plan.canvasScaledDown) " (scaled to 4K cap)" else ""
                canvasMode == StabilizationCanvasMode.FIXED_FRAME ->
                    "fixed frame (borders)"
                plan.cropCapped ->
                    "crop ${percentLabel(plan.zoom)}% (needed " +
                        "${percentLabel(plan.requiredZoom)}%, limited)"
                else -> "crop ${percentLabel(plan.zoom)}%"
            }
            val summary = "Target $targetLabel · $accepted/$analyzed frames · " +
                "$canvasText · residual ${"%.2f".format(plan.residualRmsPx)} px"
            model.updateStabilizationStatus(summary)
            Log.i(
                "Stabilization",
                "Plan (${align.source}): ${deliveredWarps.size} delivered warps, $summary, " +
                    "path=${cumulativeStates.size}, analysisStep=$analysisStep, " +
                    "window=$window, target=$target, starField=$starField " +
                    "pureStar=$pureStarField roll=$rollStabilization mode=$canvasMode " +
                    "overflow=$cropOverflow requiredZoom=${"%.3f".format(plan.requiredZoom)} " +
                    "starField=$starField expanded=${plan.expanded} " +
                    "canvas=${plan.canvasWidth}x${plan.canvasHeight}"
            )
            return RenderStabilizationPlan(
                warps = deliveredWarps,
                zoom = plan.zoom,
                analyzedFrames = analyzed,
                acceptedFrames = accepted,
                residualPx = plan.residualRmsPx,
                outputWidth = if (plan.expanded) plan.canvasWidth else 0,
                outputHeight = if (plan.expanded) plan.canvasHeight else 0,
                expanded = plan.expanded,
                starField = starField,
                blackEdges = plan.blackEdges
            )
        } catch (e: Exception) {
            Log.e("Stabilization", "Render plan failed (${align.source}); falling back", e)
            if (model.isProcessingCancelled.value != true) {
                model.updateStabilizationStatus(
                    "Stabilization analysis failed; using fallback " +
                        "at ${percentLabel(align.maxCropZoom)}% crop."
                )
            }
            return null
        }
    }

    private data class AlignmentSettings(
        val target: StabilizationTrackTarget,
        val lockToReference: Boolean,
        val reference: StabilizationReferenceFrame,
        val invertMask: Boolean,
        val rollStabilization: Boolean,
        val canvasMode: StabilizationCanvasMode,
        val cropOverflow: StabilizationCropOverflow,
        val maxCropZoom: Double,
        val smoothingMs: Int,
        val source: String
    )

    private fun externalAlignmentSettings(): AlignmentSettings = AlignmentSettings(
        target = model.stabilizationTarget.value ?: StabilizationTrackTarget.AUTO,
        lockToReference = model.alignToFirstFrame.value ?: false,
        reference = model.stabilizationReference.value ?: StabilizationReferenceFrame.FIRST,
        invertMask = model.stabilizationInvertMask.value == true,
        rollStabilization = model.stabilizationRoll.value != false,
        canvasMode = model.stabilizationCanvasMode.value ?: StabilizationCanvasMode.CROP_TO_FILL,
        cropOverflow = model.stabilizationCropOverflow.value
            ?: StabilizationCropOverflow.EXPAND_CANVAS,
        maxCropZoom = userCropBudget(),
        smoothingMs = model.stabilizationSmoothingMs.value
            ?: STABILIZATION_SMOOTHING_DEFAULT_MS,
        source = "Stabilize"
    )

    /**
     * Effect-owned alignment requests. These run the same two-pass tracker and
     * crop-to-fill plan as external stabilization, but only when the effect's
     * own control asks for it (and external Stabilize is off).
     */
    private fun effectAlignmentSettings(effect: Effect): AlignmentSettings? {
        val base = AlignmentSettings(
            target = StabilizationTrackTarget.SCENE,
            lockToReference = true,
            reference = StabilizationReferenceFrame.FIRST,
            invertMask = false,
            rollStabilization = true,
            canvasMode = StabilizationCanvasMode.CROP_TO_FILL,
            cropOverflow = StabilizationCropOverflow.REDUCE_TO_FIT,
            maxCropZoom = userCropBudget(),
            smoothingMs = STABILIZATION_SMOOTHING_DEFAULT_MS,
            source = ""
        )
        return when (effect.baseEffect) {
            Effect.LIGHTEST_PIXELS -> when (
                model.lightTrailsAlign.value ?: LightTrailsAlignTarget.OFF
            ) {
                LightTrailsAlignTarget.OFF -> null
                LightTrailsAlignTarget.SCENE ->
                    base.copy(source = "Light Trails align scene")
                LightTrailsAlignTarget.STARS -> base.copy(
                    target = StabilizationTrackTarget.STARS,
                    source = "Light Trails align stars"
                )
            }
            Effect.HDR -> if (model.hdrAlignBracket.value != false) {
                base.copy(source = "HDR bracket align")
            } else null
            Effect.MOTION_EXTRACTION -> if (model.motionExtractAlign.value != false) {
                base.copy(
                    target = StabilizationTrackTarget.AUTO,
                    source = "Motion Extract align"
                )
            } else null
            else -> null
        }
    }

    private fun percentLabel(zoom: Double): String =
        "%.1f".format((zoom - 1.0) * 100.0)

    private fun resolveReferenceOrdinal(
        reference: StabilizationReferenceFrame,
        analysisIndices: List<Int>,
        startFrame: Int,
        endFrame: Int,
        pickedSourceFrame: Int?
    ): Int {
        if (analysisIndices.isEmpty()) return 0
        return when (reference) {
            StabilizationReferenceFrame.FIRST -> 0
            StabilizationReferenceFrame.MIDDLE -> analysisIndices.size / 2
            StabilizationReferenceFrame.PICKED -> {
                val wanted = pickedSourceFrame ?: ((startFrame + endFrame) / 2)
                analysisIndices.indices.minByOrNull {
                    kotlin.math.abs(analysisIndices[it] - wanted)
                } ?: 0
            }
        }
    }

    /** User's max-crop setting expressed as a zoom. 1.0 = never crop. */
    private fun userCropBudget(): Double =
        (model.stabilizationZoom.value ?: DEFAULT_CROP_ZOOM).toDouble()
            .coerceIn(1.0, MAX_AUTO_CROP_ZOOM)

    /**
     * Mask in processed-frame coordinates. Rotating/cropping a full-resolution
     * mask on every frame was one of the most expensive parts of the old loop;
     * do it once per mask and cache the result.
     */
    @Suppress("unused")
    private fun processedMask(width: Int, height: Int): Mat? =
        processedMask(width, height, invert = false)

    private fun processedMask(width: Int, height: Int, invert: Boolean): Mat? {
        val source = model.firstFrameMask.value
        if (source == null || source.empty()) return null
        if (stabilizationMaskSource == source.nativeObj &&
            stabilizationMaskInvert == invert &&
            stabilizationMaskCache?.cols() == width &&
            stabilizationMaskCache?.rows() == height
        ) {
            return stabilizationMaskCache
        }
        return try {
            val processed = applyEffects(source)
            var sized = processed
            if (sized.cols() != width || sized.rows() != height) {
                // The mask is authored at the full input resolution while analysis
                // frames are downscaled to ANALYSIS_WIDTH. Resize with NEAREST to keep
                // the painted region's edges.
                val resized = Mat()
                Imgproc.resize(
                    sized, resized,
                    org.opencv.core.Size(width.toDouble(), height.toDouble()),
                    0.0, 0.0, Imgproc.INTER_NEAREST
                )
                sized.release()
                sized = resized
            }
            val finalMask = if (invert) {
                val inverted = Mat()
                Core.bitwise_not(sized, inverted)
                sized.release()
                inverted
            } else {
                sized
            }
            stabilizationMaskCache?.release()
            stabilizationMaskCache = finalMask
            stabilizationMaskSource = source.nativeObj
            stabilizationMaskInvert = invert
            finalMask
        } catch (e: Exception) {
            Log.w("Stabilization", "Mask preparation failed", e)
            null
        }
    }

    /**
     * Apply a center-pivot affine. BORDER_REPLICATE guarantees the output never
     * contains black bars; the crop normally keeps sampling inside the source.
     * An expanded (panorama) plan passes its larger output canvas explicitly.
     */
    private fun warpFrame(
        frame: Mat,
        warp: Affine,
        outputWidth: Int = 0,
        outputHeight: Int = 0,
        blackEdges: Boolean = false
    ): Mat = warpFrameInternal(
        frame, warp, outputWidth, outputHeight, blackEdges, wantCoverage = false
    ).first

    private fun warpFrameWithCoverage(
        frame: Mat,
        warp: Affine,
        outputWidth: Int = 0,
        outputHeight: Int = 0,
        blackEdges: Boolean = true
    ): Pair<Mat, Mat?> = warpFrameInternal(
        frame, warp, outputWidth, outputHeight, blackEdges, wantCoverage = true
    )

    private fun warpFrameInternal(
        frame: Mat,
        warp: Affine,
        outputWidth: Int,
        outputHeight: Int,
        blackEdges: Boolean,
        wantCoverage: Boolean
    ): Pair<Mat, Mat?> {
        // A sub-pixel warp is pure resampling loss. Locked-off shots have an
        // identity plan, so pass the original pixels through bit-exact.
        val identity = kotlin.math.abs(warp.m00 - 1.0) < 1e-9 &&
            kotlin.math.abs(warp.m01) < 1e-9 &&
            kotlin.math.abs(warp.m10) < 1e-9 &&
            kotlin.math.abs(warp.m11 - 1.0) < 1e-9 &&
            kotlin.math.abs(warp.m02) < 0.05 &&
            kotlin.math.abs(warp.m12) < 0.05
        if (identity && (outputWidth <= 0 || (outputWidth == frame.cols() && outputHeight == frame.rows()))) {
            val mask = if (wantCoverage && blackEdges) {
                Mat(frame.rows(), frame.cols(), CvType.CV_8UC1, Scalar(255.0))
            } else null
            return frame to mask
        }

        val m = Mat(2, 3, CvType.CV_64F)
        m.put(0, 0, warp.m00, warp.m01, warp.m02)
        m.put(1, 0, warp.m10, warp.m11, warp.m12)
        val out = Mat()
        var coverage: Mat? = null
        val dsize = if (outputWidth > 0 && outputHeight > 0) {
            Size(outputWidth.toDouble(), outputHeight.toDouble())
        } else {
            frame.size()
        }
        try {
            // A crop plan zooms enough that BORDER_REPLICATE only affects sub-pixel
            // noise at the rim. Fixed-frame and expanded canvases legitimately have
            // areas this frame never saw: fill them cleanly with black instead of
            // smearing edge columns/rows across the canvas.
            Imgproc.warpAffine(
                frame, out, m, dsize,
                Imgproc.INTER_CUBIC,
                if (blackEdges) Core.BORDER_CONSTANT else Core.BORDER_REPLICATE,
                Scalar(0.0, 0.0, 0.0)
            )
            if (wantCoverage && blackEdges) {
                val srcMask = Mat(frame.rows(), frame.cols(), CvType.CV_8UC1, Scalar(255.0))
                try {
                    val warpedMask = Mat()
                    Imgproc.warpAffine(
                        srcMask, warpedMask, m, dsize,
                        Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
                    )
                    coverage = warpedMask
                } finally {
                    srcMask.release()
                }
            }
        } finally {
            m.release()
        }
        return out to coverage
    }

    private fun supportsCoverageMask(effect: Effect): Boolean = when (effect) {
        Effect.AVERAGE, Effect.ENDLESS_AVERAGE,
        Effect.AVERAGE_WEIGHTED_FOR_LAST, Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LAST,
        Effect.AVERAGE_WEIGHTED_FOR_LIGHT, Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT,
        Effect.LIGHTEST_PIXELS, Effect.ENDLESS_LIGHTEST_PIXELS,
        Effect.DARKEST_PIXELS, Effect.ENDLESS_DARKEST_PIXELS,
        Effect.ADD, Effect.ENDLESS_ADD,
        Effect.HDR,
        Effect.MEDIAN_STACK, Effect.ENDLESS_MEDIAN_STACK -> true
        else -> false
    }

    private fun resetStabilizationState() {
        stabilizerTracker.reset()
        stabilizationPath.clear()
        stabilizationLastIndex = -1
        stabilizationMaskCache?.release()
        stabilizationMaskCache = null
        stabilizationMaskSource = 0L
        stabilizationMaskInvert = false
    }

    /** Precomputed warps for one render, indexed by rendered-frame ordinal. */
    private class RenderStabilizationPlan(
        val warps: List<Affine>,
        val zoom: Double,
        val analyzedFrames: Int,
        val acceptedFrames: Int,
        val residualPx: Double,
        val outputWidth: Int,
        val outputHeight: Int,
        val expanded: Boolean,
        val starField: Boolean,
        val blackEdges: Boolean
    ) {
        fun warpAt(index: Int): Affine? = warps.getOrNull(index)
        val frameCount: Int get() = warps.size
    }

    private companion object {
        /** Analysis width. 3-4x cheaper than full res, no measurable accuracy loss. */
        const val ANALYSIS_WIDTH = 960
    }

    /** Container duration in ms, or null when the file cannot be probed. */
    private fun videoDurationMs(path: String): Long? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
        } catch (e: Exception) {
            Log.w("VideoProcessor", "Could not read output duration", e)
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    fun startRendering(outputPath: String, frameSink: FramesConsumer? = null): Boolean {
        failureMessage = null
        val input = model.framesInput.value ?: return false
        if (input.size == 0) {
            Log.e("VideoProcessor", "No frames to process")
            return false
        }

        // FIX: Acquire a Partial WakeLock so the CPU doesn't sleep when switching apps.
        // Acquired AFTER the early returns so it can never leak un-released.
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TimeLapse::VideoRender")
        wakeLock.acquire(60 * 60 * 1000L) // Max 1 hour

        var framesConsumer: FramesConsumer? = null

        try {
            val defaultTrimRange = model.trimRange.value ?: Pair(1f, input.size.toFloat())
            val trimRange = Pair(
                renderOverrides?.trimStart ?: defaultTrimRange.first,
                renderOverrides?.trimEnd ?: defaultTrimRange.second
            )

            // THE FIX: Perfect translation of trim state to frame indices, bypassing millisecond drift
            val startFrame = (trimRange.first.toInt() - 1).coerceAtLeast(0)
            val endFrame = (trimRange.second.toInt() - 1).coerceAtMost(input.size - 1)

            val actualStartFrame = startFrame.coerceAtMost(endFrame)
            val actualEndFrame = endFrame.coerceAtMost(input.size - 1)

            // Get TransformState for rotation and aspect ratio
            val transformState = model.transformState.value ?: MainViewModel.TransformState()
            val rotation = transformState.rotation
            val aspectRatio = transformState.getAspectRatio()
            
            Log.d("VideoProcessor", "Render params: startFrame=$actualStartFrame, endFrame=$actualEndFrame, total frames=${actualEndFrame - actualStartFrame + 1}")
            Log.d("VideoProcessor", "Render params: output dims=${width}x${height}, rotation=$rotation, aspectRatio=$aspectRatio")
            
            // 1. Remove double-swap. width and height are already correctly oriented by MainViewModel
            var outW = width
            var outH = height

            // 2. Adjust output dimensions to match the requested Aspect Ratio Crop
            if (aspectRatio != null && aspectRatio > 0f) {
                val srcRatio = outW.toFloat() / outH.toFloat()
                if (srcRatio > aspectRatio) {
                    // Source is wider than target -> crop width
                    outW = (outH * aspectRatio).toInt()
                } else {
                    // Source is taller than target -> crop height
                    outH = (outW / aspectRatio).toInt()
                }
            }

            // 3. Mandatory Even Dimension Sanitization for Hardware Encoders
            var finalWidth = (outW / 2) * 2
            var finalHeight = (outH / 2) * 2

            // Stills can be several times the output size (a 21 MP folder rendered
            // at 1440p). Pass 2 asks the input for a decode that still covers the
            // encoder frame, which cuts the per-frame Bitmap+Mat transient from
            // ~171 MB to ~43 MB and avoids "Failed to allocate 85675008 bytes" on
            // a 1.9 GB device. The target is in SOURCE orientation: for a 90/270
            // Transform rotation the rotated frame is finalWidth x finalHeight, so
            // the decoded frame must cover finalHeight x finalWidth before rotation.
            val rotated90 = rotation == 90 || rotation == 270
            val decodeTargetWidth = if (rotated90) finalHeight else finalWidth
            val decodeTargetHeight = if (rotated90) finalWidth else finalHeight
            Log.d(
                "VideoProcessor",
                "Render decode target: ${decodeTargetWidth}x$decodeTargetHeight " +
                        "(source ${input.width}x${input.height}, rotation=$rotation)"
            )

            // Export FPS is the user's output setting. previewFps only controls
            // the live preview; it must never silently override the saved file.
            val outFps = (model.outputFps.value ?: model.previewFps.value ?: 30).coerceAtLeast(1)
            val qualityPercent = (model.fileQuality.value ?: 90).coerceIn(1, 100)

            // Check if source is images (RGB from Android) vs video (BGR from OpenCV)
            val sourceIsImages = input is ImagesFramesInput

            val baseEffect = renderOverrides?.effect ?: model.visualEffect.value ?: Effect.NONE
            val isEndless = renderOverrides?.endless ?: (model.isEndless.value ?: false)
            // CONVERT TO ENDLESS HERE BEFORE THE WHEN BLOCK
            val effect = if (isEndless) baseEffect.toEndless() else baseEffect
            if (!effect.isRenderable) {
                failureMessage = "\"${effect.friendlyName}\" is not available in this " +
                    "build. Pick another effect."
                Log.w("VideoProcessor", "Render refused: $failureMessage (effect=$effect)")
                return false
            }
            if (effect.isStillOnly) {
                failureMessage = "\"${effect.friendlyName}\" renders a single still image, not a video."
                Log.w("VideoProcessor", "Render refused: $failureMessage (effect=$effect)")
                return false
            }
            val frameBlending = model.frameBlending.value ?: 10
            // Input speed: keep one source frame in every N, for EVERY effect.
            // This used to be limited to Effect.NONE ("stacking filters must ingest
            // 100% of the frames"), which made the slider a no-op in the Effects tab.
            // Super Resolution is the one deliberate exception: MFSR needs every
            // frame it can get for sub-pixel coverage, and it is rendered by
            // MFSRProcessor, not here.
            val skipFrames = InputSpeed.strideFor(effect, renderOverrides?.inputSpeed ?: (model.skipFrames.value ?: 1))
            Log.d("VideoProcessor", "Input speed: ${skipFrames}x (effect=$effect)")

            // Sampling is relative to actualStartFrame, so the first frame of the
            // trimmed range is always kept and this count is exact — it is the
            // number the progress dialog will actually reach.
            val totalFramesToProcess =
                InputSpeed.deliveredCount(actualEndFrame - actualStartFrame + 1, skipFrames)

            // A stacking window larger than the delivered frame count emits ZERO
            // output frames (SumFramesFilter only outputs at `frames.size >= size`).
            // At 60x a 100-frame clip delivers 2 frames, so the window must follow.
            val effectiveFrameBlending =
                InputSpeed.effectiveWindow(frameBlending, totalFramesToProcess)

            // ...but clamping the window to the delivered count means a run of
            // `delivered <= window` frames fills it exactly once and emits EXACTLY
            // ONE output frame. That is a 0-second MP4: MediaStore publishes it,
            // no gallery plays it, and auto-save used to copy it to the user's
            // library. Refuse before the work starts. (Measured: a 10 s / 300-frame
            // clip at 10x delivers 30 frames, which is exactly the default 30-frame
            // Darken/Average window.)
            val plannedOutputFrames = if (effect.usesStackWindow) {
                InputSpeed.windowedOutputCount(totalFramesToProcess, effectiveFrameBlending)
            } else {
                totalFramesToProcess
            }
            if (plannedOutputFrames < RenderOutput.MIN_FRAMES) {
                failureMessage = if (effect.usesStackWindow) {
                    // Report the REQUESTED intensity: the window was clamped down
                    // to the delivered count precisely because it could not fill.
                    "Not enough frames: $totalFramesToProcess frame(s) reach a " +
                        "$frameBlending-frame ${effect.friendlyName} stack, " +
                        "which yields a single 0-second frame. Lower Input speed or Intensity."
                } else {
                    "The selected range has only $totalFramesToProcess frame(s) — " +
                        "that is not a video."
                }
                Log.w("VideoProcessor", "Render refused: ${failureMessage}")
                return false
            }

            // ── Learned ETA ──────────────────────────────────────────────
            // One job covers every phase this render will execute, including the
            // post-loop retime that the progress bar never shows. The job is left
            // open (no finish()) so the caller can add the audio mux and gallery
            // write it performs after startRendering() returns.
            val externalAlignment = model.isStabilized.value == true &&
                !effect.hasBuiltInAlignment
            val effectAlignment = if (!effect.hasBuiltInAlignment) {
                effectAlignmentSettings(effect)
            } else null
            val alignmentActive = externalAlignment || effectAlignment != null
            val stabilizedNow = alignmentActive
            // The encoder is created after motion analysis so an expanded panorama
            // plan can set the output canvas size; frameSink == null is exactly the
            // condition under which a VideoWriter will exist.
            val hasAudioMux = frameSink == null && com.dan.timelapse.eta.EtaSpecs.shouldPlanMux(
                preserveAudio = model.preserveAudio.value == true,
                sourceIsVideo = input is VideoFramesInput
            )
            val etaSignature = com.dan.timelapse.eta.EtaApp.videoSignature(
                context = context,
                effect = effect.name,
                outWidth = finalWidth,
                outHeight = finalHeight,
                frames = totalFramesToProcess,
                stabilized = stabilizedNow
            )
            val etaSpec = com.dan.timelapse.eta.EtaSpecs.videoRender(
                signature = etaSignature,
                deliveredFrames = totalFramesToProcess,
                outWidth = finalWidth,
                outHeight = finalHeight,
                effect = effect.name,
                stackWindow = effectiveFrameBlending,
                stabilized = stabilizedNow,
                hasAudioMux = hasAudioMux,
                temperatureC = com.dan.timelapse.eta.EtaApp.batteryTemperatureC(context)
            )
            val job = try {
                com.dan.timelapse.eta.Eta.startJob(context, etaSpec)
            } catch (e: Exception) {
                Log.w("EtaEngine", "Could not start ETA job", e)
                null
            }
            etaJob = job
            Log.i(
                "EtaEngine",
                "video job: predicted=${job?.predictedTotalMs?.toLong() ?: -1}ms " +
                        "frames=$totalFramesToProcess out=${finalWidth}x$finalHeight effect=$effect " +
                        "stab=$stabilizedNow audio=$hasAudioMux samples=${job?.priorSamples ?: 0} " +
                        "key=${etaSignature.levelKey(0)}"
            )

            var renderUnitsPerFrame = com.dan.timelapse.eta.EtaUnits.megapixels(finalWidth, finalHeight)
                .coerceAtLeast(0.01) *
                com.dan.timelapse.eta.EtaUnits.effectCost(effect.name, effectiveFrameBlending)
            val analysisUnits = com.dan.timelapse.eta.EtaUnits.analysisUnits(
                totalFramesToProcess, finalWidth, finalHeight
            )

            // Push immediately so the UI shows "initializing..." instead of dead air
            onProgressWithStatus?.invoke(0, totalFramesToProcess, "Allocating buffers...")
            job?.let {
                onProgressWithETA?.invoke(
                    0, totalFramesToProcess, "Allocating buffers...", it.remainingMs()
                )
            }

            // Pass 1: motion analysis over the whole clip. This runs before the
            // encoder starts so the smoothing can be zero-phase and the crop can
            // be solved from the actual correction envelope. Reserving a slice of
            // the progress bar keeps the two passes monotonic.
            val progressHead = (totalFramesToProcess / 8).coerceIn(0, totalFramesToProcess)
            val progressTotal = totalFramesToProcess + progressHead
            var renderStabilization: RenderStabilizationPlan? = null
            var stabilizationOrdinal = 0
            // One-shot diagnostic: if pass 1 produced fewer states than pass 2 consumes,
            // every later frame silently renders unstabilized. Never silent.
            var warpExhaustedLogged = false
            if (alignmentActive) {
                // Probe with the SAME decode size pass 2 will deliver: the render
                // plan stores warps in processed-frame pixels and warpFrame() applies
                // them to the decoded frame, so both passes must agree.
                val probe = input.getRenderFrame(
                    actualStartFrame, decodeTargetWidth, decodeTargetHeight
                ) ?: input.firstFrame()
                val probeProcessed = try {
                    if (probe.empty()) null else applyEffects(probe)
                } finally {
                    probe.release()
                }
                if (probeProcessed != null && !probeProcessed.empty()) {
                    val probeWidth = probeProcessed.cols()
                    val probeHeight = probeProcessed.rows()
                    probeProcessed.release()
                    val step = skipFrames
                    val span = (actualEndFrame - actualStartFrame + 1).coerceAtLeast(1)
                    onProgressWithStatus?.invoke(0, progressTotal, "Analyzing motion...")
                    job?.beginPhase(com.dan.timelapse.eta.EtaPhase.ANALYZE, analysisUnits)
                    renderStabilization = buildRenderPlan(
                        input = input,
                        startFrame = actualStartFrame,
                        endFrame = actualEndFrame,
                        step = step,
                        renderWidth = probeWidth,
                        renderHeight = probeHeight,
                        settings = if (externalAlignment) null else effectAlignment
                    ) { index, _ ->
                        val progressed = (index - actualStartFrame + 1).coerceIn(0, span)
                        val scaled = (progressed.toLong() * progressHead / span).toInt()
                        val remaining = job?.progress(analysisUnits * progressed / span)
                            ?: -1L
                        onProgressWithStatus?.invoke(
                            scaled, progressTotal,
                            "Analyzing motion ($progressed/$span)"
                        )
                        onProgressWithETA?.invoke(
                            scaled, progressTotal,
                            "Analyzing motion ($progressed/$span)", remaining
                        )
                    }
                    job?.endPhase()
                    if (renderStabilization == null) {
                        // Analysis failed: fall back to the causal path rather than
                        // rendering without stabilization.
                        Log.w("Stabilization", "Two-pass analysis unavailable; using causal fallback")
                        model.updateStabilizationStatus(
                            "Stabilization analysis failed; using causal fallback."
                        )
                    }
                } else {
                    Log.w("Stabilization", "Probe frame unavailable; using causal fallback")
                    model.updateStabilizationStatus(
                        "Stabilization analysis unavailable; using causal fallback."
                    )
                }
            }
            if (model.isProcessingCancelled.value == true) return false

            // An expanded stabilization plan (star-field lock / panorama) owns a
            // larger output canvas than the source. Set the encoder size from it and
            // refresh the per-frame ETA cost for the actual canvas.
            if (renderStabilization?.expanded == true) {
                finalWidth = renderStabilization.outputWidth
                finalHeight = renderStabilization.outputHeight
                renderUnitsPerFrame = com.dan.timelapse.eta.EtaUnits
                    .megapixels(finalWidth, finalHeight)
                    .coerceAtLeast(0.01) *
                    com.dan.timelapse.eta.EtaUnits.effectCost(effect.name, effectiveFrameBlending)
                Log.i(
                    "Stabilization",
                    "Expanded canvas output: ${finalWidth}x$finalHeight"
                )
            }

            // `frameSink` turns this render into an image-sequence export: the exact
            // same prepared frames go to the sink instead of the encoder, and all
            // video-only stages (retime, audio mux, degeneracy) are skipped.
            val writer = if (frameSink == null) {
                VideoWriter(
                    outputPath, outFps, model.encodingH265.value ?: false,
                    finalWidth, finalHeight, sourceIsImages, qualityPercent
                )
            } else null
            val baseSink: FramesConsumer = frameSink ?: writer!!

            Log.d("VideoProcessor", "Using effect: $effect, isEndless: $isEndless, frameBlending: $frameBlending")
            val blendBias = model.blendBias.value ?: 50

            framesConsumer = when (effect) {
                Effect.ENDLESS_MEDIAN_STACK -> {
                    val filter = EndlessMedianFramesFilter(context, height >= 2160, baseSink)
                    filter.onBusyStateChanged = onBusyStateChanged
                    filter.onProgressWithStatus = onProgressWithStatus
                    filter.totalInputFrames = totalFramesToProcess // DIRECT ACCESS. NO REFLECTION.
                    filter
                }
                Effect.ENDLESS_AVERAGE -> EndlessAverageFramesFilter(baseSink)
                Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LAST -> EndlessAverageWeightedForLastFramesFilter(blendBias, baseSink)
                Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT -> EndlessAverageWeightedForLightFramesFilter(blendBias, baseSink)
                Effect.ENDLESS_LIGHTEST_PIXELS -> EndlessLightestPixelsFramesFilter(baseSink)
                Effect.ENDLESS_ADD -> EndlessAddFramesFilter(baseSink)
                Effect.ENDLESS_DARKEST_PIXELS -> EndlessDarkestPixelsFramesFilter(baseSink)
                Effect.ENDLESS_MOTION_EXTRACTION -> EndlessCumulativeMotionFramesFilter(
                    baseSink,
                    absolute = model.motionExtractAbsolute.value == true,
                    gain = (model.motionExtractGain.value ?: 1).toFloat()
                )

                Effect.AVERAGE -> AverageFramesFilter(effectiveFrameBlending, baseSink)
                Effect.AVERAGE_WEIGHTED_FOR_LAST -> AverageWeightedForLastFramesFilter(effectiveFrameBlending, blendBias, baseSink)
                Effect.AVERAGE_WEIGHTED_FOR_LIGHT -> AverageWeightedForLightFramesFilter(effectiveFrameBlending, blendBias, baseSink)
                Effect.LIGHTEST_PIXELS -> LightestPixelsFramesFilter(effectiveFrameBlending, baseSink)
                Effect.ADD -> AddFramesFilter(effectiveFrameBlending, baseSink)
                Effect.HDR -> HDRFramesFilter(effectiveFrameBlending, baseSink)
                Effect.TRANSITION -> TransitionFramesFilter(effectiveFrameBlending, baseSink)
                Effect.DARKEST_PIXELS -> DarkestPixelsFramesFilter(effectiveFrameBlending, baseSink)
                Effect.MOTION_EXTRACTION -> MotionExtractionWindowFramesFilter(
                    effectiveFrameBlending,
                    baseSink,
                    absolute = model.motionExtractAbsolute.value == true,
                    gain = (model.motionExtractGain.value ?: 1).toFloat()
                )
                Effect.MEDIAN_STACK -> MedianFramesFilter(effectiveFrameBlending, true, baseSink)
                else -> baseSink
            }

            // HARD RESET: Flush stale state from previous video renders
            resetStabilizationState()
            
            // Reset filter chain state for a clean workspace (new instance per render, safety reset)
            resetFilterChain(framesConsumer)

            framesConsumer.start()

            // FIX: Calculate frame multiplier to ensure minimum 1 second duration
            // If output would be shorter than 1 second, duplicate frames to reach target FPS
            var framesProcessed = 0
            val totalFrames = totalFramesToProcess
            var encodedFrameCount = 0 
            
            var lastProgressUpdateTime = 0L
            val progressThrottleMs = 250L 
            
            // Capture baseline temperature
            val thermalFilter = android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            val initialTemp = context.registerReceiver(null, thermalFilter)?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            // Throttle only if 3°C above baseline, or hard-cap at 45°C
            val thermalThreshold = maxOf(420, initialTemp + 30)
            
            // ETA tracking using Exponential Moving Average (EMA)
            // EMA adapts to thermal throttling and varying frame complexity
            // without wild swings from single-frame outliers.
            val WARMUP_FRAMES = 5 // Don't show ETA until this many frames processed
            val EMA_ALPHA = 0.15  // Smoothing factor: 0.15 = recent frames weighted ~15%, history ~85%
            var emaMsPerFrame = 0.0 // Smoothed average ms per frame
            var lastFrameEndTime = 0L // Timestamp when previous frame finished
            var firstFrameStartTime = 0L // When the first frame actually starts processing
            var frameStartTime: Long

            // Start single global watchdog thread (replaces per-frame Thread allocation)
            isRendering = true
            lastFrameStartMs = System.currentTimeMillis()
            lastFrameDebugInfo = "initializing"
            val frameWatchdogThread = Thread({
                while (isRendering) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                    if (System.currentTimeMillis() - lastFrameStartMs > 30_000) {
                        android.util.Log.e("VideoProcessor", "FRAME HANG DETECTED. lastFrameDebugInfo=$lastFrameDebugInfo")
                        android.util.Log.e("VideoProcessor", "Thread dump: " +
                            Thread.getAllStackTraces().entries.joinToString("\n") { (t, ste) ->
                                "${t.name} (${t.state}): ${ste.take(5).joinToString(" <- ") { it.toString() }}"
                            })
                    }
                }
            }, "FrameWatchdog")
            frameWatchdogThread.isDaemon = true
            frameWatchdogThread.start()

            val renderUnits = renderUnitsPerFrame * totalFramesToProcess
            job?.beginPhase(com.dan.timelapse.eta.EtaPhase.RENDER, renderUnits)

            input.forEachRenderFrame(
                start = actualStartFrame,
                step = skipFrames,
                targetWidth = decodeTargetWidth,
                targetHeight = decodeTargetHeight,
                progress = { current, total ->
                    if (current % 30 == 0) Log.d("VideoProcessor", "Processing frame $current of $total")
                }
            ) { index, total, frame ->
                Log.d("VideoProcessor", "RENDER FRAME: index=$index, total=$total, framesProcessed=$framesProcessed, encodedCount=$encodedFrameCount")
                // Declare OUTSIDE try block so finally can see them
                var processedFrame: Mat? = null
                var currentFrame: Mat? = null
                var finalFrame: Mat? = null
                var coverageMask: Mat? = null

                // THE FIX: Check cancellation at the START of each frame iteration (live check)
                if (model.isProcessingCancelled.value == true) {
                    Log.d("VideoProcessor", "Render cancelled at frame $index")
                    return@forEachRenderFrame false
                }
                
                // Sync to framesProcessed to prevent progress bar jumping
                if (framesProcessed % 5 == 0 && framesProcessed > 0) {
                    val batteryStatus = context.registerReceiver(null, thermalFilter)
                    val temp = batteryStatus?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
                    
                    if (temp >= thermalThreshold || temp >= 450) {
                        val isPlugged = batteryStatus?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1) ?: -1 != 0
                        val currentTempStr = "${temp / 10.0}°C"
                        val warningMsg = if (isPlugged) "Charging & Throttling ($currentTempStr)..." else "Cooling down ($currentTempStr)..."
                        
                        // THE FIX: Use framesProcessed instead of raw index
                        onProgressWithStatus?.invoke(framesProcessed + progressHead, progressTotal, warningMsg)
                        
                        try { Thread.sleep(if (isPlugged) 1000L else 500L) } catch (_: InterruptedException) {}
                    }
                }
                
                if (index > actualEndFrame) return@forEachRenderFrame false

                // Input speed decimation. The frame source normally honours the
                // stride itself (and skips the decode); this is the correctness
                // backstop for a provider that cannot, and it uses the SAME rule:
                // a stride relative to actualStartFrame, so the first frame is kept.
                if (!InputSpeed.keeps(index - actualStartFrame, skipFrames)) {
                    // The provider releases the delivered frame itself (framesinput
                    // contract); releasing it here would be a double release.
                    return@forEachRenderFrame true // Continue to next frame WITHOUT processing
                }
                
                frameStartTime = System.currentTimeMillis()
                lastFrameStartMs = frameStartTime
                lastFrameDebugInfo = "index=$index, framesProcessed=$framesProcessed, encodedCount=$encodedFrameCount"
                try {
                    if (!frame.empty()) {
                        // THE FIX: "None" Filter Color/Contrast Bypass
                        val isStabilized = alignmentActive
                        val transform = model.transformState.value
                        val hasTransform = (transform?.rotation ?: 0) > 0 || (transform?.getAspectRatio() ?: 0f) > 0f
                        
                        if (effect == Effect.NONE && !isStabilized && !hasTransform && frame.cols() == finalWidth && frame.rows() == finalHeight) {
                            // 100% Pure Bypass: Trim only. No rotation, no crop, no stabilization. 
                            // Clones raw frame directly to encoder to guarantee 0% color shift.
                            finalFrame = frame.clone()
                        } else {
                            // 1. Effects (Rotation + Aspect Ratio Crop)
                            processedFrame = applyEffects(frame)

                            // 2. Stabilization
                            // Prefer the precomputed (zero-phase, auto-cropped) plan.
                            // The render loop keeps its own ordinal so trimmed or
                            // skipped clips can never desynchronize pass 1 and pass 2.
                            val plan = renderStabilization
                            val stabilized = if (plan != null) {
                                val warp = plan.warpAt(stabilizationOrdinal)
                                stabilizationOrdinal++
                                if (warp != null) {
                                    val outW = if (plan.expanded) plan.outputWidth else 0
                                    val outH = if (plan.expanded) plan.outputHeight else 0
                                    if (plan.blackEdges && supportsCoverageMask(effect)) {
                                        val (warped, mask) = warpFrameWithCoverage(
                                            processedFrame, warp, outW, outH,
                                            blackEdges = plan.blackEdges
                                        )
                                        coverageMask = mask
                                        warped
                                    } else if (outW > 0) {
                                        warpFrame(
                                            processedFrame, warp,
                                            outW, outH,
                                            blackEdges = plan.blackEdges
                                        )
                                    } else {
                                        warpFrame(
                                            processedFrame, warp,
                                            blackEdges = plan.blackEdges
                                        )
                                    }
                                } else {
                                    if (!warpExhaustedLogged) {
                                        warpExhaustedLogged = true
                                        Log.w("VideoProcessor",
                                            "No stabilization warp for ordinal $stabilizationOrdinal " +
                                            "of ${plan.frameCount} — the analysis pass produced fewer " +
                                            "states than the render consumes. Remaining frames render unstabilized.")
                                    }
                                    processedFrame
                                }
                            } else if (effect.hasBuiltInAlignment ||
                                (!externalAlignment && alignmentActive)
                            ) {
                                processedFrame
                            } else {
                                applyStabilization(processedFrame, index - actualStartFrame)
                            }
                            if (stabilized.nativeObj != processedFrame.nativeObj) {
                                processedFrame.release()
                            }
                            processedFrame = stabilized

                            // 3. Final Resize 
                            // For "None" filter + Crop: If dimensions perfectly match after crop, SKIP Imgproc.resize
                            // This stops OpenCV's interpolation from subtly altering the contrast.
                            if (effect == Effect.NONE && processedFrame.cols() == finalWidth && processedFrame.rows() == finalHeight) {
                                finalFrame = processedFrame.clone()
                            } else {
                                finalFrame = Mat()
                                // Downscaling (e.g. 1080p -> 720p) must use INTER_AREA;
                                // INTER_LINEAR aliases fine detail.
                                val downscaling = finalWidth < processedFrame.cols() ||
                                    finalHeight < processedFrame.rows()
                                Imgproc.resize(
                                    processedFrame,
                                    finalFrame,
                                    Size(finalWidth.toDouble(), finalHeight.toDouble()),
                                    0.0,
                                    0.0,
                                    if (downscaling) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
                                )
                            }
                            
                            processedFrame.release()
                            processedFrame = null
                        }

                        Log.d("VideoProcessor", "FEEDING FRAME to consumer: encodedCount=$encodedFrameCount")
                        framesConsumer?.consume(encodedFrameCount, finalFrame!!, coverageMask)
                        coverageMask?.release()
                        coverageMask = null
                        Log.d("VideoProcessor", "FRAME CONSUMED: encodedCount=$encodedFrameCount")
                        encodedFrameCount++
                        finalFrame?.release()
                        finalFrame = null
                        
                        framesProcessed++
                        // Throttled progress update with EMA-based ETA
                        val currentTime = System.currentTimeMillis()
                        
                        // Track per-frame time for EMA
                        if (framesProcessed == 1) {
                            firstFrameStartTime = currentTime // Mark actual processing start
                            lastFrameEndTime = currentTime
                        } else {
                            val frameDuration = currentTime - lastFrameEndTime
                            lastFrameEndTime = currentTime
                            
                            if (framesProcessed <= WARMUP_FRAMES) {
                                // During warmup: use simple average of all frames so far
                                // (excludes frame 1 which has init overhead)
                                val elapsed = currentTime - firstFrameStartTime
                                emaMsPerFrame = elapsed.toDouble() / (framesProcessed - 1)
                            } else {
                                // After warmup: apply EMA to adapt to changing conditions
                                emaMsPerFrame = EMA_ALPHA * frameDuration + (1 - EMA_ALPHA) * emaMsPerFrame
                            }
                        }
                        
                        if (currentTime - lastProgressUpdateTime > progressThrottleMs || framesProcessed == totalFrames) {
                            val remainingFrames = (totalFrames - framesProcessed).coerceAtLeast(0)
                            // The learned job is authoritative when it exists: it knows
                            // the retime/mux/encode tail that "frames left x ms/frame"
                            // always reported as zero. The EMA below stays as the
                            // fallback for callers that run without an engine.
                            val learnedRemaining = job
                                ?.progress(renderUnitsPerFrame * framesProcessed)
                            val remainingTimeMillis = learnedRemaining
                                ?: if (framesProcessed >= WARMUP_FRAMES && emaMsPerFrame > 0) {
                                    (emaMsPerFrame * remainingFrames).toLong()
                                } else {
                                    -1L // Signal: still calculating
                                }
                            
                            if (effect == Effect.ENDLESS_MEDIAN_STACK && (framesConsumer as? EndlessMedianFramesFilter)?.isTilingMode == true) {
                                // PASS 1 (Tiling): Scale 0 to 100 -> 0 to 50
                                val scaledProgress = ((framesProcessed.toFloat() / totalFrames) * 50).toInt()
                                onProgressWithStatus?.invoke(scaledProgress, 100, "Analyzing Frames...")
                                onProgressWithETA?.invoke(scaledProgress, 100, "Analyzing Frames...", remainingTimeMillis)
                            } else {
                                // STANDARD RENDER
                                onProgress?.invoke(framesProcessed + progressHead, progressTotal)
                                val progressText = "Applying effects ($framesProcessed of $totalFrames frames)"
                                onProgressWithStatus?.invoke(framesProcessed + progressHead, progressTotal, progressText)
                                onProgressWithETA?.invoke(framesProcessed + progressHead, progressTotal, progressText, remainingTimeMillis)
                            }
                            
                            lastProgressUpdateTime = currentTime
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("VideoProcessor", "Frame processing failed at index $index", e)
                    throw e // Re-throw to let the caller handle cancellation
                } finally {
                    // FIX: Guarantee cleanup of processedFrame, currentFrame, and finalFrame even if exception occurs
                    // The input frame is managed by the provider, don't release it here
                    try {
                        processedFrame?.release()
                    } catch (_: Exception) {}
                    try {
                        currentFrame?.release()
                    } catch (_: Exception) {}
                    try {
                        finalFrame?.release()
                    } catch (_: Exception) {}
                    try {
                        coverageMask?.release()
                    } catch (_: Exception) {}
                }
                index < total
            }

            // 5. Pad short videos to at least 1 second to prevent MediaMuxer Error -38
            // REMOVED: Padding to fixed length causes trailing audio issues
            // Now using actual trimmed frame count for output duration

            resetStabilizationState()
            
            // Reset filter chain state for a clean workspace
            resetFilterChain(framesConsumer)
            
            // 1. Flush the encoder to disk BEFORE retiming
            try { framesConsumer?.stop(false) } catch(e: Exception) {}
            framesConsumer = null // Prevent finally block from running it again
            
            // Check cancellation before retiming (live check)
            if (model.isProcessingCancelled.value == true) {
                Log.d("VideoProcessor", "Render cancelled. Finalizing partial video...")
                // THE FIX: Do NOT delete the file. We want to keep the partially rendered video.
                // However, we must ensure we only retime the frames we actually processed.
                if (encodedFrameCount == 0) {
                    java.io.File(outputPath).delete()
                    return false
                }
                // Continue downward to retiming so the MOOV atom is properly adjusted 
                // for the partial frame count, allowing the user to play what was rendered.
            }
            
            // 2. TIMESTAMPS OVERRIDE: The Canvas encoder writes timestamps based on CPU wall-clock time.
            // We must strictly retime the file so it plays at a perfect target FPS regardless of render time.
            if (writer != null) {
            job?.let {
                it.beginPhase(
                    com.dan.timelapse.eta.EtaPhase.RETIME,
                    encodedFrameCount.toDouble().coerceAtLeast(1.0)
                )
                onProgressWithETA?.invoke(
                    progressTotal, progressTotal, "Finalizing video...", it.remainingMs()
                )
            }
            try {
                val tempPath = "$outputPath.tmp"
                val originalFile = java.io.File(outputPath)
                
                if (originalFile.exists() && originalFile.length() > 0) {
                    originalFile.renameTo(java.io.File(tempPath))

                    var extractor: android.media.MediaExtractor? = null
                    var muxer: android.media.MediaMuxer? = null
                    try {
                        extractor = android.media.MediaExtractor()
                        extractor.setDataSource(tempPath)
                        var videoTrackIndex = -1

                        for (i in 0 until extractor.trackCount) {
                            if (extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                                videoTrackIndex = i
                                break
                            }
                        }

                        if (videoTrackIndex >= 0) {
                            extractor.selectTrack(videoTrackIndex)
                            val format = extractor.getTrackFormat(videoTrackIndex)

                            muxer = android.media.MediaMuxer(outputPath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            val outTrack = muxer.addTrack(format)
                            muxer.start()

                            // Buffer size 10MB to safely hold 4K frames
                            val rawBufferSize = try { format.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) } catch(e: Exception) { 0 }
                            val safeBufferSize = if (rawBufferSize <= 0) 1024 * 1024 * 10 else rawBufferSize

                            val buffer = java.nio.ByteBuffer.allocateDirect(safeBufferSize)
                            val bufferInfo = android.media.MediaCodec.BufferInfo()

                            var newFrameIndex = 0L
                            val frameDurationUs = 1000000L / outFps

                            // Clamp to what the writer actually muxed. `encodedFrameCount`
                            // counts frames fed INTO the consumer, but Transition emits
                            // 1 + (N-1)*window samples, so using the input count truncated
                            // Transition renders to ~10% of their length.
                            val targetFrameCount =
                                if (writer.framesWritten > 0) writer.framesWritten else encodedFrameCount

                            while (newFrameIndex < targetFrameCount) {
                                val size = extractor.readSampleData(buffer, 0)
                                if (size < 0) break

                                bufferInfo.size = size
                                bufferInfo.offset = 0
                                // MediaExtractor and MediaCodec flags are NOT the same enum:
                                // SAMPLE_FLAG_PARTIAL (2) collides with BUFFER_FLAG_CODEC_CONFIG (2).
                                // Only the sync bit is meaningful here.
                                bufferInfo.flags =
                                    if (extractor.sampleFlags and
                                        android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0
                                    ) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                // FORCE PERFECT TIMESTAMPS
                                bufferInfo.presentationTimeUs = newFrameIndex * frameDurationUs

                                muxer.writeSampleData(outTrack, buffer, bufferInfo)

                                newFrameIndex++
                                extractor.advance()
                            }

                            muxer.stop()
                            muxer.release()
                            muxer = null
                            java.io.File(tempPath).delete()
                            Log.d("VideoProcessor", "Successfully retimed video to $outFps FPS with $targetFrameCount frames")
                        } else {
                            java.io.File(tempPath).renameTo(originalFile) // Revert if no video track
                        }
                    } finally {
                        // Any throw from writeSampleData/stop used to leak both the
                        // muxer (and its file descriptor) and the extractor. Same
                        // pattern as VideoTools.fastRemuxVideoSpeed.
                        muxer?.let { openMuxer ->
                            try { openMuxer.stop() } catch (muxerStop: Exception) {
                                Log.w("VideoProcessor", "muxer.stop() during retime cleanup failed", muxerStop)
                            }
                            try { openMuxer.release() } catch (muxerRelease: Exception) {
                                Log.w("VideoProcessor", "muxer.release() during retime cleanup failed", muxerRelease)
                            }
                        }
                        try { extractor?.release() } catch (extractorRelease: Exception) {
                            Log.w("VideoProcessor", "extractor.release() during retime cleanup failed", extractorRelease)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("VideoProcessor", "Retiming failed", e)
                // If it fails, try to recover original file
                val tempFile = java.io.File("$outputPath.tmp")
                if (tempFile.exists()) tempFile.renameTo(java.io.File(outputPath))
            }

            // Never publish a degenerate video. `encodedFrameCount` counts INPUT
            // frames, so a filter that never filled its window can still have
            // swallowed hundreds of them; only the writer knows how many frames
            // reached the encoder, and only the container knows the real duration.
            // A 1-frame MP4 reports 0 ms and cannot be played — it must not reach
            // the Finish screen, the auto-save, or MediaStore.
            if (model.isProcessingCancelled.value != true) {
                val producedFrames = writer.framesWritten
                val durationMs = videoDurationMs(outputPath)
                val fileLength = java.io.File(outputPath).length()
                val rejection = RenderOutput.rejectionReason(producedFrames, durationMs, fileLength)
                if (rejection != null) {
                    failureMessage = "Nothing was saved: $rejection" +
                        (durationMs?.let { " / $it ms" } ?: "") +
                        ". Lower Input speed or Intensity."
                    Log.e("VideoProcessor", "Degenerate output rejected: $failureMessage")
                    java.io.File(outputPath).delete()
                    return false
                }
                Log.d("VideoProcessor", "Output verified: $producedFrames frames, ${durationMs ?: -1} ms")
            }
            } // writer != null: retime, mux and degeneracy are video-only stages

            return true
        } catch(e: Exception) {
            Log.e("VideoProcessor", "Render failed", e)
            return false
        } catch(e: Throwable) {
            Log.e("VideoProcessor", "Render failed with Throwable", e)
            return false
        } finally {
            isRendering = false
            try {
                framesConsumer?.stop(false)
            } catch (e: Exception) {
                Log.e("VideoProcessor", "Error stopping framesConsumer in finally", e)
            }
            
            // FIX: Release the WakeLock when rendering finishes
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    /**
     * The app's frames are RGB end-to-end (BitmapFactory / Utils.matToBitmap
     * convention). The DNG writer and Imgcodecs.imwrite both expect BGR, so
     * convert once per still write. JPEG keeps RGB because it goes through
     * Bitmap.compress via Utils.matToBitmap.
     */
    private fun toBgrForWriting(rgb: Mat): Mat {
        if (rgb.channels() != 3) return rgb
        val bgr = Mat()
        Imgproc.cvtColor(rgb, bgr, Imgproc.COLOR_RGB2BGR)
        return bgr
    }

    /**
     * Write one still Mat. 16-bit Mats stay 16-bit for DNG/PNG/TIFF; JPEG is
     * converted to 8-bit with 1/257 first, because OpenCV's implicit CV_16U ->
     * CV_8U conversion clips every value >= 1 to white.
     */
    private fun writeStillMat(
        mat: Mat,
        outputFile: File,
        format: ImageOutputFormat
    ): Boolean {
        return when (format) {
            ImageOutputFormat.DNG -> {
                val bgr = toBgrForWriting(mat)
                try {
                    val error = RawDecoder.writeDng(
                        outputFile.absolutePath, bgr,
                        model.framesInput.value?.rawMetadataSource
                    )
                    if (error != null) {
                        Log.e("VideoProcessor", "DNG write failed: $error")
                    } else {
                        // The Finish screen displays a DNG through a sibling JPEG
                        // (BitmapFactory has no DNG decoder).
                        ImageFormatConverter.writePreview(bgr, outputFile)
                    }
                    error == null && outputFile.exists() && outputFile.length() > 0L
                } finally {
                    if (bgr !== mat) bgr.release()
                }
            }
            ImageOutputFormat.PNG -> {
                val bgr = toBgrForWriting(mat)
                val params = MatOfInt(Imgcodecs.IMWRITE_PNG_COMPRESSION, 3)
                try {
                    Imgcodecs.imwrite(outputFile.absolutePath, bgr, params)
                } finally {
                    params.release()
                    if (bgr !== mat) bgr.release()
                }
            }
            ImageOutputFormat.TIFF -> {
                val bgr = toBgrForWriting(mat)
                val params = MatOfInt(Imgcodecs.IMWRITE_TIFF_COMPRESSION, 1)
                try {
                    val ok = Imgcodecs.imwrite(outputFile.absolutePath, bgr, params)
                    // BitmapFactory has no TIFF decoder, so the Finish screen
                    // needs the sibling preview just like the DNG branch.
                    if (ok) ImageFormatConverter.writePreview(bgr, outputFile)
                    ok
                } finally {
                    params.release()
                    if (bgr !== mat) bgr.release()
                }
            }
            ImageOutputFormat.JPEG, ImageOutputFormat.AUTO -> {
                val eight = if (mat.depth() == CvType.CV_16U) {
                    val converted = Mat()
                    mat.convertTo(converted, CvType.CV_8UC3, 1.0 / 257.0)
                    converted
                } else mat
                val bmp = android.graphics.Bitmap.createBitmap(
                    eight.cols(), eight.rows(), android.graphics.Bitmap.Config.ARGB_8888
                )
                try {
                    org.opencv.android.Utils.matToBitmap(eight, bmp)
                    java.io.FileOutputStream(outputFile).use { out ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, out)
                    }
                    true
                } finally {
                    bmp.recycle()
                    if (eight !== mat) eight.release()
                }
            }
        }
    }

    private fun resolveStillFormat(
        requestedFormat: ImageOutputFormat?,
        outputFile: File
    ): ImageOutputFormat {
        val format = requestedFormat ?: ImageOutputFormat.fromExtension(outputFile.extension)
        return when (format) {
            ImageOutputFormat.AUTO -> ImageOutputFormat.fromExtension(outputFile.extension)
                ?: ImageOutputFormat.JPEG
            null -> ImageOutputFormat.JPEG
            else -> format
        }
    }

    suspend fun renderHighResSnapshot(
        targetFrameIndex: Int,
        outputFile: java.io.File,
        requestedFormat: ImageOutputFormat? = null
    ): Boolean {
        failureMessage = null
        val input = model.framesInput.value ?: return false
        var capturedMat: org.opencv.core.Mat? = null

        try {
            val snapshotConsumer = object : FramesConsumer {
                override fun start() {}
                override fun consume(index: Int, frame: org.opencv.core.Mat) {
                    if (capturedMat == null) capturedMat = org.opencv.core.Mat()
                    frame.copyTo(capturedMat)
                }
                override fun stop(canceled: Boolean) {}
                override fun getWindowSize(): Int = 0
            }

            val baseEffect = renderOverrides?.effect ?: model.visualEffect.value ?: Effect.NONE
            val isEndless = renderOverrides?.endless ?: (model.isEndless.value == true)
            val effect = if (isEndless) baseEffect.toEndless() else baseEffect
            if (!effect.isRenderable) {
                failureMessage = "\"${effect.friendlyName}\" is not available in this " +
                    "build. Pick another effect."
                Log.w("VideoProcessor", "Still export refused: $failureMessage (effect=$effect)")
                return false
            }
            if (effect.isStillOnly) {
                failureMessage = "\"${effect.friendlyName}\" is rendered by its own still-image path."
                Log.w("VideoProcessor", "Still export refused: $failureMessage (effect=$effect)")
                return false
            }
            val frameBlending = model.frameBlending.value ?: 10
            val blendBias = model.blendBias.value ?: 50

            val framesConsumer = when (effect) {
                Effect.ENDLESS_AVERAGE -> EndlessAverageFramesFilter(snapshotConsumer)
                Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LAST -> EndlessAverageWeightedForLastFramesFilter(blendBias, snapshotConsumer)
                Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT -> EndlessAverageWeightedForLightFramesFilter(blendBias, snapshotConsumer)
                Effect.ENDLESS_LIGHTEST_PIXELS -> EndlessLightestPixelsFramesFilter(snapshotConsumer)
                Effect.ENDLESS_ADD -> EndlessAddFramesFilter(snapshotConsumer)
                Effect.ENDLESS_DARKEST_PIXELS -> EndlessDarkestPixelsFramesFilter(snapshotConsumer)
                Effect.ENDLESS_MOTION_EXTRACTION -> EndlessCumulativeMotionFramesFilter(
                    snapshotConsumer,
                    absolute = model.motionExtractAbsolute.value == true,
                    gain = (model.motionExtractGain.value ?: 1).toFloat()
                )

                Effect.AVERAGE -> AverageFramesFilter(frameBlending, snapshotConsumer)
                Effect.AVERAGE_WEIGHTED_FOR_LAST -> AverageWeightedForLastFramesFilter(frameBlending, blendBias, snapshotConsumer)
                Effect.AVERAGE_WEIGHTED_FOR_LIGHT -> AverageWeightedForLightFramesFilter(frameBlending, blendBias, snapshotConsumer)
                Effect.LIGHTEST_PIXELS -> LightestPixelsFramesFilter(frameBlending, snapshotConsumer)
                Effect.ADD -> AddFramesFilter(frameBlending, snapshotConsumer)
                Effect.HDR -> HDRFramesFilter(frameBlending, snapshotConsumer)
                Effect.TRANSITION -> TransitionFramesFilter(frameBlending, snapshotConsumer)
                Effect.DARKEST_PIXELS -> DarkestPixelsFramesFilter(frameBlending, snapshotConsumer)
                Effect.MOTION_EXTRACTION -> MotionExtractionWindowFramesFilter(
                    frameBlending,
                    snapshotConsumer,
                    absolute = model.motionExtractAbsolute.value == true,
                    gain = (model.motionExtractGain.value ?: 1).toFloat()
                )
                Effect.MEDIAN_STACK -> MedianFramesFilter(frameBlending, true, snapshotConsumer)
                else -> snapshotConsumer
            }

            // HARD RESET: Flush stale state from previous video renders
            resetStabilizationState()
            
            // Reset filter chain state for a clean workspace (new instance per render, safety reset)
            resetFilterChain(framesConsumer)

            val defaultTrimRange = model.trimRange.value ?: Pair(1f, input.size.toFloat())
            val trimRange = Pair(
                renderOverrides?.trimStart ?: defaultTrimRange.first,
                renderOverrides?.trimEnd ?: defaultTrimRange.second
            )
            // trimRange is 1-based, convert to 0-based (same for images and video).
            val trimStartFrame = trimRange.first.toInt().coerceAtLeast(1) - 1
            val trimEndFrame = trimRange.second.toInt().coerceAtLeast(1) - 1
            val lastIndex = (input.size - 1).coerceAtLeast(0)
            val targetFrame = targetFrameIndex.coerceIn(0, lastIndex)
            val stillFormat = resolveStillFormat(requestedFormat, outputFile)

            // An explicitly picked frame wins over the trim range. If it lies
            // outside the trim, scan just enough frames for the stack to fill
            // instead of producing an empty bitmap. An in-trim pick near the trim
            // START has the same problem: a 30-frame window at trim frame 3 used to
            // see only 3 frames and emit nothing, so the scan may start a few frames
            // before the trim start (harmless: the exported still is still the picked
            // frame, and the window is a stack, not a range).
            val startFrame = StillStackWindow.startFrame(
                trimStartFrame = trimStartFrame,
                trimEndFrame = trimEndFrame,
                targetFrame = targetFrame,
                windowFrames = framesConsumer.stackingWindowFrames
            )
            val actualStartFrame = minOf(startFrame, targetFrame)
            val actualEndFrame = targetFrame

            // Stacked stills honour the same two-pass stabilization plan and canvas
            // policy as video: align the picked window, crop to fill, keep a fixed
            // frame with black edges, or expand the union canvas. Effect-owned
            // alignment (Light Trails / HDR / Motion Extract) applies here too.
            var stillStabilization: RenderStabilizationPlan? = null
            val stillExternalAlignment = model.isStabilized.value == true &&
                !effect.hasBuiltInAlignment
            val stillEffectAlignment = if (!effect.hasBuiltInAlignment) {
                effectAlignmentSettings(effect)
            } else null
            if (effect != Effect.NONE &&
                !effect.hasBuiltInAlignment &&
                (stillExternalAlignment || stillEffectAlignment != null)
            ) {
                val probe = input.getFrame(actualStartFrame)
                val probeProcessed = if (probe != null && !probe.empty()) {
                    applyEffects(probe)
                } else null
                probe?.release()
                if (probeProcessed != null && !probeProcessed.empty()) {
                    val pw = probeProcessed.cols()
                    val ph = probeProcessed.rows()
                    probeProcessed.release()
                    stillStabilization = buildRenderPlan(
                        input = input,
                        startFrame = actualStartFrame,
                        endFrame = actualEndFrame,
                        step = 1,
                        renderWidth = pw,
                        renderHeight = ph,
                        settings = if (stillExternalAlignment) null else stillEffectAlignment
                    )
                }
            }
            resetStabilizationState()
            var stillStabilizationOrdinal = 0

            // 16-bit Light Trails still: keep the RAW samples in CV_16U and
            // accumulate max in one Mat. The video filter cannot be reused here:
            // it emits (and the snapshot consumer copies) a full frame for every
            // input, which is pure memory churn for a stack that only needs the
            // final canvas. Endless is required for a full-sequence trail; the
            // windowed Light Trails path stays 8-bit.
            if (effect == Effect.ENDLESS_LIGHTEST_PIXELS &&
                input.isHighBitDepth &&
                stillFormat != ImageOutputFormat.JPEG
            ) {
                return renderHighBitDepthLightTrailsSnapshot(
                    input = input,
                    startFrame = actualStartFrame,
                    endFrame = actualEndFrame,
                    outputFile = outputFile,
                    format = stillFormat,
                    stabilizationPlan = stillStabilization
                )
            }

            framesConsumer.start()

            // ==========================================
            // PATH B: LEGACY NON-MFSR PIPELINE
            // ==========================================
            input.forEachFrame(start = actualStartFrame, progress = { current, total ->
                val percent = if (total > 0) ((current.toFloat() / total) * 100).toInt() else 0
                model.updateRenderProgress(percent)
            }) { index, _, frame ->
                // The still dialog's Cancel button sets this flag. Without a check
                // here the old code kept decoding every frame of a long stack and the
                // button appeared to do nothing.
                if (model.isProcessingCancelled.value == true) {
                    Log.i("VideoProcessor", "Still export cancelled at source frame $index")
                    return@forEachFrame false
                }
                if (index > actualEndFrame) return@forEachFrame false
                
                val isStackingEffect = effect != Effect.NONE
                // A still export is never decimated: input speed is a video-only
                // transform. Stacking effects need every frame so their window
                // fills; for NONE we take exactly the frame the user picked rather
                // than the first multiple of the stride.
                if (isStackingEffect || index == actualEndFrame) {
                    var processedFrame = applyEffects(frame)
                    var coverageMask: Mat? = null
                    val plan = stillStabilization
                    val stabilized = if (plan != null) {
                        val warp = plan.warpAt(stillStabilizationOrdinal)
                        stillStabilizationOrdinal++
                        if (warp != null) {
                            val outW = if (plan.expanded) plan.outputWidth else 0
                            val outH = if (plan.expanded) plan.outputHeight else 0
                            if (plan.blackEdges && supportsCoverageMask(effect)) {
                                val (warped, mask) = warpFrameWithCoverage(
                                    processedFrame, warp, outW, outH, plan.blackEdges
                                )
                                coverageMask = mask
                                warped
                            } else if (outW > 0) {
                                warpFrame(processedFrame, warp, outW, outH, plan.blackEdges)
                            } else {
                                warpFrame(processedFrame, warp, blackEdges = plan.blackEdges)
                            }
                        } else {
                            processedFrame
                        }
                    } else if (effect.hasBuiltInAlignment) {
                        processedFrame
                    } else {
                        applyStabilization(processedFrame, index - actualStartFrame)
                    }
                    if (stabilized.nativeObj != processedFrame.nativeObj) {
                        processedFrame.release()
                    }
                    processedFrame = stabilized
                    framesConsumer.consume(index - actualStartFrame, processedFrame, coverageMask)
                    coverageMask?.release()
                    processedFrame.release()
                }
                true
            }
            val cancelled = model.isProcessingCancelled.value == true
            framesConsumer.stop(cancelled)
            // A cancelled export must not publish a partial stack as the requested
            // still. The previous video and its frames stay untouched and usable.
            if (cancelled) {
                failureMessage = null
                return false
            }
            
            // Legacy path: 8-bit pixels (including the 8-bit windowed Light
            // Trails). The format writer preserves 16-bit whenever the Mat is
            // actually 16-bit, which is how the dedicated stack below reuses it.
            capturedMat?.let { mat ->
                val saved = writeStillMat(mat, outputFile, stillFormat)
                mat.release()
                return saved
            }

        } catch (e: Exception) {
            Log.e("VideoProcessor", "Deep render failed", e)
        } finally {
            capturedMat?.release()
        }
        return false
    }

    /**
     * 16-bit Light Trails still stack.
     *
     * Uses [FramesInput.getFrame16] with fixed exposure so camera RAW frames are
     * developed with LibRaw auto-bright disabled: every frame stays on one scale,
     * and a hazy early frame cannot win [Core.max] with a brighter sky. An 8-bit
     * source (or a frame whose 16-bit decode is unavailable) is promoted with
     * x257; it gains no precision, but the accumulator type stays consistent.
     *
     * One Mat is the whole stack. The video filter cannot be reused here: it
     * emits, and the snapshot consumer copies, a full frame for every input,
     * which is pure memory churn for a still that only needs the final canvas.
     *
     * The same two-pass stabilization plan and canvas policy apply here too;
     * Light Trails is a per-pixel max, so black unobserved margins from an
     * expanded/fixed canvas never dilute valid samples.
     */
    private suspend fun renderHighBitDepthLightTrailsSnapshot(
        input: FramesInput,
        startFrame: Int,
        endFrame: Int,
        outputFile: File,
        format: ImageOutputFormat,
        stabilizationPlan: RenderStabilizationPlan? = null
    ): Boolean {
        val accumulator = Mat()
        val total = (endFrame - startFrame + 1).coerceAtLeast(1)
        var decoded = 0
        var fallbacks8 = 0
        // The common star-trail case has no rotation or crop. applyEffects()
        // clones unconditionally, so skip it there and let Core.max read the
        // decoded frame directly; at 12 MP that saves a 72 MB copy per input.
        val transformState = model.transformState.value ?: MainViewModel.TransformState()
        val needsTransform = transformState.rotation != 0 || transformState.getAspectRatio() != null

        fun reportProgress(current: Int) {
            model.updateRenderProgress((current * 100) / total)
            onProgress?.invoke(current, total)
        }

        var warpOrdinal = 0
        try {
            for (index in startFrame..endFrame) {
                // Cancelable mid-stack: the still dialog's Cancel button sets this.
                if (model.isProcessingCancelled.value == true) {
                    Log.i("VideoProcessor", "16-bit Light Trails still cancelled at frame $index")
                    return false
                }
                val current = index - startFrame + 1
                val source16 = input.getFrame16(index, fixedExposure = true)
                val frame: Mat
                if (source16 != null &&
                    source16.depth() == CvType.CV_16U &&
                    source16.channels() == 3
                ) {
                    frame = source16
                } else {
                    source16?.release()
                    val eight = input.getFrame(index)
                    if (eight == null) {
                        Log.w(
                            "VideoProcessor",
                            "16-bit Light Trails: frame $index is undecodable, skipping"
                        )
                        reportProgress(current)
                        continue
                    }
                    val promoted = promoteTo16BitRgb(eight)
                    eight.release()
                    if (promoted == null) {
                        Log.w(
                            "VideoProcessor",
                            "16-bit Light Trails: frame $index has an unsupported layout, skipping"
                        )
                        reportProgress(current)
                        continue
                    }
                    fallbacks8++
                    frame = promoted
                }

                try {
                    if (frame.empty()) {
                        Log.w(
                            "VideoProcessor",
                            "16-bit Light Trails: frame $index decoded empty, skipping"
                        )
                        reportProgress(current)
                        continue
                    }
                    val transformed = if (needsTransform) applyEffects(frame) else frame
                    var processed = transformed
                    var warpedOwned: Mat? = null
                    try {
                        if (processed.empty()) {
                            Log.w(
                                "VideoProcessor",
                                "16-bit Light Trails: frame $index produced an empty Mat"
                            )
                            reportProgress(current)
                            continue
                        }
                        val plan = stabilizationPlan
                        if (plan != null) {
                            val warp = plan.warpAt(warpOrdinal)
                            warpOrdinal++
                            if (warp != null) {
                                val outW = if (plan.expanded) plan.outputWidth else 0
                                val outH = if (plan.expanded) plan.outputHeight else 0
                                val warped = if (outW > 0) {
                                    warpFrame(processed, warp, outW, outH, plan.blackEdges)
                                } else {
                                    warpFrame(processed, warp, blackEdges = plan.blackEdges)
                                }
                                if (warped.nativeObj != processed.nativeObj) {
                                    warpedOwned = warped
                                    processed = warped
                                }
                            }
                        }
                        if (accumulator.empty()) {
                            processed.copyTo(accumulator)
                        } else {
                            Core.max(accumulator, processed, accumulator)
                        }
                    } finally {
                        warpedOwned?.release()
                        if (transformed !== frame) transformed.release()
                    }
                } finally {
                    frame.release()
                }

                decoded++
                reportProgress(current)
            }

            if (accumulator.empty()) {
                failureMessage = "No frames could be decoded for the 16-bit Light Trails still."
                return false
            }
            if (model.isProcessingCancelled.value == true) {
                // Never write a partial trail over the requested still.
                return false
            }
            Log.i(
                "VideoProcessor",
                "16-bit Light Trails still: decoded=$decoded/$total, " +
                    "8-bitFallbacks=$fallbacks8, ${accumulator.cols()}x${accumulator.rows()} " +
                    "depth=${accumulator.depth()}, format=$format"
            )
            val saved = writeStillMat(accumulator, outputFile, format)
            if (!saved) {
                failureMessage = "Could not write the 16-bit Light Trails still."
            }
            return saved
        } catch (e: Exception) {
            Log.e("VideoProcessor", "16-bit Light Trails still failed", e)
            failureMessage = "16-bit Light Trails failed: ${e.message ?: e.javaClass.simpleName}"
            return false
        } finally {
            accumulator.release()
        }
    }

    /** Promote an 8-bit RGB frame to CV_16UC3 without inventing 16-bit detail. */
    private fun promoteTo16BitRgb(eight: Mat): Mat? {
        var rgb: Mat? = null
        val sixteen = Mat()
        return try {
            val source: Mat = when (eight.channels()) {
                3 -> eight
                1 -> Mat().also {
                    rgb = it
                    Imgproc.cvtColor(eight, it, Imgproc.COLOR_GRAY2RGB)
                }
                4 -> Mat().also {
                    rgb = it
                    Imgproc.cvtColor(eight, it, Imgproc.COLOR_RGBA2RGB)
                }
                else -> {
                    sixteen.release()
                    return null
                }
            }
            source.convertTo(sixteen, CvType.CV_16UC3, 257.0)
            sixteen
        } catch (e: Exception) {
            Log.w("VideoProcessor", "8-bit -> 16-bit promotion failed", e)
            sixteen.release()
            null
        } finally {
            rgb?.release()
        }
    }

    private fun experimentalPostProcess(rawFile: File, refinedFile: File): Boolean {
        var src: Mat? = null
        var lab: Mat? = null
        var claheBgr: Mat? = null
        var blurred: Mat? = null
        var dst: Mat? = null
        val channels = ArrayList<Mat>()
        var clahe: org.opencv.imgproc.CLAHE? = null

        try {
            src = Imgcodecs.imread(rawFile.absolutePath)
            if (src.empty()) return false

            lab = Mat()
            Imgproc.cvtColor(src, lab, Imgproc.COLOR_BGR2Lab)
            Core.split(lab, channels)
            
            clahe = Imgproc.createCLAHE(2.0, org.opencv.core.Size(8.0, 8.0))
            clahe.apply(channels[0], channels[0])
            
            Core.merge(channels, lab)
            claheBgr = Mat()
            Imgproc.cvtColor(lab, claheBgr, Imgproc.COLOR_Lab2BGR)

            blurred = Mat()
            Imgproc.GaussianBlur(claheBgr, blurred, org.opencv.core.Size(0.0, 0.0), 3.0)
            dst = Mat()
            Core.addWeighted(claheBgr, 1.5, blurred, -0.5, 0.0, dst)

            return Imgcodecs.imwrite(refinedFile.absolutePath, dst)

        } catch (e: Exception) {
            Log.e("MFSR_LAB", "Experimental processing failed", e)
            return false
        } finally {
            src?.release()
            lab?.release()
            claheBgr?.release()
            blurred?.release()
            dst?.release()
            for (m in channels) m.release()
            clahe?.collectGarbage()
        }
    }
}
