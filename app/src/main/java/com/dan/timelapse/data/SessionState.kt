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
    // Stabilization settings. Additive with defaults so a session written by an
    // older build still decodes (the JSON is read leniently); losing them made a
    // user who tuned smoothing to 150 find it back at 60 after every restart.
    val isStabilized: Boolean = false,
    val alignToFirstFrame: Boolean = false,
    val stabilizationSmoothing: Int = 60,
    val stabilizationZoom: Float = 1.05f
)
