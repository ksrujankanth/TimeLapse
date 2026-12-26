package com.dan.timelapse.utils

class OutputParams {
    companion object {
        const val VALUE_UNKNOWN = Int.MIN_VALUE

        const val COMPARE_NOT_CHANGED = 0
        const val COMPARE_CHANGED_ONLY_FPS = 1
        const val COMPARE_CHANGED = 2

        const val KEY_H265 = "H265"
        const val KEY_CROP = "CROP"
        const val KEY_FPS = "FPS"
        const val KEY_SPEED = "SPEED"
        const val KEY_ZOOM_TO_FILL = "ZOOM-TO-FILL"
        const val KEY_ENDLESS = "ENDLESS"
        const val KEY_ALIGN = "ALIGN"
        const val KEY_STABILIZATION = "STABILIZATION"
        const val KEY_ALIGN_TO_FIRST = "ALIGN-TO-FIRST"
        const val KEY_STABILIZATION_ZOOM = "STABILIZATION-ZOOM"
        const val KEY_STABILIZATION_SMOOTHING = "STABILIZATION-SMOOTHING"
        const val KEY_STABILIZATION_TARGET = "STABILIZATION-TARGET"
        const val KEY_STABILIZATION_INVERT_MASK = "STABILIZATION-INVERT-MASK"
        const val KEY_STABILIZATION_REFERENCE = "STABILIZATION-REFERENCE"
        const val KEY_STABILIZATION_ROLL = "STABILIZATION-ROLL"
        const val KEY_STABILIZATION_CANVAS_MODE = "STABILIZATION-CANVAS-MODE"
        const val KEY_STABILIZATION_CROP_OVERFLOW = "STABILIZATION-CROP-OVERFLOW"
        /** Still-render cache key: anchor frame chosen in the picker. */
        const val KEY_PICKER_FRAME = "PICKER-FRAME"
        const val KEY_MASK_HASH = "MASK-HASH"
        const val KEY_EFFECT = "EFFECT"
        const val KEY_EFFECT_SIZE = "EFFECT-SIZE"
        /** Blend weight for Motion Blur / Lighten Average. */
        const val KEY_BLEND_BIAS = "BLEND-BIAS"
        /** Super Resolution output-scale ceiling (1..4, stored x100). */
        const val KEY_MFSR_MAX_SCALE = "MFSR-MAX-SCALE"
        /** Star Stack sky-brightness slider (0..100). */
        const val KEY_STAR_SKY_BRIGHTNESS = "STAR-SKY-BRIGHTNESS"
        /** Explicit Star Stack run/mosaic selection (version, 0 = automatic). */
        const val KEY_STAR_RUN = "STAR-RUN"
        /** Per-effect controls (Clean Stack, Star Stack, Super Resolution, Motion Extract). */
        const val KEY_CLEAN_GHOST_REJECT = "CLEAN-GHOST-REJECT"
        const val KEY_CLEAN_MATCH_BRIGHTNESS = "CLEAN-MATCH-BRIGHTNESS"
        const val KEY_CLEAN_DETAIL = "CLEAN-DETAIL"
        const val KEY_CLEAN_CHROMA = "CLEAN-CHROMA"
        const val KEY_STAR_HOT_PIXELS = "STAR-HOT-PIXELS"
        const val KEY_STAR_SKYGLOW = "STAR-SKYGLOW"
        const val KEY_STAR_CHROMA = "STAR-CHROMA"
        const val KEY_MFSR_DETAIL = "MFSR-DETAIL"
        const val KEY_MOTION_ABSOLUTE = "MOTION-ABSOLUTE"
        const val KEY_MOTION_GAIN = "MOTION-GAIN"
        const val KEY_LIGHT_TRAILS_ALIGN = "LIGHT-TRAILS-ALIGN"
        const val KEY_HDR_ALIGN = "HDR-ALIGN"
        const val KEY_MOTION_ALIGN = "MOTION-ALIGN"
        /** Effective still output format (stills only). */
        const val KEY_IMAGE_FORMAT = "IMAGE-FORMAT"
        const val KEY_ROTATION_STATE = "ROTATION_STATE"
        const val KEY_CROP_STATE = "CROP_STATE"
        const val KEY_TRIM_START = "TRIM-START"
        const val KEY_TRIM_END = "TRIM-END"
        const val KEY_WIDTH = "WIDTH"
        const val KEY_HEIGHT = "HEIGHT"
        const val KEY_FILE_QUALITY = "FILE-QUALITY"
        const val KEY_PRESERVE_AUDIO = "PRESERVE-AUDIO"

        private fun compare(a: Map<String, Int>, b: Map<String, Int>): Int {
            var fpsChanged = false

            a.forEach { (key, value) ->
                if (value != b.getOrDefault(key, VALUE_UNKNOWN)) {
                    if (KEY_FPS == key) {
                        fpsChanged = true
                    } else {
                        return COMPARE_CHANGED
                    }
                }
            }

            return if (fpsChanged) COMPARE_CHANGED_ONLY_FPS else COMPARE_NOT_CHANGED
        }
    }

    private val _params = mutableMapOf<String, Int>()

    fun set(key: String, value: Int) {
        _params[key] = value
    }

    fun get(key: String): Int {
        return _params.getOrDefault(key, VALUE_UNKNOWN)
    }

    fun compareWith(other: OutputParams?): Int {
        if (null == other) return COMPARE_CHANGED

        val compare1 = compare(_params, other._params)
        if (COMPARE_CHANGED == compare1) return COMPARE_CHANGED

        val compare2 = compare(other._params, _params)
        if (COMPARE_CHANGED == compare2) return COMPARE_CHANGED

        if (COMPARE_CHANGED_ONLY_FPS == compare1 || COMPARE_CHANGED_ONLY_FPS == compare2) return COMPARE_CHANGED_ONLY_FPS
        return COMPARE_NOT_CHANGED
    }
}
