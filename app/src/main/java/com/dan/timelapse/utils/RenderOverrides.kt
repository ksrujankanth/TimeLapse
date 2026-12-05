package com.dan.timelapse.utils

import com.dan.timelapse.Effect

/**
 * One-shot render parameters for a non-interactive export.
 *
 * The Studio tab's effect / trim / speed settings are LiveData owned by the
 * ViewModel. A batch export is a fixed operation: it must not READ those live
 * values (the output would depend on whatever the user last selected) and it
 * must not WRITE them (that silently destroys the user's setup and persists
 * the replacement to SharedPreferences).
 *
 * A nullable field means "use the user's current value"; a non-null field is
 * pinned for this render only. The Activity consumes the object once when it
 * handles [MainViewModel.triggerStudioProcess], so a normal Studio render is
 * completely unaffected.
 */
data class RenderOverrides(
    val effect: Effect? = null,
    /** 1-based frame index, the same unit as MainViewModel.trimRange.first. */
    val trimStart: Float? = null,
    /** 1-based frame index, the same unit as MainViewModel.trimRange.second. */
    val trimEnd: Float? = null,
    val endless: Boolean? = null,
    /** Input speed: keep one source frame in every N. */
    val inputSpeed: Int? = null
) {
    /** Overlay the pinned fields on the defaults the caller already built. */
    fun applyTo(params: OutputParams) {
        effect?.let { params.set(OutputParams.KEY_EFFECT, it.ordinal) }
        trimStart?.let { params.set(OutputParams.KEY_TRIM_START, it.toInt()) }
        trimEnd?.let { params.set(OutputParams.KEY_TRIM_END, it.toInt()) }
        endless?.let { params.set(OutputParams.KEY_ENDLESS, if (it) 1 else 0) }
        inputSpeed?.let { params.set(OutputParams.KEY_SPEED, it.coerceAtLeast(1)) }
    }

    companion object {
        /**
         * The video counterpart of BatchImageSequenceExporter: every source
         * frame, untouched, independent of the current Studio selection.
         */
        fun untouchedFullRange(frameCount: Int): RenderOverrides = RenderOverrides(
            effect = Effect.NONE,
            trimStart = 1f,
            trimEnd = frameCount.toFloat(),
            endless = false,
            inputSpeed = 1
        )
    }
}
