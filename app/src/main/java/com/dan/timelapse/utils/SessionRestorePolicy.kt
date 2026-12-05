package com.dan.timelapse.utils

/**
 * Startup decision: auto-load the last persisted session, or leave the media
 * that is already in the ViewModel alone?
 *
 * A theme toggle or split-screen recreates [com.dan.timelapse.MainActivity] but
 * keeps its ViewModel, so a live share session survives the recreation while
 * `shareIntentConsumed` is already true (the share must not replay). The share
 * was never persisted — the grant is one-shot — so the old code fell straight
 * into "auto-load last session" and silently replaced the user's shared media
 * with yesterday's clip.
 *
 * Pure Kotlin on purpose: the rule is unit-tested on the JVM.
 */
object SessionRestorePolicy {

    /**
     * @param isShareSessionActive true when the current ViewModel still holds
     *   media loaded from a share intent.
     * @return false when the persisted session must be left untouched.
     */
    fun shouldRestoreLastSession(isShareSessionActive: Boolean): Boolean =
        !isShareSessionActive
}
