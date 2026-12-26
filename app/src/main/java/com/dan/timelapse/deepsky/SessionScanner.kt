package com.dan.timelapse.deepsky

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.utils.UriFile
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Read one [SessionSegmenter.Observation] per file and hand the whole set to the
 * pure segmenter.
 *
 * EXIF is read-only (never saveAttributes on a DNG). A file whose EXIF is missing
 * falls back to the Pixel filename timestamp, then to the file order, so a provider
 * that hides EXIF still produces a sequential plan rather than one giant run.
 */
class SessionScanner(private val framesInput: FramesInput) {

    private companion object {
        const val TAG = "SessionScanner"
        const val EXIF_DATE = "yyyy:MM:dd HH:mm:ss"
        const val NAME_DATE = "yyyyMMdd_HHmmss"

        /**
         * A 3,283-frame overnight folder costs ~25 MB of RAW copy + a half decode
         * per frame. Above this many frames, scan every Nth frame to find the runs,
         * then expand each run to its full contiguous source range. A 527-frame
         * folder is still scanned frame by frame.
         */
        const val MAX_SCAN_FRAMES = 600
    }

    fun scan(
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
        cancelCheck: () -> Boolean = { false }
    ): SessionSegmenter.Plan? {
        val files = framesInput.sessionUris() ?: return null
        if (files.size < 2) return null
        // A phone folder holds each shot as DNG + JPEG. Scan only RAW when any
        // exists: scanning the JPEG companions would create duplicate runs that the
        // processor then filters away (a "run" with 0 usable frames).
        val hasRaw = (0 until files.size).any { framesInput.isRawFrame(it) }
        val sourceIndices = if (hasRaw) {
            (0 until files.size).filter { framesInput.isRawFrame(it) }
        } else {
            (0 until files.size).toList()
        }
        if (sourceIndices.size < 2) return null
        val stride = if (sourceIndices.size > MAX_SCAN_FRAMES) {
            kotlin.math.ceil(sourceIndices.size.toDouble() / MAX_SCAN_FRAMES)
                .toInt().coerceAtLeast(1)
        } else 1
        val sampledCount = (sourceIndices.size + stride - 1) / stride
        val observations = ArrayList<SessionSegmenter.Observation>(sampledCount)
        var skipped = 0
        var processed = 0
        for (pos in sourceIndices.indices step stride) {
            val i = sourceIndices[pos]
            if (cancelCheck()) return null
            val meta = readMeta(i, files[i])
            val preview = framesInput.getStarPreviewFrame(i)
                ?: framesInput.getPreviewFrame(i)
            processed++
            if (preview == null || preview.empty()) {
                preview?.release()
                skipped++
                onProgress(processed, sampledCount,
                    "Scanning session $processed/$sampledCount")
                continue
            }
            try {
                // Hot-pixel exclusion is for the LINEAR RAW preview, where warm
                // pixels are real. A camera JPEG has already been hot-pixel
                // corrected, and at the bright auto-exposed sky the detector was
                // flagging actual stars as hot (22:24 frames fell from 16-22 stars
                // to 3-10, so no pair could reach the matcher's 6).
                val hot = if (framesInput.isRawFrame(i)) {
                    HotPixelFilter.detectIsolated(preview)
                } else {
                    emptyList()
                }
                val field = StarDetector.detect(preview, exclude = hot)
                if (field == null || field.count < 2) {
                    skipped++
                    continue
                }
                val quality = StarDetector.measureQuality(preview, field)
                observations.add(
                    SessionSegmenter.Observation(
                        meta = meta,
                        quality = SessionSegmenter.Quality(
                            starCount = quality.starCount,
                            fwhmPx = quality.fwhmPx,
                            eccentricity = quality.eccentricity,
                            skyMedian = quality.skyMedian
                        ),
                        stars = field.points.map {
                            StarTriangleMatcher.StarPos(
                                it.x.toDouble(), it.y.toDouble()
                            )
                        }
                    )
                )
            } finally {
                preview.release()
            }
            onProgress(
                processed, sampledCount,
                "Scanning session $processed/$sampledCount"
            )
        }
        val sampled = SessionSegmenter.segment(observations)
        // Diagnostic: the first pair must match for a run to start. Log its star
        // counts, quality and matcher score; a failure here is the usual reason a
        // folder yields no runs.
        if (observations.size >= 2) {
            val a = observations[0]
            val b = observations[1]
            val match = StarTriangleMatcher.matchDetailed(a.stars, b.stars)
            Log.i(
                TAG,
                "first pair idx=${a.meta.index}->${b.meta.index} " +
                    "stars=${a.stars.size}/${b.stars.size} " +
                    "q=${a.quality.starCount}/${b.quality.starCount} " +
                    "exp=${a.meta.exposureNs}/${b.meta.exposureNs} " +
                    "iso=${a.meta.iso}/${b.meta.iso} " +
                    "match=${match?.inliers}/${match?.residualPx}"
            )
            for (o in observations.take(4)) {
                Log.i(
                    TAG,
                    "obs idx=${o.meta.index} t=${o.meta.timestampMs} " +
                        "stars=${o.quality.starCount} fwhm=${o.quality.fwhmPx} " +
                        "ecc=${o.quality.eccentricity} sky=${o.quality.skyMedian}"
                )
            }
        }
        val plan = if (stride == 1) sampled else expandRuns(sampled)
        Log.i(
            TAG,
            "scanned ${observations.size}/$sampledCount samples of " +
                "${sourceIndices.size} frames (stride=$stride, $skipped skipped), " +
                "runs=${plan.runs.size}"
        )
        return plan
    }

    /** A sampled run must still stack every frame between its first and last sample. */
    private fun expandRuns(plan: SessionSegmenter.Plan): SessionSegmenter.Plan {
        val expanded = plan.runs.map { run ->
            if (run.frames.isEmpty()) run
            else run.copy(frames = (run.frames.first()..run.frames.last()).toList())
        }
        return plan.copy(runs = expanded)
    }

    private fun readMeta(index: Int, file: UriFile): SessionSegmenter.Meta {
        var timestamp = 0L
        var exposureNs = 0L
        var iso = 0
        try {
            file.context.contentResolver.openInputStream(file.uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                if (!date.isNullOrEmpty()) {
                    timestamp = SimpleDateFormat(EXIF_DATE, Locale.US)
                        .parse(date)?.time ?: 0L
                }
                val exposure = exif.getAttributeDouble(
                    ExifInterface.TAG_EXPOSURE_TIME, 0.0
                )
                // Some Pixel JPEGs report a bogus value here (observed 4294967295 ns
                // from a bad rational). Accept only a physically plausible shutter.
                if (exposure.isFinite() && exposure >= 0.0005 && exposure <= 3600.0) {
                    exposureNs = (exposure * 1_000_000_000.0).toLong()
                }
                val modernIso = exif.getAttributeInt(
                    ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0
                )
                iso = if (modernIso > 0) modernIso else exif.getAttributeInt(
                    ExifInterface.TAG_ISO_SPEED_RATINGS, 0
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "EXIF unavailable for ${file.name}", e)
        }
        if (timestamp <= 0L) timestamp = timestampFromName(file.name)
        if (timestamp <= 0L) timestamp = index.toLong() * 1000L
        return SessionSegmenter.Meta(
            index = index,
            timestampMs = timestamp,
            exposureNs = exposureNs,
            iso = iso,
            width = framesInput.width,
            height = framesInput.height,
            isRaw = framesInput.isRawFrame(index)
        )
    }

    /** Pixel filenames carry the capture time even when EXIF is unavailable. */
    private fun timestampFromName(name: String): Long {
        val match = Regex("(\\d{8})_(\\d{6})").find(name) ?: return 0L
        return try {
            SimpleDateFormat(NAME_DATE, Locale.US)
                .parse("${match.groupValues[1]}_${match.groupValues[2]}")?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
    }
}
