package com.dan.timelapse

enum class Effect {
    NONE,
    AVERAGE,
    ENDLESS_AVERAGE,
    AVERAGE_WEIGHTED_FOR_LAST,
    ENDLESS_AVERAGE_WEIGHTED_FOR_LAST,
    AVERAGE_WEIGHTED_FOR_LIGHT,
    ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT,
    LIGHTEST_PIXELS,
    ENDLESS_LIGHTEST_PIXELS,
    ADD,
    ENDLESS_ADD,
    HDR,
    TRANSITION,
    DARKEST_PIXELS,
    ENDLESS_DARKEST_PIXELS,
    MOTION_EXTRACTION,
    ENDLESS_MOTION_EXTRACTION,
    MEDIAN_STACK,
    ENDLESS_MEDIAN_STACK,
    DIFFERENCE,
    ENDLESS_DIFFERENCE,
    SUPER_RESOLUTION,
    CLEAN_STACK,
    STAR_STACK;

    val supportsEndless: Boolean
        get() = when(this) {
            AVERAGE, AVERAGE_WEIGHTED_FOR_LAST, AVERAGE_WEIGHTED_FOR_LIGHT, LIGHTEST_PIXELS, ADD, DARKEST_PIXELS, MOTION_EXTRACTION, MEDIAN_STACK, DIFFERENCE -> true
            else -> false
        }

    fun toEndless(): Effect {
        return when(this) {
            AVERAGE -> ENDLESS_AVERAGE
            AVERAGE_WEIGHTED_FOR_LAST -> ENDLESS_AVERAGE_WEIGHTED_FOR_LAST
            AVERAGE_WEIGHTED_FOR_LIGHT -> ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT
            LIGHTEST_PIXELS -> ENDLESS_LIGHTEST_PIXELS
            ADD -> ENDLESS_ADD
            DARKEST_PIXELS -> ENDLESS_DARKEST_PIXELS
            MOTION_EXTRACTION -> ENDLESS_MOTION_EXTRACTION
            MEDIAN_STACK -> ENDLESS_MEDIAN_STACK
            DIFFERENCE -> ENDLESS_DIFFERENCE
            SUPER_RESOLUTION -> SUPER_RESOLUTION
            else -> this
        }
    }

    /** Maps an ENDLESS_ variant back to the effect it decorates. */
    val baseEffect: Effect
        get() = when(this) {
            ENDLESS_AVERAGE -> AVERAGE
            ENDLESS_AVERAGE_WEIGHTED_FOR_LAST -> AVERAGE_WEIGHTED_FOR_LAST
            ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT -> AVERAGE_WEIGHTED_FOR_LIGHT
            ENDLESS_LIGHTEST_PIXELS -> LIGHTEST_PIXELS
            ENDLESS_ADD -> ADD
            ENDLESS_DARKEST_PIXELS -> DARKEST_PIXELS
            ENDLESS_MOTION_EXTRACTION -> MOTION_EXTRACTION
            ENDLESS_MEDIAN_STACK -> MEDIAN_STACK
            ENDLESS_DIFFERENCE -> DIFFERENCE
            else -> this
        }

    /**
     * True when this build has a filter that can actually produce the effect.
     *
     * `DIFFERENCE` is legacy: no filter class was ever written, so it fell
     * through the consumer `when` in [com.dan.timelapse.VideoProcessor] to the
     * plain writer and produced an UNPROCESSED video labelled "Difference". It
     * is not in [UI_ORDER], so only a persisted session ordinal can select it.
     * The enum values stay (session restore stores ordinals) but the renderer
     * refuses them instead of lying about the output.
     */
    val isRenderable: Boolean
        get() = this != DIFFERENCE && this != ENDLESS_DIFFERENCE

    /**
     * True when the render wraps this effect in a sliding-window stack filter
     * that emits its first output only once the window is full (see the
     * consumer `when` in `VideoProcessor.startRendering`).
     *
     * The endless variants accumulate instead of buffering a window, so they
     * emit from the first input and are NOT included.
     */
    val usesStackWindow: Boolean
        get() = when (this) {
            AVERAGE,
            AVERAGE_WEIGHTED_FOR_LAST,
            AVERAGE_WEIGHTED_FOR_LIGHT,
            LIGHTEST_PIXELS,
            ADD,
            HDR,
            DARKEST_PIXELS,
            MOTION_EXTRACTION,
            MEDIAN_STACK -> true
            // TRANSITION is NOT windowed: TransitionFramesFilter emits `size`
            // interpolated frames for every input pair, from the second input on.
            else -> false
        }

    val friendlyName: String
        get() = when(this) {
            NONE -> "None"
            AVERAGE, ENDLESS_AVERAGE -> "Average"
            AVERAGE_WEIGHTED_FOR_LAST, ENDLESS_AVERAGE_WEIGHTED_FOR_LAST -> "Motion Blur"
            AVERAGE_WEIGHTED_FOR_LIGHT, ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT -> "Lighten Average"
            LIGHTEST_PIXELS, ENDLESS_LIGHTEST_PIXELS -> "Light Trails"
            ADD, ENDLESS_ADD -> "Sum"
            HDR -> "HDR"
            TRANSITION -> "Transition"
            DARKEST_PIXELS, ENDLESS_DARKEST_PIXELS -> "Darken"
            MOTION_EXTRACTION, ENDLESS_MOTION_EXTRACTION -> "Motion Extract"
            MEDIAN_STACK, ENDLESS_MEDIAN_STACK -> "Median"
            DIFFERENCE, ENDLESS_DIFFERENCE -> "Difference"
            SUPER_RESOLUTION -> "Super Resolution"
            CLEAN_STACK -> "Clean Stack"
            STAR_STACK -> "Star Stack"
        }

    /**
     * Lowest Intensity value the renderer accepts for this effect.
     *
     * Clean Stack needs at least 8 aligned frames; offering 2 to 7 in the slider
     * was a lie because the processor silently coerces them upward.
     */
    val minIntensity: Int
        get() = when (this) {
            CLEAN_STACK -> com.dan.timelapse.clean.CleanStackProcessor.MIN_FRAMES
            else -> 2
        }

    /**
     * True when the renderer reads `frameBlending` (the Intensity slider).
     *
     * - Standard windowed stacks and Transition use it as the window size.
     * - Clean Stack and Star Stack use it as their maximum frame count.
     * - NONE, Super Resolution and the ENDLESS_* accumulators ignore it, so
     *   their slider must be hidden rather than left greyed out.
     */
    val usesIntensity: Boolean
        get() = usesStackWindow ||
            this == TRANSITION ||
            this == CLEAN_STACK ||
            this == STAR_STACK

    /**
     * True when the renderer ignores Input speed and consumes every frame.
     *
     * Super Resolution needs the full burst for sub-pixel phase coverage; Star
     * Stack needs it for signal-to-noise; Clean Stack is a still export and a still
     * export is never decimated (`CleanStackProcessor` reads every source frame in
     * its window). This is a property of the work, not of the UI:
     * `InputSpeed.strideFor`, the ViewModel's applicability check and the Studio
     * speed note all read this one flag. Clean Stack used to be missing from it, so
     * its speed slider changed nothing and, at high speeds, shrank the Intensity cap
     * through a delivered count the renderer never used.
     */
    val ignoresInputSpeed: Boolean
        get() = this == SUPER_RESOLUTION || this == STAR_STACK || this == CLEAN_STACK

    /**
     * True for effects that produce a single still image. Clean Stack, Star Stack
     * and Super Resolution all write one image regardless of whether the source is
     * a video or a photo sequence. The regular video renderer must refuse them
     * instead of falling through to an unprocessed encode, and the Finish sheet
     * hides "Export all frames" because there is no rendered frame sequence.
     */
    val isStillOnly: Boolean
        get() = this == CLEAN_STACK || this == STAR_STACK ||
            this == SUPER_RESOLUTION

    /**
     * Smallest input frame count this effect can render. Single-image NONE works
     * on one frame; every stacking, transition and built-in-alignment effect needs
     * at least two frames, and Clean Stack needs its processor floor of eight.
     */
    val minimumFrames: Int
        get() = when (this) {
            NONE -> 1
            CLEAN_STACK -> com.dan.timelapse.clean.CleanStackProcessor.MIN_FRAMES
            else -> 2
        }

    /**
     * True when the effect's processor has its own frame alignment. External
     * stabilization controls must be GONE for these effects.
     */
    val hasBuiltInAlignment: Boolean
        get() = this == SUPER_RESOLUTION || this == CLEAN_STACK || this == STAR_STACK

    companion object {
        /**
         * Order of the effect picker. MUST stay in the same order as
         * `R.array.effect_names` / `R.array.effect_descriptions`; the spinner position is
         * the index into this list. Keeping it here removes the three hand-maintained
         * copies that used to live in StudioFragment and EffectSpinnerAdapter.
         */
        val UI_ORDER: List<Effect> = listOf(
            NONE,
            AVERAGE,
            MEDIAN_STACK,
            DARKEST_PIXELS,
            LIGHTEST_PIXELS,
            ADD,
            AVERAGE_WEIGHTED_FOR_LAST,
            AVERAGE_WEIGHTED_FOR_LIGHT,
            MOTION_EXTRACTION,
            HDR,
            TRANSITION,
            CLEAN_STACK,
            STAR_STACK,
            SUPER_RESOLUTION
        )
    }
}
