package com.dan.timelapse.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Capture-date ordering for multi-select image inputs.
 *
 * A folder load already sorts by EXIF DateTimeOriginal (fallback file date), but a
 * multi-select arrived in picker order. That made the rendered video and any
 * frame export disagree with capture order. This applies the folder rule to a
 * multi-select: earliest first, latest last, name as the deterministic tie-break.
 */
object CaptureOrder {

    private const val TAG = "CaptureOrder"
    private const val EXIF_DATE = "yyyy:MM:dd HH:mm:ss"

    fun sortByCaptureDate(context: Context, uris: List<Uri>): List<Uri> {
        if (uris.size <= 1) return uris
        val keyed = uris.map { uri ->
            Triple(uri, captureTime(context, uri), displayName(context, uri))
        }
        return keyed.sortedWith(
            compareBy<Triple<Uri, Long, String>> { it.second }
                .thenComparator { a, b -> NaturalOrder.compare(a.third, b.third) }
        ).map { it.first }
    }

    private fun captureTime(context: Context, uri: Uri): Long {
        val fileDate = try {
            context.contentResolver.query(
                uri, arrayOf("date_modified"), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) c.getLong(0) * 1000L else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
        val exifDate = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val value = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                if (value.isNullOrEmpty()) 0L else {
                    SimpleDateFormat(EXIF_DATE, Locale.US).parse(value)?.time ?: 0L
                }
            } ?: 0L
        } catch (e: Exception) {
            Log.w(TAG, "Could not read EXIF date for $uri", e)
            0L
        }
        // EXIF capture time wins; the file date only fills the gaps.
        return if (exifDate > 0L) exifDate else fileDate
    }

    private fun displayName(context: Context, uri: Uri): String =
        try {
            context.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" } ?: ""
        } catch (e: Exception) {
            ""
        }
}
