package com.dan.timelapse

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.dan.timelapse.data.Codec
import com.dan.timelapse.data.CropRatio
import com.dan.timelapse.data.PreviewTransformState
import com.dan.timelapse.data.SessionState
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.ImagesFramesInput
import com.dan.timelapse.framesinput.VideoFramesInput
import com.dan.timelapse.output.ImageFormatRules
import com.dan.timelapse.output.ImageFormatConverter
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.stabilization.DEFAULT_CROP_ZOOM
import com.dan.timelapse.stabilization.STABILIZATION_SMOOTHING_DEFAULT_MS
import com.dan.timelapse.stabilization.STABILIZATION_SMOOTHING_MAX_MS
import com.dan.timelapse.stabilization.STABILIZATION_SMOOTHING_MIN_MS
import com.dan.timelapse.stabilization.StabilizationCanvasMode
import com.dan.timelapse.stabilization.StabilizationCropOverflow
import com.dan.timelapse.stabilization.StabilizationReferenceFrame
import com.dan.timelapse.stabilization.StabilizationTrackTarget
import com.dan.timelapse.stabilization.MAX_AUTO_CROP_ZOOM
import com.dan.timelapse.utils.OutputParams
import com.dan.timelapse.utils.RenderOverrides
import com.dan.timelapse.utils.Settings
import com.dan.timelapse.utils.InputSpeed
import com.dan.timelapse.utils.HardwareUtils
import com.dan.timelapse.utils.getJvmUsedMemoryMB
import com.dan.timelapse.utils.getJvmMaxMemoryMB
import com.dan.timelapse.utils.getTimestamp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.opencv.core.Mat
import java.io.File
import java.io.FileOutputStream

class MainViewModel(application: Application) : AndroidViewModel(application) {
    // ===== Source Type Enum =====
    enum class SourceType { VIDEO, IMAGES, FOLDER }

    // ===== Debug StateFlow for MFSR & Pipeline Monitoring =====
    private val _debugLog = MutableStateFlow("MainViewModel initialized")
    val debugLog: StateFlow<String> = _debugLog.asStateFlow()

    fun appendDebugLog(message: String) {
        val usedMemMB = getJvmUsedMemoryMB()
        val maxMemMB = getJvmMaxMemoryMB()
        val timestamp = getTimestamp()
        val entry = "[$timestamp] $message | JVM: ${usedMemMB}MB/${maxMemMB}MB"
        _debugLog.value = _debugLog.value + "\n" + entry
    }

    fun clearDebugLog() {
        _debugLog.value = "Log cleared"
    }

    fun resetDebugLog() {
        _debugLog.value = "=== Debug Session Started ==="
    }
    
    /**
     * TransformState: Consolidated source of truth for rotation and aspect ratio.
     * Both TextureVideoView and VideoProcessor read from this state.
     */
    data class TransformState(
        val rotation: Int = 0, // 0, 90, 180, 270
        val aspectNumerator: Int = 0, // e.g., 1 for 1:1
        val aspectDenominator: Int = 0 // e.g., 1 for 1:1
    ) {
        /**
         * Returns true if a valid aspect ratio is set (not SOURCE)
         */
        fun hasAspectRatio(): Boolean = aspectNumerator > 0 && aspectDenominator > 0
        
        /**
         * Returns the aspect ratio as a float, or null if not set
         */
        fun getAspectRatio(): Float? = if (hasAspectRatio()) aspectNumerator.toFloat() / aspectDenominator else null
        
        /**
         * Returns true if rotation requires dimension swap (90 or 270 degrees)
         */
        fun requiresDimensionSwap(): Boolean = rotation == 90 || rotation == 270
    }
    
    var lastGeneratedFilePath: String? = null
    var lastGeneratedFrameCount: Int = 0
    private val _toastMessage = MutableLiveData<String>()
    val toastMessage: LiveData<String> = _toastMessage
    private val _brushRadius = MutableLiveData(30f)
    val brushRadius: LiveData<Float> = _brushRadius
    private val _scanFileEvent = MutableLiveData<String>()
    val scanFileEvent: LiveData<String> = _scanFileEvent

    // ===== New Persistence State Variables =====
    private val _lastSourceType = MutableLiveData(SourceType.VIDEO)
    val lastSourceType: LiveData<SourceType> = _lastSourceType

    /**
     * True once a share-sheet payload has been consumed. A configuration change recreates the
     * activity with the SAME launch intent; without this flag the share would be replayed over
     * whatever the user has chosen since.
     */
    var shareIntentConsumed: Boolean = false

    /**
     * True while the loaded media came from a share intent. A share grants a ONE-SHOT
     * read permission, so a share session must never be written into the saved session:
     * the next launch would restore a dead URI and overwrite the user's real session.
     * saveSession() is the single choke point; do not guard individual call sites.
     */
    var isSharedMediaSession: Boolean = false

    /**
     * Child URIs of a restored multi-select IMAGES session. Empty for folders and for
     * single picks, where [lastMediaUri] is enough.
     */
    private val _lastMediaUris = MutableLiveData<List<Uri>>(emptyList())
    val lastMediaUris: LiveData<List<Uri>> = _lastMediaUris
    
    private val _lastCodec = MutableLiveData(Codec.H264)
    val lastCodec: LiveData<Codec> = _lastCodec
    
    private val _isRenderValid = MutableLiveData(false)
    val isRenderValid: LiveData<Boolean> = _isRenderValid

    /** True when the rendered STILL matches the current settings. */
    private val _isStillRenderValid = MutableLiveData(false)
    val isStillRenderValid: LiveData<Boolean> = _isStillRenderValid
    
    private val _previewProgress = MutableLiveData(0.0f)
    val previewProgress: LiveData<Float> = _previewProgress
    
    private val _trimStartMs = MutableLiveData(0L)
    val trimStartMs: LiveData<Long> = _trimStartMs
    
    private val _trimEndMs = MutableLiveData(0L)
    val trimEndMs: LiveData<Long> = _trimEndMs

    // 0-based frame-index trim bounds (synced from trimRange in setTrimRange)
    private val _trimStart = MutableLiveData(0)
    val trimStart: LiveData<Int> = _trimStart

    private val _trimEnd = MutableLiveData(Int.MAX_VALUE)
    val trimEnd: LiveData<Int> = _trimEnd
    
    // Selected frame for image export, always a 0-based source frame index.
    private val _selectedFramePositionMs = MutableLiveData<Long?>(null)
    val selectedFramePositionMs: LiveData<Long?> = _selectedFramePositionMs

    fun clearSelectedFramePosition() {
        _selectedFramePositionMs.value = null
    }

    /**
     * The frame picker always stores a 0-based index into the ORIGINAL source,
     * regardless of whether it was driven by source frames or by a rendered
     * preview. That removes every index-vs-milliseconds ambiguity after a
     * render. Use [setSelectedFrameFromPicker] to write it.
     */
    fun resolveSelectedSourceFrameIndex(): Int? {
        val input = framesInput.value ?: return null
        val position = _selectedFramePositionMs.value ?: return null
        return position.toInt().coerceIn(0, (input.size - 1).coerceAtLeast(0))
    }

    /** True when the picker slider is showing a rendered video timeline (milliseconds). */
    private fun pickerUsesRenderedTimeline(): Boolean {
        val input = framesInput.value ?: return false
        return _processedVideoUri.value != null &&
            input !is com.dan.timelapse.framesinput.ImagesFramesInput
    }

    /**
     * Source frames per rendered frame. MUST match VideoProcessor's decimation:
     * every effect decimates except Super Resolution, which needs every frame for
     * sub-pixel coverage. If these two disagree, the seekbar maps the rendered
     * timeline onto the wrong source frames.
     */
    private fun pickerSkipFrames(): Int =
        InputSpeed.strideFor(_visualEffect.value ?: Effect.NONE, _skipFrames.value ?: 1)

    /** False when the current effect ignores input speed (Super Resolution, Star Stack). */
    fun isInputSpeedApplicable(): Boolean =
        !(_visualEffect.value ?: Effect.NONE).ignoresInputSpeed

    /**
     * Stack window the renderer will actually use for the current settings.
     *
     * A windowed filter emits nothing until its window is full, so the first
     * output frame corresponds to source frame `trimStart + (window-1)*stride`.
     * The picker<->source mapping must include that offset or every picked frame
     * is saved `(window-1)*stride` source frames away from the request.
     */
    private fun pickerStackWindow(): Int {
        val base = _visualEffect.value ?: Effect.NONE
        // An endless render accumulates instead of buffering a window, so its
        // first output is source frame 0, not `window - 1`.
        val effect = if (_isEndless.value == true) base.toEndless() else base
        if (!effect.usesStackWindow) return 1
        val input = framesInput.value ?: return 1
        val lastIndex = (input.size - 1).coerceAtLeast(0)
        val start = (_trimStart.value ?: 0).coerceIn(0, lastIndex)
        val end = (_trimEnd.value ?: lastIndex).coerceIn(start, lastIndex)
        val stride = pickerSkipFrames()
        val delivered = InputSpeed.deliveredCount(end - start + 1, stride)
        return InputSpeed.effectiveWindow(_frameBlending.value ?: 10, delivered)
    }

    /**
     * Store a picker value. Millisecond values from a rendered timeline are
     * converted back to a source frame index.
     */
    fun setSelectedFrameFromPicker(value: Long) {
        val input = framesInput.value
        if (input == null) {
            _selectedFramePositionMs.value = value
            return
        }
        val lastIndex = (input.size - 1).coerceAtLeast(0)
        val renderedTimeline = pickerUsesRenderedTimeline()
        val sourceIndex = if (renderedTimeline) {
            val outFps = (_outputFps.value ?: _previewFps.value ?: 30).coerceAtLeast(1)
            val renderedFrame = com.dan.timelapse.utils.RenderedTimeline
                .renderedFrameAtMs(value, outFps)
            com.dan.timelapse.utils.RenderedTimeline.sourceFrameForRendered(
                renderedFrame = renderedFrame,
                trimStartFrame = _trimStart.value ?: 0,
                stride = pickerSkipFrames(),
                windowFrames = pickerStackWindow()
            )
        } else {
            value.toInt()
        }
        // A rendered preview only contains the trimmed range: its slider maps the
        // last rendered frame one tick past the last source frame, which must clamp
        // to the TRIM end, not to the end of the full source clip.
        val maxIndex = if (renderedTimeline) {
            (_trimEnd.value ?: lastIndex).coerceIn(0, lastIndex)
        } else {
            lastIndex
        }
        val clamped = sourceIndex.coerceIn(0, maxIndex)
        invalidateStillForFrameChange(clamped)
        _selectedFramePositionMs.value = clamped.toLong()
    }

    /**
     * A rendered still belongs to ONE source frame. Picking a different frame
     * must drop it, or the Finish screen keeps saying "Frame N" while Save/Share
     * copies the still of the previously selected frame.
     */
    private fun invalidateStillForFrameChange(frame: Int) {
        if (_processedImageUri.value == null) return
        if (processedImageSourceFrame == frame) return
        processedImageSourceFrame = null
        experimentalRefinedUri = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _processedImageUri.value = null
        } else {
            _processedImageUri.postValue(null)
        }
    }

    /**
     * Inverse of [setSelectedFrameFromPicker]: the position in milliseconds on
     * the currently rendered video that corresponds to a source frame.
     *
     * Uses the rendered timeline whenever a rendered video exists — including for
     * IMAGE sequences. The Finish screen's Save/Share fallback decodes the picked
     * frame out of `lastGeneratedFilePath`; returning the raw source index for
     * images treated frame 50 as 50 ms (~ frame 1 at 30 fps), so the saved still
     * was never the frame the user had picked.
     */
    fun renderedPositionMsForSourceFrame(sourceIndex: Int): Long {
        if (_processedVideoUri.value == null) return sourceIndex.toLong()
        return com.dan.timelapse.utils.RenderedTimeline.sourceFrameToRenderedMs(
            sourceIndex = sourceIndex,
            trimStartFrame = _trimStart.value ?: 0,
            stride = pickerSkipFrames(),
            outputFps = _outputFps.value ?: _previewFps.value ?: 30,
            windowFrames = pickerStackWindow()
        )
    }

    /**
     * Ordinal (0-based) of the rendered output frame that shows [sourceIndex].
     * Used by Save/Share-Image to decode the exact output frame rather than
     * seeking to a boundary timestamp where floating-point rounding can land on
     * the neighbouring frame.
     */
    fun renderedFrameForSourceFrame(sourceIndex: Int): Long {
        if (_processedVideoUri.value == null) return sourceIndex.toLong()
        return com.dan.timelapse.utils.RenderedTimeline.renderedFrameForSource(
            sourceIndex = sourceIndex,
            trimStartFrame = _trimStart.value ?: 0,
            stride = pickerSkipFrames(),
            windowFrames = pickerStackWindow()
        ).toLong()
    }
    
    private val _autoSaveAfterRender = MutableLiveData(false)
    val autoSaveAfterRender: LiveData<Boolean> = _autoSaveAfterRender

    private var suppressAutoSaveOnce = false

    // ===== Render freshness =====
    /**
     * Does the output match the settings? Every renderer-relevant change bumps the
     * revision; a render records the revision it started from and compares on
     * completion, so an edit made mid-render leaves the file stale. See
     * [com.dan.timelapse.utils.RenderFreshness].
     *
     * Two outputs are tracked separately on purpose: exporting a still must never
     * make a stale video look current (or the reverse).
     */
    private val renderFreshness = com.dan.timelapse.utils.RenderFreshness()

    fun invalidateRender() {
        renderFreshness.invalidate()
        _isRenderValid.value = false
        _isStillRenderValid.value = false
    }

    /** Call once before a render starts; its completion compares against this. */
    fun beginRender() {
        renderFreshness.begin()
    }

    private fun renderIsCurrent(): Boolean = renderFreshness.isCurrent()
    
    fun updatePreviewProgress(progress: Float) {
        _previewProgress.value = progress.coerceIn(0.0f, 1.0f)
    }

    // Exposed as MutableLiveData for external postValue access
    val isPlaying = MutableLiveData(false)

    private fun getScaledTargetDimensions(): Pair<Int, Int> {
        val rotation = _rotation.value ?: 0
        val originalW = framesInput.value?.width ?: 1920
        val originalH = framesInput.value?.height ?: 1080
        val w = if (rotation == 90 || rotation == 270) originalH else originalW
        val h = if (rotation == 90 || rotation == 270) originalW else originalH

        // Enforce safe memory boundaries based on resolution settings.
        // The cap applies to the LONG edge so portrait sources work too.
        val resSetting = _resolution.value ?: com.dan.timelapse.utils.Settings.RES_1080P
        val maxDim = when (resSetting) {
            com.dan.timelapse.utils.Settings.RES_720P -> 1280
            com.dan.timelapse.utils.Settings.RES_4K -> 3840
            else -> 1920
        }

        // If already smaller than target, keep original
        if (w <= maxDim && h <= maxDim) return Pair(w, h)

        // Scale down proportionally to prevent OOM
        val ratio = w.toFloat() / h.toFloat()
        return if (w > h) {
            Pair(maxDim, (maxDim / ratio).toInt())
        } else {
            Pair((maxDim * ratio).toInt(), maxDim)
        }
    }

    val outputWidth: Int get() = getScaledTargetDimensions().first
    val outputHeight: Int get() = getScaledTargetDimensions().second
    
    // Exposed as MutableLiveData for external postValue access
    val isProcessing = MutableLiveData(false)
    
    // Processing progress with time estimation
    private val _processingProgress = MutableLiveData<Pair<Int, Int>>(Pair(0, 0))
    val processingProgress: LiveData<Pair<Int, Int>> = _processingProgress
    
    // Full-res render progress (0-100)
    private val _renderProgress = MutableLiveData(0)
    val renderProgress: LiveData<Int> = _renderProgress
    
    fun updateRenderProgress(percent: Int) {
        _renderProgress.postValue(percent.coerceIn(0, 100))
    }
    
    // Time estimation for rendering
    private val _estimatedTimeRemaining = MutableLiveData<String>("")
    val estimatedTimeRemaining: LiveData<String> = _estimatedTimeRemaining
    
    // Status text for the generate dialog (avoids findViewById spam from callbacks)
    private val _processingStatusText = MutableLiveData<String>("")
    val processingStatusText: LiveData<String> = _processingStatusText

    fun updateProcessingStatusText(text: String) {
        _processingStatusText.postValue(text)
    }

    // Cancel flag
    private val _isProcessingCancelled = MutableLiveData(false)
    val isProcessingCancelled: LiveData<Boolean> = _isProcessingCancelled
    
    fun startRenderingTimer() {
        _estimatedTimeRemaining.postValue("")
    }
    
    fun updateProcessingProgress(current: Int, total: Int) {
        _processingProgress.postValue(Pair(current, total))
    }
    
    /**
     * Called by VideoProcessor with a display ETA. The learned estimator in
     * com.dan.timelapse.eta is authoritative; the EMA value passed here is only
     * the fallback used when starting a learned job fails.
     */
    fun updateEstimatedTimeRemaining(remainingMs: Long) {
        _estimatedTimeRemaining.postValue(com.dan.timelapse.eta.EtaFormat.format(remainingMs))
    }
    
    fun cancelProcessing() {
        _isProcessingCancelled.postValue(true)
    }

    /**
     * Clears ONLY the cancel flag. A new still export must not inherit a cancel
     * from an earlier render, but [resetProcessingState] also wipes progress/ETA
     * text that may belong to another live job, so the still dialog calls this.
     */
    fun clearProcessingCancelled() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _isProcessingCancelled.value = false
        } else {
            _isProcessingCancelled.postValue(false)
        }
    }
    
    fun resetProcessingState() {
        // Callable from BOTH threads. MainActivity.clearSavedSession() runs inside
        // lifecycleScope.launch(Dispatchers.IO) on the stale-session paths, and
        // LiveData.setValue throws "Cannot invoke setValue on a background thread".
        // The startup path swallowed that into a bogus "Auto-load failed" ERROR and
        // cleared twice; onOpenLastSelection's catch bodies let it escape and crashed.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _isProcessingCancelled.value = false
            _processingProgress.value = Pair(0, 0)
            _estimatedTimeRemaining.value = ""
            _processingStatusText.value = ""
        } else {
            _isProcessingCancelled.postValue(false)
            _processingProgress.postValue(Pair(0, 0))
            _estimatedTimeRemaining.postValue("")
            _processingStatusText.postValue("")
        }
    }

    // ── Legacy MFSR ETA cache (removed) ─────────────────────────────────
    // The per-phase cache that used to live here was replaced by the learned
    // model in com.dan.timelapse.eta. Its keys ignored the render scale, it
    // predicted matrices/accumulate from the whole clip instead of the selected
    // frames, and it divided frames by milliseconds when applying the scan
    // correction. Do not reintroduce a second estimator: one model, one place.

    fun loadMfsrEtaCache() {
        Log.d("TimeLapse", "Legacy MFSR ETA cache ignored; using learned EtaEngine")
    }


    fun toggleEndless() {
        _isEndless.value = !(_isEndless.value ?: false)
        invalidateRender()
    }

    fun shouldLoopFrame(currentIndex: Int, endFrame: Int): Boolean {
        return (_isEndless.value == true) && (currentIndex >= endFrame)
    }

    private val _framesInput = MutableLiveData<FramesInput?>()
    val framesInput: LiveData<FramesInput?> = _framesInput

    private val _firstFrame = MutableLiveData<Mat?>()
    val firstFrame: LiveData<Mat?> = _firstFrame

    private val _firstFrameMask = MutableLiveData<Mat?>()
    val firstFrameMask: LiveData<Mat?> = _firstFrameMask
    private var lastFirstFrameMaskHash = 0

    private val _trimRange = MutableLiveData<Pair<Float, Float>>(Pair(1f, 100f))
    val trimRange: LiveData<Pair<Float, Float>> = _trimRange

    private val _frameToPreview = MutableLiveData<Int?>()
    val frameToPreview: LiveData<Int?> = _frameToPreview

    // Frame duration in milliseconds (for image sequences)
    private val _frameDuration = MutableLiveData(33) // ~30fps default
    val frameDuration: LiveData<Int> = _frameDuration

    private var scrubJob: Job? = null
    private val scrubDelay = 250L

    private val _isStabilized = MutableLiveData(false)
    val isStabilized: LiveData<Boolean> = _isStabilized

    // Motion mode: false = Smooth (remove jitter and keep pans), true = Lock.
    // Smooth remains the default; Lock plus the reference frame / roll / canvas
    // groups lives directly on the Transform tab.
    private val _alignToFirstFrame = MutableLiveData(false)
    val alignToFirstFrame: LiveData<Boolean> = _alignToFirstFrame

    /** What the tracker follows: Auto, Scene, Stars, or Mask. */
    private val _stabilizationTarget =
        MutableLiveData(StabilizationTrackTarget.AUTO)
    val stabilizationTarget: LiveData<StabilizationTrackTarget> = _stabilizationTarget

    /** Track outside the painted mask (invert mask selection). */
    private val _stabilizationInvertMask = MutableLiveData(false)
    val stabilizationInvertMask: LiveData<Boolean> = _stabilizationInvertMask

    /** Lock reference frame. Only used when alignToFirstFrame is true. */
    private val _stabilizationReference =
        MutableLiveData(StabilizationReferenceFrame.FIRST)
    val stabilizationReference: LiveData<StabilizationReferenceFrame> = _stabilizationReference

    /** Translation-only when false: keeps horizons level by skipping roll. */
    private val _stabilizationRoll = MutableLiveData(true)
    val stabilizationRoll: LiveData<Boolean> = _stabilizationRoll

    /**
     * Maximum auto-crop as a zoom factor. 1.10 = 10% default, 1.25 = 25% cap.
     * Only read when canvas mode is CROP_TO_FILL.
     */
    private val _stabilizationZoom = MutableLiveData(DEFAULT_CROP_ZOOM)
    val stabilizationZoom: LiveData<Float> = _stabilizationZoom

    private val _stabilizationCanvasMode =
        MutableLiveData(StabilizationCanvasMode.CROP_TO_FILL)
    val stabilizationCanvasMode: LiveData<StabilizationCanvasMode> = _stabilizationCanvasMode

    private val _stabilizationCropOverflow =
        MutableLiveData(StabilizationCropOverflow.EXPAND_CANVAS)
    val stabilizationCropOverflow: LiveData<StabilizationCropOverflow> =
        _stabilizationCropOverflow

    // Smoothing strength in output-playback milliseconds (150..1500 ms sigma).
    // Converted to frames with output FPS at render time.
    private val _stabilizationSmoothingMs =
        MutableLiveData(STABILIZATION_SMOOTHING_DEFAULT_MS)
    val stabilizationSmoothingMs: LiveData<Int> = _stabilizationSmoothingMs

    // Compact readout of what the last analysis actually chose.
    private val _stabilizationStatus = MutableLiveData("")
    val stabilizationStatus: LiveData<String> = _stabilizationStatus

    private val _orientation = MutableLiveData(0)
    val orientation: LiveData<Int> = _orientation

    private val _cropRatio = MutableLiveData(CropRatio.SOURCE)
    val cropRatio: LiveData<CropRatio> = _cropRatio

    private val _rotation = MutableLiveData(0)
    val rotation: LiveData<Int> = _rotation
    
    // TransformState: Single source of truth for rotation + aspect ratio
    private val _transformState = MutableLiveData(TransformState())
    val transformState: LiveData<TransformState> = _transformState
    
    private val _isZoomToFill = MutableLiveData(false)
    val isZoomToFill: LiveData<Boolean> = _isZoomToFill

    private val _previewTransform = MutableLiveData(PreviewTransformState())
    val previewTransform: LiveData<PreviewTransformState> = _previewTransform

    private val _zoomFactor = MutableLiveData(1f)
    val zoomFactor: LiveData<Float> = _zoomFactor

    private val _translationX = MutableLiveData(0f)
    val translationX: LiveData<Float> = _translationX

    private val _translationY = MutableLiveData(0f)
    val translationY: LiveData<Float> = _translationY

    // Light Trails is the default look: it is the one effect this app is built
    // around, and an app that opens on "None" hides every control that matters
    // until the user finds the picker. A saved session still wins (see
    // loadLastSession), so this only seeds a fresh session.
    private val _visualEffect = MutableLiveData(Effect.LIGHTEST_PIXELS)
    val visualEffect: LiveData<Effect> = _visualEffect

    private val _isEndless = MutableLiveData(false)
    val isEndless: LiveData<Boolean> = _isEndless

    private val _motionSampling = MutableLiveData(0)
    val motionSampling: LiveData<Int> = _motionSampling

    // G9-06: Trigger live effect preview when slider changes
    private val _triggerPreviewRefresh = MutableLiveData<Int>(0)
    val triggerPreviewRefresh: LiveData<Int> = _triggerPreviewRefresh

    private val _frameBlending = MutableLiveData(10)
    val frameBlending: LiveData<Int> = _frameBlending

    /** Label of the selected Star Stack run, shown on the Studio tray button. */
    val starRunLabel = MutableLiveData<String?>(null)

    /**
     * 0 = equal weights (plain Average), 100 = newest frame only. Between them
     * Motion Blur uses an exponential decay `r = 1 - (bias/100)^1.6`, so older
     * frames taper off smoothly instead of forming a flat tail. Only the two
     * weighted-average effects consume it; Average, Median and Darken are
     * unweighted by definition.
     */
    private val _blendBias = MutableLiveData(50)
    val blendBias: LiveData<Int> = _blendBias

    /**
     * Largest output scale Super Resolution may use, 1..4. It is a CEILING: the
     * memory / frame-count / phase-coverage policy can still pick lower, which is
     * why the UI says "up to". 1x fuses the frames without enlarging them, which is
     * a real use (noise and detail gain at native size). 4x is the historical
     * behaviour and stays the default.
     */
    private val _mfsrMaxScale = MutableLiveData(4f)
    val mfsrMaxScale: LiveData<Float> = _mfsrMaxScale

    /** Star Stack sky brightness slider, 0..100; see StarStackMath.skyTargetForSlider. */
    private val _starSkyBrightness = MutableLiveData(
        com.dan.timelapse.deepsky.StarStackMath.DEFAULT_SKY_SLIDER
    )
    val starSkyBrightness: LiveData<Int> = _starSkyBrightness

    // Per-effect controls (defaults preserve the measured/tuned behavior).
    private val _cleanGhostReject = MutableLiveData(true)
    val cleanGhostReject: LiveData<Boolean> = _cleanGhostReject
    private val _cleanMatchBrightness = MutableLiveData(true)
    val cleanMatchBrightness: LiveData<Boolean> = _cleanMatchBrightness
    private val _cleanDetail = MutableLiveData(50)
    val cleanDetail: LiveData<Int> = _cleanDetail
    private val _cleanChromaDenoise = MutableLiveData(true)
    val cleanChromaDenoise: LiveData<Boolean> = _cleanChromaDenoise

    private val _starRepairHotPixels = MutableLiveData(true)
    val starRepairHotPixels: LiveData<Boolean> = _starRepairHotPixels
    private val _starRemoveSkyglow = MutableLiveData(true)
    val starRemoveSkyglow: LiveData<Boolean> = _starRemoveSkyglow
    private val _starDenoiseChroma = MutableLiveData(true)
    val starDenoiseChroma: LiveData<Boolean> = _starDenoiseChroma

    private val _mfsrDetailEnhance = MutableLiveData(true)
    val mfsrDetailEnhance: LiveData<Boolean> = _mfsrDetailEnhance

    private val _motionExtractAbsolute = MutableLiveData(false)
    val motionExtractAbsolute: LiveData<Boolean> = _motionExtractAbsolute
    private val _motionExtractGain = MutableLiveData(1)
    val motionExtractGain: LiveData<Int> = _motionExtractGain

    /** Per-effect alignment options (defaults preserve existing behaviour). */
    private val _lightTrailsAlign = MutableLiveData(
        com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF
    )
    val lightTrailsAlign: LiveData<com.dan.timelapse.stabilization.LightTrailsAlignTarget> =
        _lightTrailsAlign
    private val _hdrAlignBracket = MutableLiveData(true)
    val hdrAlignBracket: LiveData<Boolean> = _hdrAlignBracket
    private val _motionExtractAlign = MutableLiveData(true)
    val motionExtractAlign: LiveData<Boolean> = _motionExtractAlign

    // Skip frames feature: 1 = process all frames, 2 = skip every other frame, etc.
    private val _skipFrames = MutableLiveData(1)
    val skipFrames: LiveData<Int> = _skipFrames

    // Speed multiplier: 19 sensible speed steps for the slider
    val speedOptions = intArrayOf(1, 2, 3, 4, 5, 6, 10, 12, 15, 20, 24, 30, 60, 90, 120, 150, 180, 240, 300)
    
    // The actual selected speed multiplier (default 1x)
    private val _speedMultiplier = MutableLiveData(1)
    val speedMultiplier: LiveData<Int> = _speedMultiplier

    fun setSpeedMultiplierFromIndex(index: Int) {
        val safeIndex = index.coerceIn(0, speedOptions.size - 1)
        val selectedSpeed = speedOptions[safeIndex]
        _speedMultiplier.value = selectedSpeed
        
        // Feed this directly into the skipFrames logic!
        // 6x speed = keep 1, skip 5. So skipFrames interval is 6.
        setSkipFrames(selectedSpeed)
        
        // Invalidate render cache so user knows a new render is needed
        invalidateRender()
    }

    private val _speed = MutableLiveData(1)
    val speed: LiveData<Int> = _speed

    // Preview FPS options for non-destructive playback speed control
    val previewFpsOptions = intArrayOf(1, 5, 10, 15, 30, 60)
    
    private val _previewFps = MutableLiveData(30)
    val previewFps: LiveData<Int> = _previewFps

    fun setPreviewFpsFromIndex(index: Int) {
        val safeIndex = index.coerceIn(0, previewFpsOptions.size - 1)
        _previewFps.value = previewFpsOptions[safeIndex]
        
        // CRITICAL: We MUST invalidate the render because the MP4 
        // Presentation Time Stamps (PTS) need to be rewritten.
        invalidateRender()
    }

    private val _triggerStudioProcess = MutableLiveData<Unit>()
    val triggerStudioProcess: LiveData<Unit> = _triggerStudioProcess

    private val _resolution = MutableLiveData(Settings.RES_1080P)
    val resolution: LiveData<Int> = _resolution

    /**
     * Still-image Save format. AUTO resolves to DNG for camera RAW, PNG for
     * 16-bit TIFF/PNG, and JPEG for everything else (see ImageFormatRules).
     * The 16-bit Light Trails still resolves to TIFF (sRGB-gamma data, so TIFF is
     * the predictable interchange). Star Stack from RAW/high-bit sources also
     * resolves to TIFF; Star Stack from an ordinary JPEG burst keeps JPEG.
     */
    private val _imageOutputFormat = MutableLiveData(ImageOutputFormat.AUTO)
    val imageOutputFormat: LiveData<ImageOutputFormat> = _imageOutputFormat

    private val _encodingH265 = MutableLiveData(true)
    val encodingH265: LiveData<Boolean> = _encodingH265

    private val _preserveAudio = MutableLiveData(true)
    val preserveAudio: LiveData<Boolean> = _preserveAudio
    
    private val _isH265Supported = MutableLiveData(false)
    val isH265Supported: LiveData<Boolean> = _isH265Supported

    private val _fileQuality = MutableLiveData(90)
    val fileQuality: LiveData<Int> = _fileQuality

    private val _outputFps = MutableLiveData(30)
    val outputFps: LiveData<Int> = _outputFps

    private val _processedVideoUri = MutableLiveData<Uri?>()
    val processedVideoUri: LiveData<Uri?> = _processedVideoUri

    private val _processedImageUri = MutableLiveData<Uri?>()
    val processedImageUri: LiveData<Uri?> = _processedImageUri

    private val _isSaveReady = MutableLiveData(false)
    val isSaveReady: LiveData<Boolean> = _isSaveReady

    val isMediaLoading = MutableLiveData<Boolean>(false)

    private val _triggerSaveVideo = MutableLiveData<Unit>()
    val triggerSaveVideo: LiveData<Unit> = _triggerSaveVideo

    private val _triggerSaveFrame = MutableLiveData<Unit>()
    val triggerSaveFrame: LiveData<Unit> = _triggerSaveFrame

    private val _triggerSaveStill = MutableLiveData<Unit>()
    val triggerSaveStill: LiveData<Unit> = _triggerSaveStill
    
    private val _triggerFullResRender = MutableLiveData<Unit?>()
    val triggerFullResRender: LiveData<Unit?> = _triggerFullResRender

    private var _lastProcessedParams: OutputParams? = null
    val lastProcessedParams: OutputParams? get() = _lastProcessedParams

    fun setLastProcessedParams(params: OutputParams?) {
        _lastProcessedParams = params
        _isSaveReady.value = params != null
        // Video render completed: it is fresh only if nothing changed meanwhile.
        if (params != null) _isRenderValid.value = renderIsCurrent()
    }

    /** Explicitly enable/disable Save/Share (e.g. after a cancelled render). */
    fun setSaveReady(ready: Boolean) {
        _isSaveReady.value = ready
    }
    
    // ===== Trim Helpers for Trim-Sync =====
    fun getTrimStartMs(): Long = _trimStartMs.value ?: 0L
    fun getTrimEndMs(): Long = _trimEndMs.value ?: Long.MAX_VALUE
    
    fun setTrimStartMs(ms: Long) {
        _trimStartMs.value = ms
        invalidateRender()
    }
    
    fun setTrimEndMs(ms: Long) {
        _trimEndMs.value = ms
        invalidateRender()
    }
    
    fun setLastSourceType(type: SourceType) {
        _lastSourceType.value = type
        invalidateRender()
    }
    
    fun setLastCodec(codec: Codec) {
        _lastCodec.value = codec
    }
    
    fun setAutoSaveAfterRender(autoSave: Boolean) {
        _autoSaveAfterRender.value = autoSave
        // Persist straight away. The switch lives in a bottom sheet and only onPause used
        // to write the session, so a force-stop could silently revert the user's choice.
        if (framesInput.value != null) {
            try {
                saveSession(getApplication())
            } catch (_: Exception) {
                // Never let a persistence hiccup break the toggle itself.
            }
        }
    }

    private fun gcd(a: Int, b: Int): Int {
        return if (b == 0) a else gcd(b, a % b)
    }

    private fun getAspectRatioString(width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return "16:9"
        val common = gcd(width, height)
        return "${width / common}:${height / common}"
    }

    fun triggerSaveVideo() { _triggerSaveVideo.value = Unit }
    fun triggerSaveFrame() { _triggerSaveFrame.value = Unit }
    fun triggerSaveStill() { _triggerSaveStill.value = Unit }

    fun setFramesInput(input: FramesInput?) {
        setFramesInput(input, keepEffectState = false)
    }

    /**
     * @param keepEffectState true on a session restore. `loadLastSession()` has already
     *   applied the saved effect, Endless flag and Intensity; resetting them here (as a
     *   NEW media pick must) silently discarded exactly the three settings the session
     *   exists to remember. The media-type defaults still apply to every other field.
     */
    fun setFramesInput(input: FramesInput?, keepEffectState: Boolean) {
        isMediaLoading.postValue(true)
        lastGeneratedFilePath = null
        _framesInput.value?.release()
        _framesInput.value = input
        clearStabilizationStatus()
        isMediaLoading.postValue(false)
        if (input != null) {
            // A RAW session and an 8-bit session remember different Save formats.
            restoreImageOutputFormatFor((input as? ImagesFramesInput)?.hasRawFrames == true)
            _firstFrame.value = input.firstFrame()
            _firstFrameMask.value = Mat()
            lastFirstFrameMaskHash = 0
            
            // Reset UI states to defaults on media load
            if (!keepEffectState) {
                _isEndless.value = false
                _visualEffect.value = Effect.LIGHTEST_PIXELS
                _frameBlending.value = minOf(10, input.size).coerceAtLeast(2)
            }

            // A frame picked for the previous media must never leak into the new one.
            _selectedFramePositionMs.value = null
            
            // FIX 4: Reset skipFrames to 1 for new media
            _skipFrames.value = 1
            // ...and reset the visible speed with it. These two used to diverge:
            // the summary kept saying "60x" while the render silently used 1x.
            _speedMultiplier.value = 1
            
            // Set default preview FPS based on input type
            val defaultPreviewFps = when (input) {
                is VideoFramesInput -> input.fps
                is ImagesFramesInput -> if (input.size > 30) 30 else 5
                else -> 30
            }
            _previewFps.value = defaultPreviewFps

            if (!keepEffectState) {
                // CONSTRAINT 1: Set default trim range based on input type
                if (input is VideoFramesInput) {
                    // For video, default to 10 seconds max (min of 300 frames at 30fps or total frames)
                    val defaultEnd = minOf(300f, input.size.toFloat())
                    _trimRange.postValue(Pair(1f, defaultEnd))

                    // THE FIX: Use floating-point division (1000.0) and initialize 0-based indices
                    _trimStartMs.postValue(0L)
                    val endMs = (defaultEnd * 1000.0 / (input.fps.coerceAtLeast(1))).toLong()
                    _trimEndMs.postValue(endMs)
                    _trimStart.postValue(0)
                    _trimEnd.postValue(defaultEnd.toInt() - 1)
                } else {
                    // Images: Default to 300 frames max (safe chunk to prevent device lock-up)
                    val defaultEnd = minOf(300f, input.size.toFloat())
                    _trimRange.postValue(Pair(1f, defaultEnd))

                    // THE FIX: Use floating-point division and initialize 0-based indices
                    _trimStartMs.postValue(0L)
                    _trimEndMs.postValue(((input.size - 1) * 1000.0 / 30).toLong())
                    _trimStart.postValue(0)
                    _trimEnd.postValue(defaultEnd.toInt() - 1)
                }

                // Restore per-URI trim if previously saved
                val uri = input.videoUri
                if (uri != null) {
                    val prefs = getApplication<Application>().getSharedPreferences("TimeLapsePrefs", Context.MODE_PRIVATE)
                    val savedStart = prefs.getInt("trim_start_${uri.hashCode()}", -1)
                    val savedEnd = prefs.getInt("trim_end_${uri.hashCode()}", -1)
                    if (savedEnd > savedStart) {
                        _trimRange.postValue(Pair(savedStart.toFloat(), savedEnd.toFloat()))
                        // Keep the 0-based frame bounds and ms mirrors in sync with the
                        // restored range: the frame picker and Save-Image mapping read
                        // _trimStart, while VideoProcessor reads trimRange. A stale 0 here
                        // saved/rendered a frame offset by the trim start.
                        val fps = input.fps.coerceAtLeast(1)
                        _trimStart.postValue((savedStart - 1).coerceAtLeast(0))
                        _trimEnd.postValue((savedEnd - 1).coerceAtLeast(0))
                        _trimStartMs.postValue(((savedStart - 1).coerceAtLeast(0) * 1000.0 / fps).toLong())
                        _trimEndMs.postValue((savedEnd * 1000.0 / fps).toLong())
                    }
                }
            }
            // On a session restore loadLastSession() already restored the trim
            // range and rotation. Resetting them here (the new-media path) made
            // every restored trim fall back to a 300-frame default and rotation 0.

            if (maxOf(input.width, input.height) < 3840 && _resolution.value == Settings.RES_4K) {
                _resolution.value = Settings.RES_1080P
            }

            if (!keepEffectState) {
                _rotation.value = 0
                _cropRatio.value = CropRatio.SOURCE
                _transformState.value = TransformState() // Reset transform state
                _previewTransform.value = PreviewTransformState()
            } else {
                // Keep the rotation restored by loadLastSession and re-derive the
                // transform state from it (crop is not persisted per session).
                _transformState.value = (_transformState.value ?: TransformState()).copy(
                    rotation = _rotation.value ?: 0
                )
            }
        } else {
            _firstFrame.value = null
            _firstFrameMask.value = null
            lastFirstFrameMaskHash = 0
            _trimRange.value = Pair(1f, 100.0f)
            _selectedFramePositionMs.value = null
        }
        setLastProcessedParams(null)
        _processedVideoUri.value = null
        _processedImageUri.value = null
        processedImageSourceFrame = null
        experimentalRefinedUri = null
        pendingFullResAction = null
    }

    fun getFormattedExportName(extension: String, overrides: RenderOverrides? = null): String {
        val originalName = (_framesInput.value?.name ?: "Timelapse").substringBeforeLast(".")
        val effect = overrides?.effect ?: _visualEffect.value ?: Effect.NONE
        val isEndless = overrides?.endless ?: (_isEndless.value == true)
        val endless = if (isEndless && effect.supportsEndless) "_Endless" else ""
        val effectName = if (effect != Effect.NONE) "_${effect.friendlyName.replace(" ", "")}" else ""
        return "${originalName}${effectName}${endless}.${extension}"
    }

    fun triggerFullResRender() {
        _triggerFullResRender.value = Unit
    }

    fun clearTriggerFullResRender() {
        _triggerFullResRender.value = null
    }

    val isFullResExportEnabled = MutableLiveData(false)
    var pendingFullResAction: String? = null
    var experimentalRefinedUri: Uri? = null

    /**
     * Source frame the current rendered still was anchored on. Set by the
     * renderers; Save/Share use it (through [invalidateStillForFrameChange]) to
     * refuse to copy a still that belongs to a different frame than the one the
     * Finish screen currently shows as selected.
     */
    private var processedImageSourceFrame: Int? = null

    fun setProcessedImageSourceFrame(index: Int?) {
        processedImageSourceFrame = index
    }

    fun setProcessedImageUri(uri: Uri?) {
        // A cleared still no longer has a frame to belong to.
        if (uri == null) processedImageSourceFrame = null
        // Format conversion runs on an IO thread; LiveData.setValue would throw
        // "Cannot invoke setValue on a background thread" there.
        val fresh = uri != null && renderIsCurrent()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            _processedImageUri.value = uri
            _isStillRenderValid.value = fresh
        } else {
            _processedImageUri.postValue(uri)
            _isStillRenderValid.postValue(fresh)
        }
    }

    /**
     * Local file backing the currently displayed rendered image (MFSR output or a
     * full-res still). Used by Save/Share so they copy the real rendered pixels
     * instead of the downscaled preview bitmap.
     */
    fun getProcessedImageFile(): File? {
        val uri = _processedImageUri.value ?: return null
        val path = uri.path ?: return null
        val file = File(path)
        return if (file.exists() && file.length() > 0) file else null
    }

    private fun getUniqueFile(folder: File, baseName: String, extension: String): File {
        var file = File(folder, "$baseName.$extension")
        var counter = 1
        while (file.exists()) {
            file = File(folder, "${baseName}_${counter++}.$extension")
        }
        return file
    }

    fun saveVideoToGallery(baseNameWithExt: String) {
        val filePath = lastGeneratedFilePath

        if (filePath == null) {
            _toastMessage.value = "Error: No file to save."
            return
        }
        // Safety net: MFSR produces a JPEG. Never mux those bytes into the video collection.
        if (!filePath.endsWith(".mp4", ignoreCase = true)) {
            _toastMessage.value = "Error: current render is not a video."
            return
        }

        // Strip extension from baseName if present
        val baseName = baseNameWithExt.substringBeforeLast(".")
        
        // Capture for lambda
        val safeFilePath: String = filePath

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val sourceFile = File(safeFilePath)
                if (!sourceFile.exists()) {
                    withContext(Dispatchers.Main) { _toastMessage.value = "Error: Rendered file missing" }
                    return@launch
                }

                // A one-frame MP4 reports a 0 ms duration: it is a corrupt entry in
                // every gallery and player. The renderer already refuses to publish
                // one, but Save/Share on the Finish screen can point at a stale or
                // partial file, so the last write before MediaStore re-checks.
                // A file that cannot be probed at all (null duration) is the same
                // defect: the old `!= null && <= 0` test published it.
                val sourceDurationMs = videoDurationMs(sourceFile)
                val unplayable = com.dan.timelapse.video.RenderOutput
                    .unplayableReason(sourceDurationMs, sourceFile.length())
                if (unplayable != null) {
                    Log.w("MainViewModel", "Refusing to save $unplayable video ${sourceFile.name}")
                    withContext(Dispatchers.Main) {
                        _toastMessage.value = "Not saved: this video $unplayable."
                    }
                    return@launch
                }

                val contentResolver = getApplication<Application>().contentResolver
                
                // Generate unique filename to avoid overwriting
                val uniqueFileName = getUniqueFileName(contentResolver, baseName, "mp4")
                
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, uniqueFileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/TimeLapse")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }

                val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val fileUri = contentResolver.insert(collection, values)

                // FIX 4: Use try-finally to prevent orphan files on failure
                fileUri?.let { uri ->
                    var isSuccess = false
                    try {
                        val outputStream = contentResolver.openOutputStream(uri)
                            ?: throw java.io.IOException("MediaStore returned no output stream")
                        outputStream.use { out ->
                            sourceFile.inputStream().use { inputStream ->
                                inputStream.copyTo(out)
                            }
                        }

                        values.clear()
                        values.put(MediaStore.Video.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        isSuccess = true
                        // The MediaStore row is already live; scanning the cache copy again
                        // would import a duplicate video into the gallery.
                        withContext(Dispatchers.Main) { _toastMessage.value = "Video saved to Movies/TimeLapse" }
                    } catch (e: Exception) {
                        throw e
                    } finally {
                        if (!isSuccess) {
                            // ORPHAN PREVENTION: Delete the pending file entry so it doesn't permanently eat device storage
                            try {
                                contentResolver.delete(uri, null, null)
                            } catch (delEx: Exception) {
                                Log.e("MainViewModel", "Failed to cleanup orphan video file", delEx)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Save failed", e)
                withContext(Dispatchers.Main) { _toastMessage.value = "Save failed: ${e.message}" }
            }
        }
    }

    /**
     * Generates a unique filename by appending _01, _02, etc. if file already exists
     */
    private fun getUniqueFileName(contentResolver: android.content.ContentResolver, baseName: String, extension: String): String {
        var candidate = "$baseName.$extension"
        var counter = 0
        
        val collection = when (extension) {
            "mp4" -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            "jpg", "jpeg", "png", "dng", "tif", "tiff" ->
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> return candidate
        }
        
        while (true) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            val selectionArgs = arrayOf(candidate)
            
            val cursor = contentResolver.query(collection, projection, selection, selectionArgs, null)
            val exists = cursor?.count ?: 0
            cursor?.close()
            
            if (exists == 0) {
                return candidate
            }
            
            counter++
            candidate = "${baseName}_${String.format("%02d", counter)}.$extension"
        }
    }

    /** Container duration in ms, or null when the file cannot be probed. */
    private fun videoDurationMs(file: File): Long? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
        } catch (e: Exception) {
            Log.w("MainViewModel", "Could not read duration of ${file.name}", e)
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
    
    fun saveImageToGallery(bitmap: Bitmap, baseNameWithExt: String) {
        // Strip extension from baseName if present
        val baseName = baseNameWithExt.substringBeforeLast(".")
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val contentResolver = getApplication<Application>().contentResolver
                
                // Generate unique filename to avoid overwriting
                val uniqueFileName = getUniqueFileName(contentResolver, baseName, "jpg")
                
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, uniqueFileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TimeLapse")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }

                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val fileUri = contentResolver.insert(collection, values)

                // FIX 4: Use try-finally to prevent orphan files on failure
                fileUri?.let { uri ->
                    var isSuccess = false
                    try {
                        val outputStream = contentResolver.openOutputStream(uri)
                            ?: throw java.io.IOException("MediaStore returned no output stream")
                        outputStream.use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)
                        }

                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        isSuccess = true
                        _scanFileEvent.postValue(uri.toString())
                        withContext(Dispatchers.Main) { _toastMessage.value = "Image saved to Pictures/TimeLapse" }
                    } catch (e: Exception) {
                        throw e
                    } finally {
                        if (!isSuccess) {
                            // ORPHAN PREVENTION: Delete the pending file entry so it doesn't permanently eat device storage
                            try {
                                contentResolver.delete(uri, null, null)
                            } catch (delEx: Exception) {
                                Log.e("MainViewModel", "Failed to cleanup orphan image file", delEx)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Image save failed", e)
                withContext(Dispatchers.Main) { _toastMessage.value = "Save failed: ${e.message}" }
            }
        }
    }

    fun saveFileToGalleryAsImage(sourceFile: File, baseNameWithExt: String) {
        val baseName = baseNameWithExt.substringBeforeLast(".")
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!sourceFile.exists()) return@launch
                
                val contentResolver = getApplication<Application>().contentResolver
                // Preserve the source format: a PNG from a 16-bit TIFF/PNG sequence must
                // not be registered as JPEG, or the extra precision is thrown away and
                // some viewers refuse it.
                val extension = sourceFile.extension.lowercase().ifBlank { "jpg" }
                val mimeType = ImageFormatRules.mimeForExtension(extension)
                val uniqueFileName = getUniqueFileName(contentResolver, baseName, extension)
                
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, uniqueFileName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TimeLapse")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }

                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val fileUri = contentResolver.insert(collection, values)

                // FIX 4: Use try-finally to prevent orphan files on failure
                fileUri?.let { uri ->
                    var isSuccess = false
                    try {
                        val outputStream = contentResolver.openOutputStream(uri)
                            ?: throw java.io.IOException("MediaStore returned no output stream")
                        outputStream.use { out ->
                            sourceFile.inputStream().use { inputStream ->
                                inputStream.copyTo(out)
                            }
                        }

                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        isSuccess = true
                        _scanFileEvent.postValue(uri.toString())
                        withContext(Dispatchers.Main) { _toastMessage.value = "Image saved to Pictures/TimeLapse" }
                    } catch (e: Exception) {
                        throw e
                    } finally {
                        if (!isSuccess) {
                            // ORPHAN PREVENTION: Delete the pending file entry so it doesn't permanently eat device storage
                            try {
                                contentResolver.delete(uri, null, null)
                            } catch (delEx: Exception) {
                                Log.e("MainViewModel", "Failed to cleanup orphan image file", delEx)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Image save failed", e)
                withContext(Dispatchers.Main) { _toastMessage.value = "Save failed: ${e.message}" }
            }
        }
    }

    fun setFirstFrameMask(mask: Mat) {
        val hash = maskContentHash(mask)
        _firstFrameMask.value = mask
        if (hash != lastFirstFrameMaskHash) {
            lastFirstFrameMaskHash = hash
            invalidateRender()
        }
    }

    /** Content hash of the current stabilization mask, or 0 when absent/empty. */
    fun firstFrameMaskHash(): Int = maskContentHash(_firstFrameMask.value)

    /**
     * Pixel-content key for the mask. [Mat.hashCode] is object identity, so a
     * mask re-saved by the editor hashed differently even when unchanged and
     * an in-place edit hashed the same.
     */
    private fun maskContentHash(mask: Mat?): Int {
        if (mask == null || mask.empty()) return 0
        if (mask.depth() != org.opencv.core.CvType.CV_8U || !mask.isContinuous()) {
            return mask.hashCode()
        }
        val count = mask.total() * mask.channels()
        if (count <= 0L || count > Int.MAX_VALUE) return mask.hashCode()
        val bytes = ByteArray(count.toInt())
        mask.get(0, 0, bytes)
        return java.util.Arrays.hashCode(bytes)
    }

    fun setTrimFrames(start: Int, end: Int) {
        val uri = framesInput.value?.videoUri
        _trimRange.value = Pair(start.toFloat(), end.toFloat())
        _trimStart.value = (start - 1).coerceAtLeast(0)
        _trimEnd.value = (end - 1).coerceAtLeast(0)
        invalidateRender()
        
        // Persist per-URI so trim survives app restart
        if (uri != null) {
            val prefs = getApplication<Application>().getSharedPreferences("TimeLapsePrefs", Context.MODE_PRIVATE)
            prefs.edit().putInt("trim_start_${uri.hashCode()}", start)
                .putInt("trim_end_${uri.hashCode()}", end).apply()
        }
    }

    fun setTrimRange(start: Float, end: Float) {
        _trimRange.value = Pair(start, end)
        
        // Sync trimStartMs/trimEndMs based on framesInput fps
        val fps = framesInput.value?.fps ?: 30
        val startMs = ((start - 1) * 1000.0 / fps).toLong()
        val endMs = (end * 1000.0 / fps).toLong()
        _trimStartMs.value = startMs
        _trimEndMs.value = endMs
        
        // Sync 0-based frame-index trim bounds
        _trimStart.value = (start.toInt() - 1).coerceAtLeast(0)
        _trimEnd.value = (end.toInt() - 1).coerceAtLeast(0)
        
        // Invalidate render to force fresh processing with new trim
        invalidateRender()

        // CONSTRAINT 2 & 4: Store trim values according to type (Frames for Image, Percentage for Video)
        val input = framesInput.value
        val prefs = getApplication<Application>().getSharedPreferences("TimeLapsePrefs", Context.MODE_PRIVATE)
        
        if (input is ImagesFramesInput) {
            // CONSTRAINT 2: For images, store raw frame indices (1-based)
            prefs.edit().apply {
                putFloat("trim_start_frame_index", start)
                putFloat("trim_end_frame_index", end)
                putLong("trim_start_ms", startMs)
                putLong("trim_end_ms", endMs)
                apply()
            }
        } else {
            // For video, store percentage (as before)
            prefs.edit().apply {
                putFloat("trim_start", start)
                putFloat("trim_end", end)
                putLong("trim_start_ms", startMs)
                putLong("trim_end_ms", endMs)
                remove("trim_start_frame_index")
                remove("trim_end_frame_index")
                apply()
            }
        }
    }
    
    fun saveCurrentRenderFrame(bitmap: Bitmap, baseName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "TimeLapse/Photos")
            if (!folder.exists()) folder.mkdirs()
            
            val file = getUniqueFile(folder, baseName, "jpg")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)
            }
            _scanFileEvent.postValue(file.absolutePath)
        }
    }

    fun requestPreviewFrame(frame: Int) {
        scrubJob?.cancel()
        scrubJob = viewModelScope.launch {
            delay(scrubDelay)
            _frameToPreview.value = frame
        }
    }

    fun seekBy(frames: Int) {
        val current = _frameToPreview.value ?: 0
        val total = _framesInput.value?.size ?: 100
        val next = (current + frames).coerceIn(0, total - 1)
        _frameToPreview.value = next
    }

    fun setOrientation(orientation: Int) { _orientation.value = orientation }
    fun setCropRatio(ratio: CropRatio) { 
        _cropRatio.value = ratio
        // Update TransformState with new aspect ratio
        val (num, den) = when (ratio) {
            CropRatio.SOURCE -> Pair(0, 0)
            CropRatio.RATIO_1_1 -> Pair(1, 1)
            CropRatio.RATIO_4_3 -> Pair(4, 3)
            CropRatio.RATIO_3_4 -> Pair(3, 4)
            CropRatio.RATIO_16_9 -> Pair(16, 9)
            CropRatio.RATIO_9_16 -> Pair(9, 16)
            CropRatio.RATIO_4_5 -> Pair(4, 5)
            CropRatio.RATIO_5_4 -> Pair(5, 4)
            CropRatio.RATIO_21_9 -> Pair(21, 9)
            CropRatio.RATIO_9_21 -> Pair(9, 21)
        }
        _transformState.value = _transformState.value?.copy(
            aspectNumerator = num,
            aspectDenominator = den
        )
        // Guardrail: Invalidate render when ratio changes
        invalidateRender()
    }
    fun rotate() { 
        val newRotation = ((_rotation.value ?: 0) + 90) % 360
        _rotation.value = newRotation
        // Update TransformState with new rotation
        _transformState.value = _transformState.value?.copy(rotation = newRotation)
        // Guardrail: Invalidate render when rotation changes
        invalidateRender()
    }

    private var currentRatioIndex = 0

    fun cycleAspectRatio() {
        currentRatioIndex = (currentRatioIndex + 1) % CropRatio.values().size
        setCropRatio(CropRatio.values()[currentRatioIndex])
    }
    
    fun setStabilization(enabled: Boolean) {
        _isStabilized.value = enabled
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationTarget(target: StabilizationTrackTarget) {
        if (_stabilizationTarget.value == target) return
        _stabilizationTarget.value = target
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationInvertMask(enabled: Boolean) {
        if (_stabilizationInvertMask.value == enabled) return
        _stabilizationInvertMask.value = enabled
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setAlignToFirstFrame(align: Boolean) {
        _alignToFirstFrame.value = align
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationReference(reference: StabilizationReferenceFrame) {
        if (_stabilizationReference.value == reference) return
        _stabilizationReference.value = reference
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationRoll(enabled: Boolean) {
        if (_stabilizationRoll.value == enabled) return
        _stabilizationRoll.value = enabled
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationSmoothingMs(ms: Int) {
        val safe = ms.coerceIn(
            STABILIZATION_SMOOTHING_MIN_MS,
            STABILIZATION_SMOOTHING_MAX_MS
        )
        if (_stabilizationSmoothingMs.value == safe) return
        _stabilizationSmoothingMs.value = safe
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationZoom(zoom: Float) {
        // Maximum auto-crop: 1.05 (5%) .. 1.25 (25%); default 10%.
        _stabilizationZoom.value = zoom.coerceIn(1.0f, MAX_AUTO_CROP_ZOOM.toFloat())
        clearStabilizationStatus()
        invalidateRender()
    }

    /** @param percent 5..25 in 5% steps for Crop to fill. */
    fun setStabilizationCropPercent(percent: Int) {
        val safe = percent.coerceIn(5, 25)
        _stabilizationZoom.value = 1.0f + safe / 100.0f
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationCanvasMode(mode: StabilizationCanvasMode) {
        if (_stabilizationCanvasMode.value == mode) return
        _stabilizationCanvasMode.value = mode
        clearStabilizationStatus()
        invalidateRender()
    }

    fun setStabilizationCropOverflow(overflow: StabilizationCropOverflow) {
        if (_stabilizationCropOverflow.value == overflow) return
        _stabilizationCropOverflow.value = overflow
        clearStabilizationStatus()
        invalidateRender()
    }

    fun updateStabilizationStatus(text: String) {
        _stabilizationStatus.postValue(text)
    }

    private fun clearStabilizationStatus() {
        if (_stabilizationStatus.value?.isNotEmpty() == true) {
            _stabilizationStatus.value = ""
        }
    }

    fun setPreviewTransform(scale: Float, tx: Float, ty: Float) {
        _previewTransform.value = PreviewTransformState(scale, tx, ty)
    }

    fun setZoom(scale: Float, tx: Float, ty: Float) {
        _zoomFactor.value = scale
        _translationX.value = tx
        _translationY.value = ty
        // Also update _previewTransform so zoom state persists across tab switches
        _previewTransform.value = PreviewTransformState(scale, tx, ty)
    }

    fun setVisualEffect(ordinal: Int) {
        val effect = Effect.entries.getOrElse(ordinal) { Effect.NONE }
        
        // THE FIX: Stop UI re-binds from overwriting user adjustments
        if (_visualEffect.value == effect) return 
        
        _visualEffect.value = effect
        invalidateRender()
        
        // THE FIX: Endless must be turned off by default when switching effects
        _isEndless.value = false
        
        // Cancel any active processing immediately to prevent encoder buffer deadlock
        if (isProcessing.value == true) {
            cancelProcessing()
        }

        // Calculate the default frame window
        val startFrame = _trimRange.value?.first ?: 1f
        val endFrame = _trimRange.value?.second ?: 300f
        val totalSelectedFrames = (endFrame - startFrame + 1).toInt()

        // Default is half the selected chunk, maxed at 30, with a floor of 2
        val halfChunk = (totalSelectedFrames / 2).coerceIn(2, 30)

        // Apply specific effect defaults
        val newDefault = when (effect) {
            Effect.MOTION_EXTRACTION -> 3
            else -> halfChunk
        }

        setFrameBlending(newDefault)
    }

    fun setEndless(endless: Boolean) { 
        _isEndless.value = endless
        invalidateRender()
    }
    fun setMotionSampling(value: Int) { 
        _motionSampling.value = value
        triggerPreviewRefresh()
    }
    fun setFrameBlending(value: Int) {
        val maxFrames = framesInput.value?.size ?: 30
        // Force the value to stay within logical bounds (minimum 2 to match slider, maximum = total frames)
        val safeValue = value.coerceIn(2, maxFrames.coerceAtLeast(2))
        _frameBlending.value = safeValue
        invalidateRender()
        triggerPreviewRefresh()
    }

    fun setBlendBias(value: Int) {
        val safeValue = value.coerceIn(0, 100)
        if (_blendBias.value == safeValue) return
        _blendBias.value = safeValue
        invalidateRender()
        triggerPreviewRefresh()
    }

    /** Super Resolution output-scale CEILING (1..4). The scale policy may go lower. */
    fun setMfsrMaxScale(value: Float) {
        // Snap to the slider's integer steps: Material's Slider throws if it is
        // handed a value that is not valueFrom + n*stepSize, and this can also be
        // seeded from a stored session.
        val safe = value.coerceIn(1f, 4f).roundToInt().toFloat()
        if (_mfsrMaxScale.value == safe) return
        _mfsrMaxScale.value = safe
        invalidateRender()
    }

    fun setStarSkyBrightness(value: Int) {
        val safe = value.coerceIn(0, 100)
        if (_starSkyBrightness.value == safe) return
        _starSkyBrightness.value = safe
        invalidateRender()
    }

    fun setCleanGhostReject(enabled: Boolean) {
        if (_cleanGhostReject.value == enabled) return
        _cleanGhostReject.value = enabled
        invalidateRender()
    }

    fun setCleanMatchBrightness(enabled: Boolean) {
        if (_cleanMatchBrightness.value == enabled) return
        _cleanMatchBrightness.value = enabled
        invalidateRender()
    }

    fun setCleanDetail(value: Int) {
        val safe = value.coerceIn(0, 100)
        if (_cleanDetail.value == safe) return
        _cleanDetail.value = safe
        invalidateRender()
    }

    fun setCleanChromaDenoise(enabled: Boolean) {
        if (_cleanChromaDenoise.value == enabled) return
        _cleanChromaDenoise.value = enabled
        invalidateRender()
    }

    fun setStarRepairHotPixels(enabled: Boolean) {
        if (_starRepairHotPixels.value == enabled) return
        _starRepairHotPixels.value = enabled
        invalidateRender()
    }

    fun setStarRemoveSkyglow(enabled: Boolean) {
        if (_starRemoveSkyglow.value == enabled) return
        _starRemoveSkyglow.value = enabled
        invalidateRender()
    }

    fun setStarDenoiseChroma(enabled: Boolean) {
        if (_starDenoiseChroma.value == enabled) return
        _starDenoiseChroma.value = enabled
        invalidateRender()
    }

    fun setMfsrDetailEnhance(enabled: Boolean) {
        if (_mfsrDetailEnhance.value == enabled) return
        _mfsrDetailEnhance.value = enabled
        invalidateRender()
    }

    fun setMotionExtractAbsolute(absolute: Boolean) {
        if (_motionExtractAbsolute.value == absolute) return
        _motionExtractAbsolute.value = absolute
        invalidateRender()
    }

    fun setMotionExtractGain(value: Int) {
        val safe = value.coerceIn(1, 4)
        if (_motionExtractGain.value == safe) return
        _motionExtractGain.value = safe
        invalidateRender()
    }

    fun setLightTrailsAlign(
        target: com.dan.timelapse.stabilization.LightTrailsAlignTarget
    ) {
        if (_lightTrailsAlign.value == target) return
        _lightTrailsAlign.value = target
        invalidateRender()
    }

    fun setHdrAlignBracket(enabled: Boolean) {
        if (_hdrAlignBracket.value == enabled) return
        _hdrAlignBracket.value = enabled
        invalidateRender()
    }

    fun setMotionExtractAlign(enabled: Boolean) {
        if (_motionExtractAlign.value == enabled) return
        _motionExtractAlign.value = enabled
        invalidateRender()
    }

    private fun triggerPreviewRefresh() {
        _triggerPreviewRefresh.value = (_triggerPreviewRefresh.value ?: 0) + 1
    }
    fun setSkipFrames(value: Int) {
        // Skip frames must be at least 1 to prevent divide by zero
        val safeValue = value.coerceAtLeast(1)
        _skipFrames.value = safeValue
        invalidateRender()
    }
    fun setSpeed(speed: Int) { _speed.value = speed }
    fun setPreviewFps(fps: Int) { _previewFps.value = fps }
    fun setFrameDuration(ms: Int) { _frameDuration.value = ms }

    /**
     * A one-shot override for non-interactive exports (e.g. batch video export).
     * Written on Main by the caller, consumed once by the Activity's render
     * observer. It never touches the LiveData that backs the Studio controls.
     */
    private var pendingRenderOverrides: RenderOverrides? = null

    fun triggerStudioProcess(
        suppressAutoSave: Boolean = false,
        overrides: RenderOverrides? = null
    ) {
        suppressAutoSaveOnce = suppressAutoSave
        pendingRenderOverrides = overrides
        _triggerStudioProcess.value = Unit
    }

    /** Returns and clears the override so a later Studio render cannot inherit it. */
    fun consumeRenderOverrides(): RenderOverrides? {
        val overrides = pendingRenderOverrides
        pendingRenderOverrides = null
        return overrides
    }

    fun consumeAutoSaveSuppression(): Boolean {
        val suppressed = suppressAutoSaveOnce
        suppressAutoSaveOnce = false
        return suppressed
    }

    fun setResolution(res: Int) {
        if (_resolution.value != res) {
            _resolution.value = res
            invalidateRender()
        }
    }

    fun setEncodingH265(h265: Boolean) {
        if (_encodingH265.value != h265) {
            _encodingH265.value = h265
            invalidateRender()
        }
    }

    fun setPreserveAudio(preserve: Boolean) {
        if (_preserveAudio.value != preserve) {
            _preserveAudio.value = preserve
            invalidateRender()
        }
    }

    fun setFileQuality(quality: Int) {
        if (_fileQuality.value != quality) {
            _fileQuality.value = quality
            invalidateRender()
        }
    }

    fun setOutputFps(fps: Int) { _outputFps.value = fps }
    fun setZoomToFill(zoom: Boolean) { 
        _isZoomToFill.value = zoom
        // Invalidate render cache so user knows a new render is needed
        invalidateRender()
    }

    fun resetTransform() {
        _rotation.value = 0
        _cropRatio.value = CropRatio.SOURCE
        _transformState.value = TransformState()
        invalidateRender()
    }

    fun setProcessedVideo(uri: Uri?) {
        _processedVideoUri.value = uri
        if (uri != null) {
            _isSaveReady.value = true
            // A video is only saveable as-is when it matches the current settings.
            _isRenderValid.value = renderIsCurrent()
        }
    }

    // Pending partial render (cancelled but had frames) - kept in cache for UI playback only
    private var _pendingPartialRenderPath: String? = null
    var pendingPartialRenderPath: String? = null
        private set

    fun setPendingPartialRender(path: String) {
        _pendingPartialRenderPath = path
        pendingPartialRenderPath = path
    }

    fun clearPendingPartialRender() {
        _pendingPartialRenderPath?.let { path ->
            try { java.io.File(path).delete() } catch (e: Exception) { /* ignore */ }
        }
        _pendingPartialRenderPath = null
        pendingPartialRenderPath = null
    }

    fun checkHardwareSupport(context: Context) {
        _isH265Supported.value = HardwareUtils.isHEVCHardwareSupported(context)
    }

    private val PREFS_NAME = "TimeLapsePrefs"
    private val KEY_RESTORE_FAILURES = "restore_failures"
    private val MAX_RESTORE_FAILURES = 3
    private val SESSION_STATE_KEY = "session_state_json"

    init {
        try {
            val prefs = getApplication<Application>()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val restored = ImageOutputFormat.fromPref(
                prefs.getString("image_output_format", null)
            )
            // Constructible from both threads (tests create it off-main). LiveData
            // setValue throws there; postValue keeps the restore working either way.
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                _imageOutputFormat.value = restored
            } else {
                _imageOutputFormat.postValue(restored)
            }
        } catch (e: Exception) {
            Log.w("MainViewModel", "Could not restore image output format", e)
        }
    }

    fun setImageOutputFormat(format: ImageOutputFormat) {
        _imageOutputFormat.value = format
        val isRaw = (framesInput.value as? ImagesFramesInput)?.hasRawFrames == true
        getApplication<Application>()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(ImageFormatRules.preferenceKey(isRaw), format.prefKey)
            // Keep the pre-3.1 key in sync so a downgrade still sees a sane value.
            .putString("image_output_format", format.prefKey)
            .apply()
    }

    private fun restoreImageOutputFormatFor(sourceIsRaw: Boolean) {
        try {
            val prefs = getApplication<Application>()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stored = prefs.getString(ImageFormatRules.preferenceKey(sourceIsRaw), null)
                ?: prefs.getString("image_output_format", null)
            _imageOutputFormat.value = ImageOutputFormat.fromPref(stored)
        } catch (e: Exception) {
            Log.w("MainViewModel", "Could not restore per-source image format", e)
        }
    }

    /** The effective format after AUTO is resolved against the loaded source. */
    fun resolvedImageOutputFormat(): ImageOutputFormat {
        val input = framesInput.value
        val isRaw = (input as? ImagesFramesInput)?.hasRawFrames == true
        val isHighBit = input?.isHighBitDepth == true
        val effect = _visualEffect.value ?: Effect.NONE
        val highBitTrail = isHighBit &&
            (effect == Effect.ENDLESS_LIGHTEST_PIXELS ||
                (effect == Effect.LIGHTEST_PIXELS && _isEndless.value == true))
        val starStack = effect == Effect.STAR_STACK
        return ImageFormatRules.resolve(
            _imageOutputFormat.value ?: ImageOutputFormat.AUTO,
            isRaw,
            isHighBit,
            preferTiffForHighBitTrail = highBitTrail,
            preferTiffForStarStack = starStack
        )
    }

    /**
     * Re-encode the current still into [format] without re-rendering. Returns null
     * on success. Called from the Finish screen's Save-format menu.
     */
    fun convertProcessedImageTo(format: ImageOutputFormat): String? {
        val source = getProcessedImageFile() ?: return "no rendered image yet"
        if (ImageOutputFormat.fromExtension(source.extension) == format) {
            return null
        }
        val baseName = source.nameWithoutExtension
            .removeSuffix("_${ImageOutputFormat.DNG.prefKey}")
        val target = File(
            source.parentFile ?: getApplication<Application>().cacheDir,
            "${baseName}_${format.prefKey}.${format.extension}"
        )
        if (target.exists() && target.length() > 0L) {
            setProcessedImageUri(Uri.fromFile(target))
            return null
        }
        val error = ImageFormatConverter.convert(
            source, target, format,
            sourceRawPath = framesInput.value?.rawMetadataSource
        )
        if (error == null && target.exists() && target.length() > 0L) {
            setProcessedImageUri(Uri.fromFile(target))
            return null
        }
        return error ?: "conversion produced no file"
    }

    /**
     * Keys written by the pre-3.0 session format. They belong to the session, not to
     * the user's data, so they are removed together with [SESSION_STATE_KEY] — but
     * the per-URI trim memory (`trim_start_<hash>` / `trim_end_<hash>`) is NOT.
     */
    private val LEGACY_SESSION_KEYS = arrayOf(
        "last_effect", "last_sampling", "last_rotation", "trim_start", "trim_end",
        "is_zoom_to_fill", "last_source_type", "last_codec", "trim_start_ms",
        "trim_end_ms", "auto_save_after_render", "is_endless", "frame_blending",
        "speed", "resolution", "encoding_h265", "preserve_audio", "output_fps",
        "file_quality", "full_res_export", "zoom_scale", "pan_x", "pan_y",
        "trim_start_frame_index", "trim_end_frame_index", "last_media_uri",
        "blend_bias"
    )

    /**
     * Remove ONLY the persisted session.
     *
     * This used to be `prefs.edit().clear()`, which also destroyed the per-URI trim
     * memory and every unrelated key in the file. A stale or un-restorable session
     * (for example a folder whose child-document URI was stored instead of its tree
     * URI) must never cost the user anything but the session itself.
     */
    fun clearPersistedSession(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit().remove(SESSION_STATE_KEY)
            LEGACY_SESSION_KEYS.forEach { editor.remove(it) }
            editor.commit()
        } catch (e: Exception) {
            Log.e("TimeLapse", "Failed to clear persisted session", e)
        }
    }

    /**
     * Tolerant codec for the persisted session. `ignoreUnknownKeys` matters because a
     * schema change used to make decodeFromString throw, which fell back to the legacy
     * loader (returns null) and left the stale key in place forever.
     */
    private val sessionJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun saveSession(context: Context) {
        // The choke point for share sessions: a one-shot share grant is gone on the
        // next launch, so persisting it would clear the user's real session.
        if (isSharedMediaSession) {
            Log.i("TimeLapse", "Skipping session save: shared media is not persistable")
            return
        }
        try {
            val input = framesInput.value
            val trimStartFrameIndex = if (input is ImagesFramesInput) _trimRange.value?.first ?: 0f else 0f
            val trimEndFrameIndex = if (input is ImagesFramesInput) _trimRange.value?.second ?: 0f else 0f

            // Derive the persisted source type from the media that is ACTUALLY loaded,
            // not from _lastSourceType. That field is set before the picker opens, so
            // cancelling the picker left a session describing the wrong kind of media:
            // "type=IMAGES, uri=<video>" restored a video through the image loader, which
            // neither threw nor showed a preview, so the broken session was never cleared.
            val sourceType = when (input) {
                is VideoFramesInput -> SourceType.VIDEO
                is ImagesFramesInput -> if (input.isFolder) SourceType.FOLDER else SourceType.IMAGES
                else -> _lastSourceType.value ?: SourceType.VIDEO
            }

            val state = SessionState(
                // For a folder this is the TREE uri (the only persistable grant), not
                // the first child image — see ImagesFramesInput.persistableUri.
                lastMediaUri = input?.persistableUri?.toString(),
                lastMediaUris = (input as? ImagesFramesInput)?.childUris?.map { it.toString() }
                    ?: emptyList(),
                lastEffect = _visualEffect.value?.ordinal ?: 0,
                lastSampling = _motionSampling.value ?: 10,
                lastRotation = _rotation.value ?: 0,
                trimStart = _trimRange.value?.first ?: 0f,
                trimEnd = _trimRange.value?.second ?: 100f,
                isZoomToFill = _isZoomToFill.value ?: false,
                lastSourceType = sourceType.name,
                lastCodec = _lastCodec.value?.fourCC ?: Codec.H264.fourCC,
                trimStartMs = _trimStartMs.value ?: 0L,
                trimEndMs = _trimEndMs.value ?: 0L,
                // Default OFF: the field initializer, the prefs loader and the legacy
                // loader all agree, so a fresh install never auto-saves a trial render.
                autoSaveAfterRender = _autoSaveAfterRender.value ?: false,
                isEndless = _isEndless.value ?: false,
                frameBlending = _frameBlending.value ?: 10,
                speed = _speed.value ?: 1,
                resolution = _resolution.value ?: Settings.RES_1080P,
                encodingH265 = _encodingH265.value ?: false,
                preserveAudio = _preserveAudio.value ?: false,
                zoomScale = _previewTransform.value?.scale ?: 1.0f,
                panX = _previewTransform.value?.translateX ?: 0.0f,
                panY = _previewTransform.value?.translateY ?: 0.0f,
                trimStartFrameIndex = trimStartFrameIndex,
                trimEndFrameIndex = trimEndFrameIndex,
                outputFps = _outputFps.value ?: 30,
                fileQuality = _fileQuality.value ?: 90,
                fullResExport = isFullResExportEnabled.value ?: false,
                blendBias = _blendBias.value ?: 50,
                mfsrMaxScale = _mfsrMaxScale.value ?: 4f,
                starSkyBrightness = _starSkyBrightness.value
                    ?: com.dan.timelapse.deepsky.StarStackMath.DEFAULT_SKY_SLIDER,
                isStabilized = _isStabilized.value ?: false,
                alignToFirstFrame = _alignToFirstFrame.value ?: false,
                stabilizationSmoothingMs = _stabilizationSmoothingMs.value
                    ?: STABILIZATION_SMOOTHING_DEFAULT_MS,
                stabilizationZoom = _stabilizationZoom.value ?: DEFAULT_CROP_ZOOM,
                stabilizationTarget = (_stabilizationTarget.value
                    ?: StabilizationTrackTarget.AUTO).name,
                stabilizationInvertMask = _stabilizationInvertMask.value ?: false,
                stabilizationReference = (_stabilizationReference.value
                    ?: StabilizationReferenceFrame.FIRST).name,
                stabilizationRoll = _stabilizationRoll.value ?: true,
                stabilizationCanvasMode = (_stabilizationCanvasMode.value
                    ?: StabilizationCanvasMode.CROP_TO_FILL).name,
                stabilizationCropOverflow = (_stabilizationCropOverflow.value
                    ?: StabilizationCropOverflow.EXPAND_CANVAS).name,
                cleanGhostReject = _cleanGhostReject.value ?: true,
                cleanMatchBrightness = _cleanMatchBrightness.value ?: true,
                cleanDetail = _cleanDetail.value ?: 50,
                cleanChromaDenoise = _cleanChromaDenoise.value ?: true,
                starRepairHotPixels = _starRepairHotPixels.value ?: true,
                starRemoveSkyglow = _starRemoveSkyglow.value ?: true,
                starDenoiseChroma = _starDenoiseChroma.value ?: true,
                mfsrDetailEnhance = _mfsrDetailEnhance.value ?: true,
                motionExtractAbsolute = _motionExtractAbsolute.value ?: false,
                motionExtractGain = _motionExtractGain.value ?: 1,
                lightTrailsAlign = (_lightTrailsAlign.value
                    ?: com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF).name,
                hdrAlignBracket = _hdrAlignBracket.value ?: true,
                motionExtractAlign = _motionExtractAlign.value ?: true
            )

            val json = sessionJson.encodeToString(state)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // commit(), not apply(): the session must survive an immediate force-stop
            // after the media load that wrote it. This is a tiny JSON write.
            prefs.edit().putString(SESSION_STATE_KEY, json).commit()
        } catch (e: SecurityException) {
            Log.w("TimeLapse", "Lost URI permission. Cannot persist session.", e)
            // Clear saved session to prevent crash-loop on next boot
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().remove(SESSION_STATE_KEY).apply()
            } catch (clearEx: Exception) {
                // Ignore
            }
        } catch (e: Exception) {
            Log.e("TimeLapse", "Failed to save session", e)
        }
    }

    /**
     * A restored session is not always recoverable (a dead cloud video can still
     * construct a 100-frame clip; a corrupt file can keep failing). After a few
     * consecutive failures the session is cleared instead of being kept forever.
     */
    fun noteRestoreSuccess(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_RESTORE_FAILURES).apply()
    }

    /** @return true when the session has now failed to restore [MAX_RESTORE_FAILURES] times in a row. */
    fun noteRestoreFailure(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val count = prefs.getInt(KEY_RESTORE_FAILURES, 0) + 1
        prefs.edit().putInt(KEY_RESTORE_FAILURES, count).apply()
        return count >= MAX_RESTORE_FAILURES
    }

    /** True when a persisted session exists, so "Load last session" can be enabled honestly. */
    fun hasSavedSession(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.contains(SESSION_STATE_KEY) || prefs.contains("last_media_uri")
    }

    fun loadLastSession(context: Context): Pair<Uri?, String?> {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = prefs.getString(SESSION_STATE_KEY, null)
            var uri: Uri?

            if (json != null) {
                try {
                    val state = sessionJson.decodeFromString<SessionState>(json)
                    // Use setValue since loadLastSession is always called from main thread
                    val restored = Effect.values().getOrElse(state.lastEffect) { Effect.NONE }
                    // A session written by an older build can carry an effect that is no
                    // longer offered (Difference has no filter). Falling back here keeps
                    // the picker field and the renderer in agreement.
                    _visualEffect.value =
                        if (Effect.UI_ORDER.contains(restored)) restored else Effect.LIGHTEST_PIXELS
                    _motionSampling.value = state.lastSampling
                    _rotation.value = state.lastRotation
                    _trimRange.value = Pair(state.trimStart, state.trimEnd)
                    _isZoomToFill.value = state.isZoomToFill
                    _lastSourceType.value = try {
                        SourceType.valueOf(state.lastSourceType)
                    } catch (e: Exception) {
                        SourceType.VIDEO
                    }
                    _lastCodec.value = Codec.values().find { it.fourCC == state.lastCodec } ?: Codec.H264
                    _trimStartMs.value = state.trimStartMs
                    _trimEndMs.value = state.trimEndMs
                    _autoSaveAfterRender.value = state.autoSaveAfterRender
                    // Endless is a user setting the session exists to remember; it was
                    // stored but hard-reset to false on every restore.
                    _isEndless.value = state.isEndless && _visualEffect.value?.supportsEndless == true
                    _frameBlending.value = state.frameBlending
                    _cleanGhostReject.value = state.cleanGhostReject
                    _cleanMatchBrightness.value = state.cleanMatchBrightness
                    _cleanDetail.value = state.cleanDetail.coerceIn(0, 100)
                    _cleanChromaDenoise.value = state.cleanChromaDenoise
                    _starRepairHotPixels.value = state.starRepairHotPixels
                    _starRemoveSkyglow.value = state.starRemoveSkyglow
                    _starDenoiseChroma.value = state.starDenoiseChroma
                    _mfsrDetailEnhance.value = state.mfsrDetailEnhance
                    _motionExtractAbsolute.value = state.motionExtractAbsolute
                    _motionExtractGain.value = state.motionExtractGain.coerceIn(1, 4)
                    _lightTrailsAlign.value = runCatching {
                        com.dan.timelapse.stabilization.LightTrailsAlignTarget.valueOf(
                            state.lightTrailsAlign
                        )
                    }.getOrDefault(com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF)
                    _hdrAlignBracket.value = state.hdrAlignBracket
                    _motionExtractAlign.value = state.motionExtractAlign
                    _speed.value = state.speed
                    _resolution.value = state.resolution
                    _encodingH265.value = state.encodingH265
                    _preserveAudio.value = state.preserveAudio
                    _outputFps.value = state.outputFps
                    _fileQuality.value = state.fileQuality
                    isFullResExportEnabled.value = state.fullResExport
                    _blendBias.value = state.blendBias
                    _mfsrMaxScale.value = state.mfsrMaxScale.coerceIn(1f, 4f)
                    _starSkyBrightness.value = state.starSkyBrightness.coerceIn(0, 100)
                    _isStabilized.value = state.isStabilized
                    _alignToFirstFrame.value = state.alignToFirstFrame
                    _stabilizationSmoothingMs.value = state.stabilizationSmoothingMs.coerceIn(
                        STABILIZATION_SMOOTHING_MIN_MS,
                        STABILIZATION_SMOOTHING_MAX_MS
                    )
                    _stabilizationZoom.value =
                        state.stabilizationZoom.coerceIn(1.0f, MAX_AUTO_CROP_ZOOM.toFloat())
                    _stabilizationTarget.value = runCatching {
                        StabilizationTrackTarget.valueOf(state.stabilizationTarget)
                    }.getOrDefault(StabilizationTrackTarget.AUTO)
                    _stabilizationInvertMask.value = state.stabilizationInvertMask
                    _stabilizationReference.value = runCatching {
                        StabilizationReferenceFrame.valueOf(state.stabilizationReference)
                    }.getOrDefault(StabilizationReferenceFrame.FIRST)
                    _stabilizationRoll.value = state.stabilizationRoll
                    _stabilizationCanvasMode.value = runCatching {
                        StabilizationCanvasMode.valueOf(state.stabilizationCanvasMode)
                    }.getOrDefault(StabilizationCanvasMode.CROP_TO_FILL)
                    _stabilizationCropOverflow.value = runCatching {
                        StabilizationCropOverflow.valueOf(state.stabilizationCropOverflow)
                    }.getOrDefault(StabilizationCropOverflow.EXPAND_CANVAS)
                    clearStabilizationStatus()
                    _previewTransform.value = PreviewTransformState(state.zoomScale, state.panX, state.panY)
                    // Sync trim ms and frame-index values for audio muxing
                    setTrimRange(state.trimStart, state.trimEnd)
                    uri = state.lastMediaUri?.let { Uri.parse(it) }
                    _lastMediaUris.value = state.lastMediaUris.mapNotNull {
                        try { Uri.parse(it) } catch (e: Exception) { null }
                    }
                    // NOTE: the "does this still exist" gate lives in MainActivity
                    // (isUriAccessible), which understands persisted TREE grants. A second
                    // DocumentFile/checkUriPermission check here rejected every document
                    // that lives inside a granted tree (DocumentFile.fromSingleUri(tree
                    // child) is false and checkUriPermission does not see tree descendants),
                    // which cleared perfectly valid sessions. The per-source loaders clear
                    // the session if the file really is gone.
                } catch (e: Exception) {
                    // Fallback to old method if JSON parsing fails
                    return loadLastSessionLegacy(context)
                }
            } else {
                // Fallback to old method if no JSON found
                return loadLastSessionLegacy(context)
            }

            return Pair(uri, null)
        } catch (e: SecurityException) {
            Log.w("TimeLapse", "Lost URI permission. Cannot load session.", e)
            // Clear saved session to prevent crash-loop
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().remove(SESSION_STATE_KEY).apply()
            } catch (clearEx: Exception) {
                // Ignore
            }
            return Pair(null, null)
        } catch (e: Exception) {
            Log.e("TimeLapse", "Failed to load session", e)
            return Pair(null, null)
        }
    }
    
    private fun loadLastSessionLegacy(context: Context): Pair<Uri?, String?> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // The legacy format has no multi-select list.
        _lastMediaUris.value = emptyList()
        
        // Load effect by ordinal directly (works for both regular and ENDLESS variants)
        val savedOrdinal = prefs.getInt("last_effect", 0)
        _visualEffect.value = Effect.values().getOrElse(savedOrdinal) { Effect.NONE }
        
        _motionSampling.value = prefs.getInt("last_sampling", 10)
        _rotation.value = prefs.getInt("last_rotation", 0)
        
        val trimStart = prefs.getFloat("trim_start", 0f)
        val trimEnd = prefs.getFloat("trim_end", 100f)
        _trimRange.value = Pair(trimStart, trimEnd)
        _isZoomToFill.value = prefs.getBoolean("is_zoom_to_fill", false)
        
        // Load new persistence fields
        _lastSourceType.value = try {
            SourceType.valueOf(prefs.getString("last_source_type", SourceType.VIDEO.name) ?: SourceType.VIDEO.name)
        } catch (e: Exception) {
            SourceType.VIDEO
        }
        _lastCodec.value = Codec.values().find { it.fourCC == prefs.getString("last_codec", "h264") } ?: Codec.H264
        _trimStartMs.value = prefs.getLong("trim_start_ms", 0L)
        _trimEndMs.value = prefs.getLong("trim_end_ms", 0L)
        // Requirement C3: never save unless the user asks. Keep the default in sync with
        // the field initializer; an absent key used to flip the switch ON at startup.
        _autoSaveAfterRender.value = prefs.getBoolean("auto_save_after_render", false)
        _isEndless.value = prefs.getBoolean("is_endless", false)
        _frameBlending.value = prefs.getInt("frame_blending", 10)
        _speed.value = prefs.getInt("speed", 1)
        _resolution.value = prefs.getInt("resolution", Settings.RES_1080P)
        _encodingH265.value = prefs.getBoolean("encoding_h265", false)
        _preserveAudio.value = prefs.getBoolean("preserve_audio", true)
        _outputFps.value = prefs.getInt("output_fps", 30)
        _fileQuality.value = prefs.getInt("file_quality", 50)
        _blendBias.value = prefs.getInt("blend_bias", 50)
        isFullResExportEnabled.value = prefs.getBoolean("full_res_export", false)
        _imageOutputFormat.value = ImageOutputFormat.fromPref(
            prefs.getString("image_output_format", null)
        )
        
        // Load zoom/pan
        val zoomScale = prefs.getFloat("zoom_scale", 1.0f)
        val panX = prefs.getFloat("pan_x", 0.0f)
        val panY = prefs.getFloat("pan_y", 0.0f)
        _previewTransform.value = PreviewTransformState(zoomScale, panX, panY)

        // Sync trim ms and frame-index values for audio muxing
        setTrimRange(trimStart, trimEnd)

        val uriString = prefs.getString("last_media_uri", null)
        val uri = uriString?.let { Uri.parse(it) }

        // No existence gate here: the JSON path documents why. `DocumentFile.fromSingleUri`
        // is always false for a document inside a granted TREE, and `checkUriPermission`
        // does not see tree descendants, so this legacy gate cleared valid folder
        // sessions. `MainActivity.isUriAccessible` is the ONE gate; the per-source
        // loaders clear the session when a file is genuinely gone.

        return Pair(uri, null)
    }

    fun fillFullMask() {
        val currentMask = _firstFrameMask.value ?: return
        // Set the entire Mat to white (255) to disable masking for the whole frame
        org.opencv.imgproc.Imgproc.rectangle(
            currentMask, 
            org.opencv.core.Point(0.0, 0.0), 
            org.opencv.core.Point(currentMask.cols().toDouble(), currentMask.rows().toDouble()), 
            org.opencv.core.Scalar(255.0), 
            -1
        )
        setFirstFrameMask(currentMask)
    }

    @Volatile
    var isUserPaused = false

    fun togglePlayback() {
        val newPlaying = !(isPlaying.value ?: false)
        isPlaying.value = newPlaying
        isUserPaused = !newPlaying
    }

    fun pausePlayback() {
        isPlaying.value = false
        isUserPaused = true
    }

    fun updateDimensions(width: Int, height: Int) {
        // STRICT BLOCK: Never allow the UI to set dimensions to 0x0
        if (width <= 0 || height <= 0) return 
        
        framesInput.value?.let {
            it.width = width
            it.height = height
        }
    }

    fun clearSession() {
        try {
            clearPersistedSession(getApplication())
            _trimRange.value = Pair(1f, 100f)
            _lastSourceType.value = SourceType.VIDEO
            _lastMediaUris.value = emptyList()
            _framesInput.value = null
            _processedVideoUri.value = null
        } catch (e: Exception) {
            Log.e("TimeLapse", "Failed to clear session", e)
        }
    }

    override fun onCleared() {
        _framesInput.value?.release()
        _firstFrame.value?.release()
        _firstFrameMask.value?.release()
        super.onCleared()
    }
}