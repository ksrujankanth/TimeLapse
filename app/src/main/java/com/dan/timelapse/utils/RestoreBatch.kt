package com.dan.timelapse.utils

/**
 * Multi-select session restore is skip-and-report, never all-or-nothing.
 *
 * Android caps persisted URI grants (128 on many builds), so a large
 * multi-select WILL eventually lose one URI. Throwing on the first dead URI
 * cleared the whole session and restored nothing — a 50-photo selection
 * reopened empty. The share-intake path already worked this way
 * ("Loaded 9 of 10"), so restore now mirrors it.
 *
 * Pure Kotlin on purpose: the arithmetic and wording are unit-tested on the JVM.
 */
object RestoreBatch {

    /**
     * @param restored URIs that loaded (one per frame/source)
     * @param missing URIs the provider answered as gone (expired grant, deleted file)
     * @param transient URIs whose provider could not be reached this time
     * @return a user-facing line, or null when every URI restored
     */
    fun report(restored: Int, missing: Int, transient: Int): String? {
        val total = restored + missing + transient
        if (total <= 0 || (missing == 0 && transient == 0)) return null
        val parts = buildList {
            if (missing > 0) add("$missing unavailable")
            if (transient > 0) add("$transient temporarily unavailable")
        }
        return "Restored $restored of $total (${parts.joinToString(", ")})"
    }

    /**
     * True when the restored batch should replace the persisted URI list.
     *
     * Only PERMANENTLY missing entries may be dropped. A transient failure can
     * come back on the next launch, so its URI must stay in the session or the
     * user silently loses it forever.
     */
    fun shouldReplacePersistedSelection(restored: Int, missing: Int, transient: Int): Boolean =
        restored > 0 && missing > 0 && transient == 0
}
