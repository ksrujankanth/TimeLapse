package com.dan.timelapse.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import com.dan.timelapse.filters.FramesConsumer
import com.dan.timelapse.output.ImageFormatRules
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.output.StillFrameWriter
import java.io.File
import org.opencv.core.Mat

/**
 * Render-pipeline sink that writes every processed output frame as its own still.
 *
 * This is the Finish tab's "Export all frames" writer: the caller passes it to
 * `VideoProcessor.startRendering(outputPath, frameSink)`, so the frames it
 * receives are exactly the frames the video encoder would have received —
 * effect, Transform, stabilization plan, trim and input-speed all applied.
 *
 * Frames always land in a NEW MediaStore folder under `Pictures/TimeLapse/`;
 * the caller owns folder-name uniqueness and passes the final segment.
 */
class ProcessedFrameSink(
    private val context: Context,
    folderName: String,
    private val format: ImageOutputFormat,
    private val rawMetadataSource: String?,
    private val cancelCheck: () -> Boolean,
    private val onFrameWritten: (Int) -> Unit = { }
) : FramesConsumer {

    companion object {
        private const val TAG = "FrameExport"

        fun relativePathFor(folderName: String): String =
            "Pictures/TimeLapse/${sanitize(folderName)}/"

        fun sanitize(name: String): String =
            name.trim().ifBlank { "frames" }
                .replace('/', '_')
                .replace('\\', '_')
                .replace('\u0000', '_')

        /** Extension actually written; AUTO is resolved to JPEG by the caller. */
        fun extensionFor(format: ImageOutputFormat): String = when (format) {
            ImageOutputFormat.DNG -> "dng"
            ImageOutputFormat.TIFF -> "tif"
            ImageOutputFormat.PNG -> "png"
            else -> "jpg"
        }
    }

    private val resolvedFormat: ImageOutputFormat =
        if (format == ImageOutputFormat.AUTO) ImageOutputFormat.JPEG else format
    private val extension = extensionFor(resolvedFormat)
    private val relativePath = relativePathFor(folderName)

    private var tempDir: File? = null
    private var written = 0
    private var failed = 0
    private var stopped = false
    private var inFlightUri: Uri? = null
    private var inFlightName: String = ""

    fun framesWritten(): Int = written
    fun framesFailed(): Int = failed
    fun folderRelativePath(): String = relativePath

    override fun start() {
        tempDir = File(context.cacheDir, "frame_export_${System.currentTimeMillis()}")
            .apply { mkdirs() }
    }

    override fun consume(index: Int, frame: Mat) {
        if (stopped || cancelCheck()) return
        val dir = tempDir ?: return

        val temp = File(dir, "frame.$extension")
        val writeOk = StillFrameWriter.write(temp, frame, resolvedFormat, rawMetadataSource)
        if (!writeOk) {
            failed++
            temp.delete()
            Log.w(TAG, "Frame ${written + 1} could not be encoded (${resolvedFormat.name})")
            return
        }

        val name = "frame_%04d.%s".format(written + 1, extension)
        val published = publish(temp, name)
        temp.delete()
        if (published) {
            written++
            onFrameWritten(written)
        } else {
            failed++
        }
    }

    override fun stop(canceled: Boolean) {
        if (stopped) return
        stopped = true
        // An unfinished row must never survive a cancel: it would show as a
        // permanently "pending" gallery item the user cannot open or delete.
        inFlightUri?.let { uri ->
            try {
                context.contentResolver.delete(uri, null, null)
                Log.i(TAG, "Removed unfinished pending frame $inFlightName")
            } catch (e: Exception) {
                Log.w(TAG, "Could not remove pending frame $inFlightName", e)
            }
        }
        inFlightUri = null
        tempDir?.listFiles()?.forEach { it.delete() }
        tempDir?.delete()
        tempDir = null
        Log.i(
            TAG,
            "Frame export stopped: written=$written failed=$failed cancelled=$canceled path=$relativePath"
        )
    }

    override fun getWindowSize(): Int = 0

    private fun publish(source: File, displayName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, ImageFormatRules.mimeForExtension(extension))
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values) ?: run {
            Log.e(TAG, "MediaStore refused a row for $displayName")
            return false
        }
        inFlightUri = uri
        inFlightName = displayName

        var published = false
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            } ?: throw java.io.IOException("MediaStore returned no output stream")
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null
            )
            published = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to publish $displayName", e)
        } finally {
            if (!published) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) { }
            }
            inFlightUri = null
        }
        return published
    }
}
