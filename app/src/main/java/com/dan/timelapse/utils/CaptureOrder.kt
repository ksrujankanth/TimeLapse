package com.dan.timelapse.utils

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Capture-date ordering for multi-select image inputs.
 *
 * A folder load already sorts by EXIF DateTimeOriginal (fallback file date), but a
 * multi-select arrived in picker order. That made the rendered video and any
 * frame export disagree with capture order. This applies the folder rule to a
 * multi-select: earliest first, latest last, name as the deterministic tie-break.
 *
 * It takes the already-resolved [UriFile]s so the display name the caller already
 * queried is reused for the tie-break. The previous version took raw URIs and ran
 * its own DISPLAY_NAME query per file, which the caller then repeated through
 * `UriFile.fromSingleUri` — three provider round trips per image before the probe
 * even started.
 */
object CaptureOrder {

    private const val TAG = "CaptureOrder"
    private const val EXIF_DATE = "yyyy:MM:dd HH:mm:ss"

    /**
     * Sort by capture time, reporting each EXIF read through [onProgress].
     *
     * [onProgress] is called with the index being read and the total; it runs on
     * the calling (IO) thread, so callers that touch UI must post.
     */
    fun sortByCaptureDate(
        files: List<UriFile>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        cancelCheck: (() -> Boolean)? = null
    ): List<UriFile> {
        if (files.size <= 1) return files
        val keyed = files.mapIndexed { index, file ->
            if (cancelCheck?.invoke() == true) {
                throw CancellationException("Capture-date sort cancelled")
            }
            onProgress(index, files.size)
            Triple(file, captureTime(file), file.name)
        }
        return keyed.sortedWith(
            compareBy<Triple<UriFile, Long, String>> { it.second }
                .thenComparator { a, b -> NaturalOrder.compare(a.third, b.third) }
        ).map { it.first }
    }

    /**
     * EXIF capture time, falling back to the file date.
     *
     * EXIF is tried FIRST, because for a real camera it is the answer and the
     * `date_modified` query is then skipped entirely. The old order paid that
     * content query for every file even when EXIF succeeded.
     */
    private fun captureTime(file: UriFile): Long {
        val exifDate = try {
            file.context.contentResolver.openInputStream(file.uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val value = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                if (value.isNullOrEmpty()) 0L else {
                    SimpleDateFormat(EXIF_DATE, Locale.US).parse(value)?.time ?: 0L
                }
            } ?: 0L
        } catch (e: Exception) {
            Log.w(TAG, "Could not read EXIF date for ${file.uri}", e)
            0L
        }
        if (exifDate > 0L) return exifDate

        return try {
            file.context.contentResolver.query(
                file.uri, arrayOf("date_modified"), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) c.getLong(0) * 1000L else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }
}
