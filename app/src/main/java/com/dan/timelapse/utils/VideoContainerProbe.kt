package com.dan.timelapse.utils

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import kotlin.math.roundToInt

/**
 * Header-only description of a video container.
 *
 * [frameCount] is the number of samples on the video track, which is the frame count
 * for every codec this app decodes (one coded access unit per sample). [durationMs]
 * comes from the track duration, or from the sample timestamps when the track has
 * none. A null probe means "unknown" — never "zero frames".
 */
data class VideoContainerInfo(
    val frameCount: Int,
    val frameRate: Int,
    val durationMs: Long,
    val width: Int,
    val height: Int
)

/**
 * Walks a container's packet headers with MediaExtractor.
 *
 * This is the authoritative frame count for fragmented MP4. An fMP4 (DASH/HLS download,
 * crash-safe recorder) keeps its samples in `moof`/`trun` and leaves the `moov` sample
 * table empty, so METADATA_KEY_VIDEO_FRAME_COUNT is absent, METADATA_KEY_DURATION is
 * often 0 and OpenCV reports 0 for CAP_PROP_FRAME_COUNT. MediaExtractor understands the
 * fragments; `advance()` reads sample headers only and never decodes a pixel, so a few
 * hundred frames cost tens of milliseconds.
 *
 * Used by both the video render input (`VideoFramesInput`) and MFSR's
 * `VideoFrameSource`; do not fork the logic — the sentinel and the sample-count rules
 * below are load-bearing.
 */
object VideoContainerProbe {
    private const val TAG = "VideoContainerProbe"
    private const val DEFAULT_FRAME_DURATION_US = 33_333L

    /** Probe a local file path. */
    fun probe(path: String): VideoContainerInfo? = probeWith { it.setDataSource(path) }

    /** Probe a content:// or file:// URI. */
    fun probe(context: Context, uri: Uri): VideoContainerInfo? =
        probeWith { it.setDataSource(context, uri, null) }

    private fun probeWith(open: (MediaExtractor) -> Unit): VideoContainerInfo? {
        val extractor = MediaExtractor()
        try {
            open(extractor)

            var trackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    trackIndex = i
                    videoFormat = candidate
                    break
                }
            }
            val format = videoFormat
            if (trackIndex < 0 || format == null) {
                Log.w(TAG, "No video track")
                return null
            }

            extractor.selectTrack(trackIndex)

            // -1 is the documented "no sample available" sentinel. A negative sample
            // time is legal (ctts v1 negative composition offsets, common in DASH
            // encodes), so a `sampleTime >= 0` guard can stop the walk immediately.
            // Count the first sample too: selectTrack() rewinds onto sample 0, so a
            // `while (advance()) count++` loop would miss it.
            var samples = 0
            var firstUs = Long.MIN_VALUE
            var lastUs = Long.MIN_VALUE
            var timeUs = extractor.sampleTime
            while (timeUs != -1L) {
                if (firstUs == Long.MIN_VALUE) firstUs = timeUs
                lastUs = timeUs
                samples++
                if (!extractor.advance()) break
                timeUs = extractor.sampleTime
            }
            if (samples <= 0) {
                Log.w(TAG, "Video track has no samples")
                return null
            }

            val declaredRate = runCatching {
                if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE)
                } else 0
            }.getOrDefault(0)
            val declaredDurationUs = runCatching {
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else 0L
            }.getOrDefault(0L)
            // A fragmented file may carry no track duration at all; the sample
            // timestamps still span the clip, plus one nominal frame for the last one.
            val spanUs = if (lastUs >= firstUs && firstUs != Long.MIN_VALUE) {
                lastUs - firstUs
            } else 0L
            val frameUs = if (declaredRate > 0) {
                1_000_000L / declaredRate
            } else {
                DEFAULT_FRAME_DURATION_US
            }
            val probeDurationMs = maxOf(declaredDurationUs, spanUs + frameUs) / 1000L
            // When the format does not declare a rate, the timestamps do: 150 samples
            // spanning 5.96 s are 25 fps.
            val measuredRate = if (declaredRate > 0 || spanUs <= 0L || samples < 2) {
                0
            } else {
                ((samples - 1) * 1_000_000.0 / spanUs).roundToInt()
            }
            val probeRate = declaredRate.takeIf { it > 0 } ?: measuredRate

            Log.d(
                TAG,
                "Probe: $samples samples, rate=$probeRate (declared=$declaredRate), " +
                        "durationMs=$probeDurationMs"
            )
            return VideoContainerInfo(
                frameCount = samples,
                frameRate = probeRate,
                durationMs = probeDurationMs,
                width = runCatching {
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                        format.getInteger(MediaFormat.KEY_WIDTH)
                    } else 0
                }.getOrDefault(0),
                height = runCatching {
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        format.getInteger(MediaFormat.KEY_HEIGHT)
                    } else 0
                }.getOrDefault(0)
            )
        } catch (e: Exception) {
            // A container we cannot walk must never break loading: callers keep their
            // own metadata/duration fallbacks.
            Log.w(TAG, "Probe failed", e)
            return null
        } finally {
            extractor.release()
        }
    }
}
