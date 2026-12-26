package com.dan.timelapse.utils

/**
 * Answers one question: does the output on screen match the settings on screen?
 *
 * Every renderer-relevant change bumps [revision]. A render records the revision
 * it started from via [begin], and its completion asks [isCurrent]. Comparing the
 * START revision against the CURRENT one (rather than clearing a flag at the start)
 * is what makes an edit made while a render is running invalidate that render when
 * it finishes, instead of tagging a stale result as fresh.
 *
 * This is deliberately not a "has anything been rendered" flag: the first render of
 * a session is fresh for the settings it used, and a still render must not make a
 * stale video look current. The view model keeps one instance and reads it from
 * each output setter.
 */
class RenderFreshness {

    /** Bumped by every settings change that the renderer reads. */
    var revision: Int = 0
        private set

    /** Revision the in-flight (or latest) render started from. */
    private var startedAt: Int = -1

    /** Mark the current settings as needing a render. */
    fun invalidate() {
        revision++
    }

    /** Record the starting point of a render. Call once, before it begins. */
    fun begin() {
        startedAt = revision
    }

    /** True when nothing invalidating happened since [begin]. */
    fun isCurrent(): Boolean = startedAt == revision
}
