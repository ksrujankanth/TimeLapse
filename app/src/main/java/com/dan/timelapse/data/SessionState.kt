package com.dan.timelapse.data

import kotlinx.serialization.Serializable

@Serializable
data class SessionState(
    val lastMediaUri: String?,
    /**
     * Every selected image of a multi-select sequence. `lastMediaUri` can only hold
     * one, so without this a 50-photo selection reopened as one frame.
     * Empty for folders (the tree URI is re-listed) and for single picks.
     */
    val lastMediaUris: List<String> = emptyList(),
    val lastEffect: Int,
    val lastSampling: Int,
    val lastRotation: Int,
    val trimStart: Float,
    val trimEnd: Float,
    val isZoomToFill: Boolean,
    val lastSourceType: String,
    val lastCodec: String,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val autoSaveAfterRender: Boolean,
    val isEndless: Boolean,
    val frameBlending: Int,
    val speed: Int,
    val resolution: Int,
    val encodingH265: Boolean,
    val preserveAudio: Boolean = false,
    val zoomScale: Float,
    val panX: Float,
    val panY: Float,
    val trimStartFrameIndex: Float = 0f,  // For image sequence frame indices
    val trimEndFrameIndex: Float = 0f,    // For image sequence frame indices
    val outputFps: Int = 30,
    val fileQuality: Int = 50,
    val fullResExport: Boolean = false,
    val blendBias: Int = 50,
    /** Super Resolution output-scale ceiling (1..4). The scale policy may go lower. */
    val mfsrMaxScale: Float = 4f,
    /** Star Stack sky-brightness slider (0..100), see StarStackMath.skyTargetForSlider. */
    val starSkyBrightness: Int = 30,
    // Stabilization settings. Additive with defaults so a session written by an
    // older build still decodes (the JSON is read leniently). Unknown legacy keys
    // from the old frame-count smoothing / panorama fields are ignored.
    val isStabilized: Boolean = false,
    val alignToFirstFrame: Boolean = false,
    /** Smoothing sigma in output-playback milliseconds (150..1500). */
    val stabilizationSmoothingMs: Int = 500,
    /** Crop-to-fill maximum zoom (1.10 = 10% default, 1.25 = 25% cap). */
    val stabilizationZoom: Float = 1.10f,
    val stabilizationTarget: String = "AUTO",
    val stabilizationInvertMask: Boolean = false,
    val stabilizationReference: String = "FIRST",
    val stabilizationRoll: Boolean = true,
    val stabilizationCanvasMode: String = "CROP_TO_FILL",
    val stabilizationCropOverflow: String = "EXPAND_CANVAS",
    // Per-effect controls (defaults preserve tuned behavior).
    val cleanGhostReject: Boolean = true,
    val cleanMatchBrightness: Boolean = true,
    val cleanDetail: Int = 50,
    val cleanChromaDenoise: Boolean = true,
    val starRepairHotPixels: Boolean = true,
    val starRemoveSkyglow: Boolean = true,
    val starDenoiseChroma: Boolean = true,
    val mfsrDetailEnhance: Boolean = true,
    val motionExtractAbsolute: Boolean = false,
    val motionExtractGain: Int = 1,
    val lightTrailsAlign: String = "OFF",
    val hdrAlignBracket: Boolean = true,
    val motionExtractAlign: Boolean = true
)
