package com.dan.timelapse.framesinput

import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.eta.EtaSpecs
import com.dan.timelapse.raw.RawDecoder
import com.dan.timelapse.utils.DecodeScale
import com.dan.timelapse.utils.HardwareUtils
import com.dan.timelapse.utils.UriFile
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

class ImagesFramesInput(
    private val uris: List<UriFile>,
    private val model: MainViewModel,
    private val skipProbing: Boolean = false,
    private val onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    /** Tree URI of the source folder, when this sequence came from a folder picker. */
    private val treeUri: Uri? = null,
    /**
     * Polled by the blocking probe/decode passes so the loading dialog's Cancel
     * button can stop a large folder scan. Suspending loops also observe job
     * cancellation, but the constructor's probe pass has no suspension points.
     */
    private val cancelCheck: (() -> Boolean)? = null
) : FramesInput() {

    companion object {
        private const val TAG = "ImagesFramesInput"

        /** Above this many entries, skip the per-file EXIF open (see fromFolder). */
        private const val EXIF_PROBE_LIMIT = 300

        /** Containers OpenCV decodes with bit depth intact (everything else uses BitmapFactory). */
        private val WIDE_DEPTH_EXTENSIONS = setOf("tif", "tiff", "png")

        /**
         * How many consecutive undecodable frames end a sequence walk.
         *
         * One bad frame must not cancel a render (a single transient CvException in the
         * decoder aborted a whole 17-frame render before frame 0), but a source that has
         * genuinely stopped decoding should not be walked to its end either.
         */
        private const val MAX_CONSECUTIVE_DECODE_FAILURES = 8

        /**
         * Pixel budgets for display-only preview decodes.
         *
         * The preview keeps three pooled ARGB bitmaps at the decoded size. Decoding
         * a 21.4 MP frame at full resolution made that pool alone 257 MB, plus a
         * ~171 MB transient per decode (Bitmap + RGBA Mat), and on a 1.9 GB device
         * every decode then failed with "Failed to allocate 85675008 bytes" — the
         * render aborted with "the render produced 0 frame(s)". The screen area for
         * a 4:3 frame on a 1080p display is ~0.9 MP, so a low-end budget still has
         * more pixels than the canvas.
         */
        private const val PREVIEW_MAX_PIXELS = 12_000_000L
        private const val PREVIEW_MAX_PIXELS_LOW_END = 4_000_000L

        suspend fun fromFolder(
            folderUriFile: UriFile, 
            model: MainViewModel, 
            onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
            cancelCheck: (() -> Boolean)? = null
        ): ImagesFramesInput {
            val context = folderUriFile.context
            
            onProgress(0, 0, "Listing files...")
            val documentFile = DocumentFile.fromTreeUri(context, folderUriFile.uri)
                ?: throw Exception("Selected item is not a valid folder")

            val allFiles = documentFile.listFiles()
            yield() // Allow cancellation
            if (cancelCheck?.invoke() == true) throw CancellationException("Folder scan cancelled")

            onProgress(0, allFiles.size, "Filtering images...")
            // Cap the UI update rate at ~200 per pass while keeping the step small
            // enough (0.5% on a 1500-file folder) that the bar looks continuous.
            val filterStride = maxOf(1, allFiles.size / 200)
            // Extract, filter for images. Prefer EXIF DateTimeOriginal, fall back to file lastModified.
            // This ensures images captured on a real camera are sorted by capture time even if
            // lastModified has been rewritten by a file transfer or backup tool.
            //
            // The UriFile is built HERE, from the same name/mime read that decides whether
            // the entry is an image. The old path did a second "Preparing URIs" pass that
            // re-queried df.name and df.type for every file, and read df.name a third time
            // for the sort tie-break.
            val imageFiles = mutableListOf<Triple<UriFile, Long, String>>()

            // Reading EXIF means opening every file over SAF. On a 1500-file folder that
            // took minutes (observed: >3 min and still filtering on a Pixel 4a), which
            // makes large folders unusable. Above the limit we sort by lastModified,
            // which for camera output is the capture time anyway.
            val probeExif = allFiles.size <= EXIF_PROBE_LIMIT
            if (!probeExif) {
                Log.i(TAG, "Folder has ${allFiles.size} entries — sorting by lastModified " +
                        "instead of opening every file for EXIF")
            }

            allFiles.forEachIndexed { index, df ->
                if (cancelCheck?.invoke() == true) throw CancellationException("Folder scan cancelled")
                // Report often enough that the bar moves smoothly. The old 20-item
                // step was a 20% jump on a 100-file folder.
                if (index % filterStride == 0 || index == allFiles.size - 1) {
                    onProgress(index, allFiles.size, "Filtering (${index + 1}/${allFiles.size})...")
                }
                if (index % 16 == 0) {
                    yield()
                }
                // One name read and one mime read per entry. DocumentFile accessors are
                // content-resolver queries, not cached fields.
                val name = df.name ?: ""
                val mime = df.type
                val lowerName = name.lowercase(Locale.US)
                val isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val isImage = !isDirectory && (
                    mime?.startsWith("image/") == true ||
                        RawDecoder.isRawName(lowerName) ||
                        lowerName.endsWith(".tif") || lowerName.endsWith(".tiff") ||
                        lowerName.endsWith(".png") || lowerName.endsWith(".jpg") ||
                        lowerName.endsWith(".jpeg")
                    )
                if (isImage) {
                    val documentId = try {
                        DocumentsContract.getDocumentId(df.uri)
                    } catch (e: Exception) {
                        null
                    }
                    // A provider that reports an image name but no document id cannot be
                    // opened later, so skip it rather than adding a dead entry.
                    if (documentId != null) {
                        var fileDate = -1L
                        fun lastModifiedOnce(): Long {
                            if (fileDate < 0L) {
                                fileDate = try { df.lastModified() } catch (e: Exception) { 0L }
                            }
                            return fileDate
                        }
                        val sortKey = if (!probeExif) {
                            lastModifiedOnce()
                        } else try {
                            context.contentResolver.openInputStream(df.uri)?.use { stream ->
                                val exif = androidx.exifinterface.media.ExifInterface(stream)
                                val dt = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL)
                                    ?: exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME)
                                if (!dt.isNullOrEmpty()) {
                                    try {
                                        val f = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US)
                                        f.parse(dt)?.time ?: lastModifiedOnce()
                                    } catch (_: Exception) {
                                        lastModifiedOnce()
                                    }
                                } else {
                                    lastModifiedOnce()
                                }
                            } ?: lastModifiedOnce()
                        } catch (_: Exception) {
                            lastModifiedOnce()
                        }
                        imageFiles.add(
                            Triple(
                                UriFile(
                                    context = context,
                                    uri = df.uri,
                                    name = name.ifEmpty { "image_$index" },
                                    mime = mime ?: "image/jpeg",
                                    documentId = documentId
                                ),
                                sortKey,
                                name
                            )
                        )
                    }
                }
            }
            
            val sortedFiles = imageFiles.sortedWith(
                compareBy<Triple<UriFile, Long, String>> { it.second }
                    // lastModified is the copy time for a transferred folder, and equal
                    // keys fall back to provider order (not name order). Name order is
                    // capture order for camera output, so use it as the tie-break.
                    // The name is resolved ONCE per file, before sorting: DocumentFile.name
                    // is a content-resolver query, and fetching it inside the comparator
                    // fired two uncached SAF queries per comparison (the PC-copied-folder
                    // case ties on every comparison).
                    .thenComparator { a, b ->
                        com.dan.timelapse.utils.NaturalOrder.compare(a.third, b.third)
                    }
            ).map { it.first }

            if (sortedFiles.isEmpty()) {
                // androidx DocumentFile.listFiles() returns an empty array on EVERY
                // failure, so an empty list alone cannot tell "deleted folder" from
                // "provider temporarily unavailable". Ask the provider about the
                // tree's own document row: an answered row (present or absent) is
                // permanent (FileNotFoundException clears the saved session); a
                // failed query is transient (IOException keeps it).
                val docUri = DocumentsContract.buildDocumentUriUsingTree(
                    folderUriFile.uri,
                    DocumentsContract.getTreeDocumentId(folderUriFile.uri)
                )
                val cursor = try {
                    context.contentResolver.query(docUri, null, null, null, null)
                } catch (e: Exception) {
                    throw IOException("Folder provider unavailable: ${folderUriFile.uri}", e)
                } ?: throw IOException("Folder provider returned no cursor")
                cursor.use { c ->
                    if (!c.moveToFirst()) {
                        throw FileNotFoundException("Folder no longer exists: ${folderUriFile.uri}")
                    }
                }
                throw FileNotFoundException("No images found in folder: ${folderUriFile.uri}")
            }
            yield()

            // Keep the tree URI: it is the only URI with a persistable grant, so it is
            // what the session must store for a folder to be restorable.
            //
            // Forward onProgress: without it the constructor's probe/verify passes
            // were invisible and the dialog sat at the end of the scan for however
            // long the probe took.
            return ImagesFramesInput(
                sortedFiles,
                model,
                onProgress = onProgress,
                treeUri = folderUriFile.uri,
                cancelCheck = cancelCheck
            )
         }
     }

    override val fps: Int get() = 30 // Default for image sequences
    override val name: String get() = if (uris.isNotEmpty()) uris[0].name else "ImageSequence"
    override val videoUri: Uri get() = if (uris.isNotEmpty()) uris[0].uri else Uri.EMPTY
    override val persistableUri: Uri? get() = treeUri ?: videoUri

    /** True when this sequence came from a folder (tree URI) picker. */
    val isFolder: Boolean get() = treeUri != null

    /** True when at least one frame is a camera RAW container (DNG/CR2/NEF/ARW/...). */
    val hasRawFrames: Boolean get() = uris.any { RawDecoder.isRawName(it.name) }

    override fun isRawFrame(index: Int): Boolean =
        index in uris.indices && RawDecoder.isRawName(uris[index].name)

    override val rawFrameCount: Int get() = uris.count { RawDecoder.isRawName(it.name) }

    /**
     * Every child URI of a MULTI-SELECT sequence.
     *
     * persistableUri can only describe one URI (the tree, or the first image), so a
     * 50-photo selection used to restore as a single frame. A folder session returns
     * empty: its tree URI is the only persistable grant and re-listing the tree on
     * restore is the correct behaviour.
     */
    val childUris: List<Uri>
        get() = if (treeUri != null) emptyList() else uris.map { it.uri }

    /**
     * 16-bit source for MFSR fusion and the 16-bit Light Trails still stack.
     *
     * Returns CV_16U RGB when the file is genuinely 16-bit and already matches the
     * sequence baseline geometry. Mixed sizes fall back to the 8-bit [getFrame] path:
     * the engine's anchor/gate geometry must not differ between the two passes.
     *
     * [fixedExposure] is forwarded to LibRaw so the Light Trails stack can develop
     * every RAW on one exposure scale; MFSR keeps the default (auto-bright).
     */
    @Synchronized
    override fun getFrame16(index: Int, fixedExposure: Boolean): Mat? {
        if (index < 0 || index >= uris.size) return null
        val mat = decodeWideDepthFrame(
            uris[index],
            keepDepth = true,
            fixedExposure = fixedExposure
        ) ?: return null
        if (mat.depth() != CvType.CV_16U || mat.channels() != 3 ||
            mat.cols() != baselineWidth || mat.rows() != baselineHeight) {
            mat.release()
            return null
        }
        return mat
    }

    /**
     * Linear float RGB for the deep-sky star stack.
     *
     * RAW is decoded by LibRaw with gamma (1,1) and no auto-bright, so the values
     * are proportional to sensor exposure. TIFF/PNG/JPEG are display-encoded and
     * go through the inverse sRGB curve. Frames whose decoded geometry does not
     * match the sequence baseline are refused rather than silently resampled.
     */
    @Synchronized
    override fun getLinearFrame(index: Int): Mat? {
        if (index < 0 || index >= uris.size) return null
        val uriFile = uris[index]
        return try {
            if (RawDecoder.isRawName(uriFile.name)) {
                val raw16 = decodeWideDepthFrame(
                    uriFile,
                    keepDepth = true,
                    fixedExposure = true,
                    linear = true
                ) ?: return null
                try {
                    if (raw16.cols() != baselineWidth || raw16.rows() != baselineHeight) {
                        Log.w(TAG, "RAW ${uriFile.name} geometry ${raw16.cols()}x${raw16.rows()} " +
                            "!= baseline ${baselineWidth}x$baselineHeight")
                        null
                    } else {
                        val linear = Mat()
                        raw16.convertTo(linear, CvType.CV_32FC3, 1.0 / 65535.0)
                        linear
                    }
                } finally {
                    raw16.release()
                }
            } else {
                val wide = decodeWideDepthFrame(uriFile, keepDepth = true)
                if (wide != null) {
                    try {
                        if (wide.cols() != baselineWidth || wide.rows() != baselineHeight) {
                            Log.w(TAG, "${uriFile.name} geometry ${wide.cols()}x${wide.rows()} " +
                                "!= baseline ${baselineWidth}x$baselineHeight")
                            null
                        } else {
                            com.dan.timelapse.deepsky.SrgbLinear.toLinear(wide)
                        }
                    } finally {
                        wide.release()
                    }
                } else {
                    val eight = getFrame(index) ?: return null
                    try {
                        com.dan.timelapse.deepsky.SrgbLinear.toLinear(eight)
                    } finally {
                        eight.release()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "linear decode failed for ${uriFile.name}", e)
            null
        }
    }

    /** True when at least one frame was decoded from a >8-bit container (TIFF/PNG). */
    var usedHighBitDepth: Boolean = false
        private set

    /**
     * Cache path of the first RAW frame, kept so a DNG can copy the camera
     * Make/Model and capture EXIF. Written under [decodeWideDepthFrame]'s
     * monitor, read from the render thread.
     */
    @Volatile
    private var rawMetadataSourcePath: String? = null

    override val rawMetadataSource: String? get() = rawMetadataSourcePath

    /**
     * True as soon as the SOURCE DECLARES a wide-depth or RAW container, not only
     * after the first frame has been decoded. The Save tab and MFSR need this
     * before the preview decode completes; otherwise a RAW sequence briefly
     * claims "JPEG" and an AUTO format choice can resolve incorrectly.
     */
    private val declaresWideDepth: Boolean = uris.any { uriFile ->
        RawDecoder.isRawName(uriFile.name) ||
            uriFile.name.lowercase(Locale.US).substringAfterLast('.', "") in WIDE_DEPTH_EXTENSIONS
    }

    override val isHighBitDepth: Boolean get() = usedHighBitDepth || declaresWideDepth

    /**
     * Decode a camera RAW, or a 16-bit / float TIFF or PNG, to RGB.
     *
     * RAW goes through LibRaw (sRGB output, camera white balance, AHD demosaic).
     * TIFF/PNG go through OpenCV's imgcodecs. Returns null for anything else, so
     * the normal BitmapFactory path keeps handling JPEG (and its inSampleSize
     * decoding).
     *
     * [keepDepth] == true returns CV_16UC3 for MFSR's fusion pass and the 16-bit
     * Light Trails still stack; false returns CV_8UC3. Both are RGB, which is what
     * the engine and BitmapFactory expect. [fixedExposure] only affects camera RAW,
     * where it disables LibRaw auto-bright for sequence stacking.
     */
    @Synchronized
    private fun decodeWideDepthFrame(
        uriFile: UriFile,
        keepDepth: Boolean = false,
        halfSize: Boolean = false,
        fixedExposure: Boolean = false,
        linear: Boolean = false
    ): Mat? {
        if (RawDecoder.isRawName(uriFile.name)) {
            return decodeRawFrame(uriFile, keepDepth, halfSize, fixedExposure, linear)
        }

        val lower = uriFile.name.lowercase(Locale.US)
        val extension = lower.substringAfterLast('.', "")
        if (extension !in WIDE_DEPTH_EXTENSIONS) return null

        var tmp: File? = null
        var raw: Mat? = null
        var rgb: Mat? = null
        return try {
            tmp = File.createTempFile("highdepth_", ".$extension", uriFile.context.cacheDir)
            uriFile.context.contentResolver.openInputStream(uriFile.uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            } ?: return null

            raw = Imgcodecs.imread(tmp.absolutePath, Imgcodecs.IMREAD_UNCHANGED)
            if (raw == null || raw.empty()) {
                // imgcodecs could not read the container: fall through to BitmapFactory.
                // `raw` is released exactly once, by the finally block below.
                Log.w(TAG, "OpenCV returned an empty Mat for ${uriFile.name}")
                return null
            }

            val sourceDepth = raw.depth()
            when (sourceDepth) {
                CvType.CV_16U -> {
                    // keepDepth: hand the 16-bit samples to MFSR's fusion pass intact.
                    if (!keepDepth) raw.convertTo(raw, CvType.CV_8U, 255.0 / 65535.0)
                    usedHighBitDepth = true
                }
                CvType.CV_32F -> {
                    if (!keepDepth) raw.convertTo(raw, CvType.CV_8U, 255.0)
                    usedHighBitDepth = true
                }
                else -> Unit
            }

            // Imgcodecs.imread returns BGR. The engine (and BitmapFactory) work in RGB
            // and finalize() converts RGB->BGR before saving, so convert here or red
            // and blue come out swapped for every TIFF/PNG source.
            //
            // ONE conversion straight out of `raw`, into an explicitly allocated
            // destination: the old code built an intermediate 3-channel copy first,
            // which is ~144 MB of pointless peak memory per frame at 6000x4000 16-bit.
            //
            // (The "Bad number of channels ... 'dcn' is <garbage>" failures that used
            // to surface here were NOT caused by this call. Imgproc.cvtColor(src, dst,
            // code) was bound to a native entry point that expects an extra `dcn`
            // argument, so OpenCV read a stale register as the channel count. See the
            // arity note in opencv/.../imgproc/Imgproc.java.)
            val code = when (raw.channels()) {
                4 -> Imgproc.COLOR_BGRA2RGB
                3 -> Imgproc.COLOR_BGR2RGB
                1 -> Imgproc.COLOR_GRAY2RGB
                else -> {
                    // 2 channels (gray+alpha) has no single-step RGB conversion; let
                    // BitmapFactory try rather than failing with a channel mismatch.
                    Log.w(TAG, "Unsupported channel count ${raw.channels()} for ${uriFile.name}")
                    return null
                }
            }
            val dest = Mat(raw.rows(), raw.cols(), CvType.makeType(raw.depth(), 3))
            rgb = dest
            Imgproc.cvtColor(raw, dest, code)
            if (dest.empty()) {
                Log.w(TAG, "cvtColor produced an empty frame for ${uriFile.name}")
                return null
            }
            Log.i(TAG, "Decoded ${uriFile.name} via OpenCV (sourceDepth=$sourceDepth, " +
                    "16-bit=$usedHighBitDepth, ${dest.cols()}x${dest.rows()})")
            val result = dest
            rgb = null // ownership passes to the caller
            result
        } catch (e: Exception) {
            Log.w(TAG, "OpenCV decode failed for ${uriFile.name}", e)
            null
        } finally {
            rgb?.release()
            raw?.release()
            tmp?.delete()
        }
    }

    /**
     * Copy the SAF stream to cache (LibRaw wants a real path), demosaic it, and
     * return RGB. The native call also applies the file's orientation, so no EXIF
     * rotation is needed here.
     */
    private fun decodeRawFrame(
        uriFile: UriFile,
        keepDepth: Boolean,
        halfSize: Boolean,
        fixedExposure: Boolean = false,
        linear: Boolean = false
    ): Mat? {
        val extension = RawDecoder.extensionOf(uriFile.name).ifBlank { "raw" }
        var tmp: File? = null
        var decoded: Mat? = null
        return try {
            val temp = File.createTempFile("raw_", ".$extension", uriFile.context.cacheDir)
            tmp = temp
            uriFile.context.contentResolver.openInputStream(uriFile.uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            } ?: return null

            // Keep ONE decoded RAW around for the session: the DNG writer
            // re-opens it for Make/Model and capture EXIF. A rename inside
            // cache/ is free; a second copy of a 25-60 MB RAW is not.
            var decodePath = temp.absolutePath
            if (rawMetadataSourcePath == null) {
                val dir = File(uriFile.context.cacheDir, "raw_meta")
                if (dir.mkdirs() || dir.isDirectory) {
                    dir.listFiles()?.forEach { stale ->
                        if (stale.name != "source.$extension") stale.delete()
                    }
                    val stable = File(dir, "source.$extension")
                    if (temp.renameTo(stable)) {
                        tmp = null
                        decodePath = stable.absolutePath
                        rawMetadataSourcePath = decodePath
                    } else {
                        try {
                            temp.copyTo(stable, overwrite = true)
                            rawMetadataSourcePath = stable.absolutePath
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not keep RAW metadata copy for ${uriFile.name}", e)
                        }
                    }
                }
            }

            decoded = RawDecoder.decode(
                decodePath,
                keepDepth,
                halfSize,
                fixedExposure = fixedExposure,
                linear = linear
            )
            if (decoded == null || decoded.empty()) {
                Log.w(TAG, "LibRaw could not decode ${uriFile.name}")
                return null
            }

            if (decoded.channels() != 3) {
                val converted = Mat()
                val code = when (decoded.channels()) {
                    1 -> Imgproc.COLOR_GRAY2RGB
                    4 -> Imgproc.COLOR_RGBA2RGB
                    else -> {
                        Log.w(TAG, "Unsupported RAW channel count ${decoded.channels()} " +
                                "for ${uriFile.name}")
                        converted.release()
                        return null
                    }
                }
                Imgproc.cvtColor(decoded, converted, code)
                decoded.release()
                decoded = converted
            }

            usedHighBitDepth = true
            val expectedDepth = if (keepDepth) CvType.CV_16U else CvType.CV_8U
            if (decoded.depth() != expectedDepth) {
                Log.w(TAG, "RAW depth ${decoded.depth()} != expected $expectedDepth for " +
                        "${uriFile.name}; converting")
                val targetType = if (keepDepth) CvType.CV_16UC3 else CvType.CV_8UC3
                val scale = when {
                    decoded.depth() == CvType.CV_16U && !keepDepth -> 255.0 / 65535.0
                    decoded.depth() == CvType.CV_8U && keepDepth -> 257.0
                    else -> 1.0
                }
                decoded.convertTo(decoded, targetType, scale)
            }

            Log.i(TAG, "Decoded ${uriFile.name} via LibRaw " +
                    "(16-bit=$keepDepth, half=$halfSize, fixedExposure=$fixedExposure, " +
                    "${decoded.cols()}x${decoded.rows()})")
            val result = decoded
            decoded = null
            result
        } catch (e: Exception) {
            Log.w(TAG, "LibRaw decode failed for ${uriFile.name}", e)
            null
        } finally {
            decoded?.release()
            tmp?.delete()
        }
    }
    override val size: Int get() = uris.size

    override fun sessionUris(): List<UriFile> = uris
    
    // Baseline dimensions - will be set during init
    private var baselineWidth: Int = 1920
    private var baselineHeight: Int = 1080
    
    // Instruction 3: Fast resolution probing for varying resolutions
    var hasVaryingResolutions: Boolean = false
        private set

    // Initialize: Find the first valid frame to establish baseline resolution AND check for varying resolutions
    init {
        if (!skipProbing) {
            probeResolutions()
        }
    }

    /**
     * Probes the first batch of images to determine baseline resolution and detect variations.
     * We limit this to the first 100 images to prevent hanging on huge folders.
     */
    private fun probeResolutions() {
        try {
            val probeLimit = minOf(uris.size, EtaSpecs.PROBE_LIMIT)
            val verifyLimit = minOf(uris.size, EtaSpecs.VERIFY_LIMIT)
            // The header pass and the baseline verify are ONE progress range. The
            // verify's counters continue where the probe stopped, so the dialog bar
            // keeps advancing instead of starting a fresh 0..100 sweep for it.
            val probeTotal = probeLimit + verifyLimit
            var sawRaw = false
            var sawNonRaw = false
            var fastBaselineSet = false
            
            // First pass: use fast probing with inJustDecodeBounds. Camera RAW
            // headers cannot be probed by BitmapFactory, and decoding every RAW
            // just to learn its size would be very slow, so the verify pass below
            // establishes the baseline from the first decoded frame instead.
            for (i in 0 until probeLimit) {
                if (cancelCheck?.invoke() == true) return
                // Every item: at most 100 header reads, and a coarse 10-item step
                // is what made the bar move in 10% jumps.
                onProgress(i, probeTotal, "Probing resolution (${i + 1}/$probeLimit)...")
                try {
                    val uriFile = uris[i]
                    if (RawDecoder.isRawName(uriFile.name)) {
                        sawRaw = true
                        continue
                    }
                    sawNonRaw = true
                    val inputStream = uriFile.context.contentResolver.openInputStream(uriFile.uri)
                    val options = android.graphics.BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    android.graphics.BitmapFactory.decodeStream(inputStream, null, options)
                    inputStream?.close()
                    
                    if (options.outWidth <= 0 || options.outHeight <= 0) continue
                    if (!fastBaselineSet) {
                        baselineWidth = options.outWidth
                        baselineHeight = options.outHeight
                        fastBaselineSet = true
                    } else if (options.outWidth != baselineWidth || options.outHeight != baselineHeight) {
                        hasVaryingResolutions = true
                        android.util.Log.d("ImagesFramesInput", "Varying resolution detected within first $probeLimit frames")
                        break // Early exit - we found varying resolutions
                    }
                } catch (e: Exception) {
                    // Continue probing other images
                }
            }

            // A mixed RAW + JPEG/TIFF selection may still have different sensor
            // sizes. The analysis pass must normalise those, so route it through
            // the safe path rather than assuming a common baseline.
            if (sawRaw && sawNonRaw) {
                hasVaryingResolutions = true
                android.util.Log.d("ImagesFramesInput", "Mixed RAW and non-RAW selection: normalising frames")
            }
            
            // Second pass: verify baseline by loading actual first frame. The loop
            // almost always stops after ONE decode, so the counter advances by the
            // attempts actually made — reporting the full verify cap would jump the
            // bar ~9% at the very end (the cap is a bound, not a promise of work).
            var verifyAttempts = 0
            for (i in 0 until verifyLimit) {
                if (cancelCheck?.invoke() == true) return
                verifyAttempts = i + 1
                onProgress(
                    probeLimit + i, probeTotal,
                    "Verifying baseline (${i + 1}/$verifyLimit)..."
                )
                val probeFrame = getFrameRaw(i)
                if (probeFrame != null && !probeFrame.empty() && probeFrame.cols() > 0 && probeFrame.rows() > 0) {
                    baselineWidth = probeFrame.cols()
                    baselineHeight = probeFrame.rows()
                    probeFrame.release()
                    break
                }
                probeFrame?.release()
            }
            // The status keeps the "Probing" prefix so it stays in the same phase.
            onProgress(probeLimit + verifyAttempts, probeTotal, "Probing complete...")
        } catch (e: Exception) {
            android.util.Log.e("ImagesFramesInput", "Init failed, using defaults", e)
        }

        // Ensure we never have 0 dimensions
        if (baselineWidth <= 0) baselineWidth = 1920
        if (baselineHeight <= 0) baselineHeight = 1080
    }

    override var width: Int = baselineWidth
    override var height: Int = baselineHeight

    /**
     * Pixel budget for display-only preview decodes, resolved once per input.
     * See [getPreviewFrame].
     */
    private val previewMaxPixels: Long = uris.firstOrNull()?.context?.let { context ->
        if (HardwareUtils.isLowEndDevice(context)) {
            PREVIEW_MAX_PIXELS_LOW_END
        } else {
            PREVIEW_MAX_PIXELS
        }
    } ?: PREVIEW_MAX_PIXELS

    override fun firstFrame(): Mat = getFrame(0) ?: Mat()

    /**
     * Match the JPEG decoder's inSampleSize behaviour for wide-depth frames.
     * RawDecoder's half-size mode only halves, so an analysis request for 1/4 or
     * 1/8 scale still has to shrink the result (INTER_AREA, not nearest).
     */
    private fun downscaleForSample(frame: Mat, inSampleSize: Int): Mat {
        val sample = inSampleSize.coerceAtLeast(1)
        if (sample <= 1) return frame
        val targetWidth = (baselineWidth / sample).coerceAtLeast(1)
        if (frame.cols() <= targetWidth) return frame
        val targetHeight = (frame.rows().toDouble() * targetWidth / frame.cols())
            .toInt().coerceAtLeast(1)
        val small = Mat()
        return try {
            Imgproc.resize(
                frame, small,
                org.opencv.core.Size(targetWidth.toDouble(), targetHeight.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            frame.release()
            small
        } catch (e: Exception) {
            Log.w(TAG, "downscale failed for ${frame.cols()}x${frame.rows()}", e)
            small.release()
            frame
        }
    }

    /**
     * Private helper that loads image without resizing (used for dimension probing).
     *
     * `@Synchronized`: this instance is driven by two threads at once — the preview
     * playback coroutine and the render pass — and both reach OpenCV's `imread` /
     * `cvtColor` / `dropAlphaChannelNative` through here. Neither holds a shared Mat,
     * but the decode itself is not re-entrant against a Mat header that the GC
     * finalizer can free underneath it, so the decode is serialised.
     */
    @Synchronized
    private fun getFrameRaw(index: Int, inSampleSize: Int = 1): Mat? {
        if (index < 0 || index >= uris.size) return null

        // Camera RAW and 16-bit TIFF/PNG ("RAW-like") frames: BitmapFactory either
        // downconverts or cannot decode them at all, so they bypass it entirely.
        // OpenCV's Android build has libtiff/libpng; LibRaw handles the camera
        // containers. `halfSize` is the only cheap decode reduction LibRaw offers,
        // so an analysis request that asked for 1/4 scale still needs a resize.
        val wide = decodeWideDepthFrame(
            uris[index],
            keepDepth = false,
            halfSize = inSampleSize >= 2 && RawDecoder.isRawName(uris[index].name)
        )
        if (wide != null) {
            return downscaleForSample(wide, inSampleSize)
        }

        var matRGBA: Mat? = null
        var matRGB: Mat? = null
        var bitmap: android.graphics.Bitmap? = null
        var bitmapRaw: android.graphics.Bitmap? = null
        
        return try {
            val uriFile = uris[index]
            val inputStream = uriFile.context.contentResolver.openInputStream(uriFile.uri)
            
            val options = android.graphics.BitmapFactory.Options().apply {
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                this.inSampleSize = inSampleSize.coerceAtLeast(1)
            }
            bitmapRaw = android.graphics.BitmapFactory.decodeStream(inputStream, null, options)
            inputStream?.close()
            
            if (bitmapRaw == null) return null
            
            // FIX 2: Handle EXIF orientation to prevent sideways image sequences
            val exifStream = uriFile.context.contentResolver.openInputStream(uriFile.uri)
            val exif = exifStream?.let { androidx.exifinterface.media.ExifInterface(it) }
            exifStream?.close()
            
            val orientation = exif?.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
            val rotationDegrees = when (orientation) {
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            
            bitmap = if (rotationDegrees != 0f) {
                val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees) }
                val rotated = android.graphics.Bitmap.createBitmap(bitmapRaw, 0, 0, bitmapRaw.width, bitmapRaw.height, matrix, true)
                bitmapRaw.recycle()
                rotated
            } else {
                bitmapRaw
            }

            matRGBA = Mat()
            org.opencv.android.Utils.bitmapToMat(bitmap, matRGBA)
            bitmap.recycle()
            bitmap = null

            matRGB = Mat()
            com.dan.timelapse.images.ImageTools.dropAlphaChannel(matRGBA, matRGB)
            
            val result = matRGB
            matRGB = null 
            result
        } catch (e: Exception) {
            null
        } finally {
            matRGBA?.release()
            matRGB?.release()
            bitmap?.recycle()
            bitmapRaw?.recycle()
        }
    }

    @Synchronized
    override fun getFrame(index: Int): Mat? {
        val rawFrame = getFrameRaw(index) ?: return null
        
        // 1. Drop corrupted frames safely to prevent downstream math errors
        if (rawFrame.empty() || rawFrame.cols() <= 0 || rawFrame.rows() <= 0) {
            rawFrame.release()
            return null
        }

        // 2. Check if Fill mode is enabled
        val isFillMode = model.isZoomToFill.value ?: false
        
        // 3. If the frame already matches the baseline, it needs no resize.
        if (rawFrame.cols() == baselineWidth && rawFrame.rows() == baselineHeight) {
            return rawFrame
        }
        
        // 4. Implement Fill (Center Crop) or Fit (Letterbox/Pad)
        var resultMat: Mat? = null
        var tempMat: Mat? = null
        
        return try {
            if (isFillMode) {
                // FILL MODE: Scale so smallest dimension matches, crop excess
                // Calculate scale to fit width or height (whichever is larger)
                val scale = maxOf(
                    baselineWidth.toFloat() / rawFrame.cols(),
                    baselineHeight.toFloat() / rawFrame.rows()
                )
                val scaledW = (rawFrame.cols() * scale).toInt()
                val scaledH = (rawFrame.rows() * scale).toInt()
                
                tempMat = Mat()
                org.opencv.imgproc.Imgproc.resize(rawFrame, tempMat, 
                    org.opencv.core.Size(scaledW.toDouble(), scaledH.toDouble()))
                
                // Crop center to target dimensions
                val x = ((scaledW - baselineWidth) / 2).coerceAtLeast(0)
                val y = ((scaledH - baselineHeight) / 2).coerceAtLeast(0)
                val rect = org.opencv.core.Rect(x, y, 
                    baselineWidth.coerceAtMost(scaledW - x), 
                    baselineHeight.coerceAtMost(scaledH - y))
                resultMat = tempMat.submat(rect)
                tempMat.release()
                tempMat = null
            } else {
                // FIT MODE: Scale so largest dimension fits, pad with black
                // Calculate scale to fit width or height (whichever is smaller)
                val scale = minOf(
                    baselineWidth.toFloat() / rawFrame.cols(),
                    baselineHeight.toFloat() / rawFrame.rows()
                )
                val scaledW = (rawFrame.cols() * scale).toInt()
                val scaledH = (rawFrame.rows() * scale).toInt()
                
                tempMat = Mat()
                org.opencv.imgproc.Imgproc.resize(rawFrame, tempMat,
                    org.opencv.core.Size(scaledW.toDouble(), scaledH.toDouble()))
                
                // Create target sized mat with black padding
                resultMat = Mat(baselineHeight, baselineWidth, rawFrame.type(), 
                    org.opencv.core.Scalar(0.0, 0.0, 0.0))
                
                // Copy scaled image to center
                val x = ((baselineWidth - scaledW) / 2).coerceAtLeast(0)
                val y = ((baselineHeight - scaledH) / 2).coerceAtLeast(0)
                val roi = resultMat.submat(y, y + scaledH, x, x + scaledW)
                tempMat.copyTo(roi)
                roi.release()
                tempMat.release()
                tempMat = null
            }
            
            resultMat
        } catch (e: Exception) {
            android.util.Log.e("ImagesFramesInput", "Fill/Fit failed for frame $index", e)
            tempMat?.release()
            resultMat?.release()
            null
        } finally {
            rawFrame.release()
        }
    }

    /**
     * Display-only decode for the preview canvas.
     *
     * Decodes with a power-of-two [android.graphics.BitmapFactory.Options.inSampleSize]
     * so a sensor-resolution still does not allocate its full ARGB bitmap and an
     * equally large RGBA Mat just to be shown on a ~1 MP canvas. The render, export,
     * frame-picker and MFSR paths keep using [getFrame] at full resolution.
     */
    override fun getPreviewFrame(index: Int): Mat? {
        if (index < 0 || index >= uris.size) return null
        // Mixed-resolution folders are normalised to the baseline box by getFrame();
        // a sampled raw decode would bypass that normalisation. Keep them on the
        // consistent (and rare) full path.
        if (hasVaryingResolutions) return getFrame(index)

        val w = baselineWidth.coerceAtLeast(1)
        val h = baselineHeight.coerceAtLeast(1)
        var sample = 1
        while ((w / sample).toLong() * (h / sample) > previewMaxPixels && sample < 32) {
            sample *= 2
        }
        if (sample == 1) return getFrame(index)
        return getFrameRaw(index, sample)
    }

    /**
     * Linear fixed-exposure preview for star detection.
     *
     * The normal preview follows the user's display path (auto-bright sRGB). That
     * is the wrong input for a star detector: on a city/light-pollution sky the
     * auto-bright lifts the sky so far that the stars no longer clear a robust
     * threshold. This decodes RAW with gamma (1,1) and no_auto_bright, half size.
     * Non-RAW sources keep the display preview.
     */
    @Synchronized
    override fun getStarPreviewFrame(index: Int): Mat? {
        if (index < 0 || index >= uris.size) return null
        val uriFile = uris[index]
        if (!RawDecoder.isRawName(uriFile.name)) return getPreviewFrame(index)
        val mat = decodeWideDepthFrame(
            uriFile,
            keepDepth = false,
            halfSize = true,
            fixedExposure = true,
            linear = true
        ) ?: return null
        if (mat.depth() == CvType.CV_8U && mat.channels() == 3) return mat
        val out = Mat()
        try {
            val scale = if (mat.depth() == CvType.CV_16U) 255.0 / 65535.0 else 255.0
            mat.convertTo(out, CvType.CV_8UC3, scale)
            return out
        } finally {
            mat.release()
        }
    }

    /**
     * Analysis pass: decode at 1/2, 1/4, ... scale directly in the JPEG decoder.
     * Decoding a 12 MP JPEG at quarter scale costs a fraction of a full decode,
     * which is what makes the two-pass render affordable for image sequences.
     */
    override fun forEachAnalysisFrame(start: Int, targetWidth: Int, step: Int, callback: (Int, Mat) -> Boolean) {
        // Mixed-resolution folders: the render pass normalises every frame to the
        // baseline box (fill/fit), but this fast path used to analyse raw frames at
        // their own sizes. Deltas then lived in different pixel spaces, and OpenCV
        // asserts when the frame size changes under the tracker. Correctness wins.
        if (hasVaryingResolutions) {
            super.forEachAnalysisFrame(start, targetWidth, step, callback)
            return
        }
        val stride = step.coerceAtLeast(1)
        var sample = 1
        val base = baselineWidth.coerceAtLeast(1)
        while (base / (sample * 2) >= targetWidth) sample *= 2

        var counter = start
        var fastPathWidth = -1
        var fastPathHeight = -1
        while (counter < size) {
            val frame = getFrameRaw(counter, sample)
            if (frame == null) {
                // Deliberately break instead of skipping: buildRenderPlan() stores one
                // warp per RENDERED frame and pass 2 keys it by ordinal, so dropping a
                // frame here would shift every later warp onto the wrong frame. Stopping
                // early only loses the tail, which pass 2 falls back to identity for.
                Log.w(TAG, "Analysis stopped at frame $counter of $size (decode failed)")
                break
            }
            // Lazy size guard: probeResolutions() cannot read RAW headers, so an all-RAW
            // folder with differing sensor sizes is not flagged hasVaryingResolutions.
            // The tracker asserts when a Mat changes size mid-walk, so the first frame
            // whose decoded dimensions differ from the first analysis frame switches the
            // rest of the walk onto the normalising slow path. The expected size is
            // learned, not computed, so decoder rounding cannot trigger it.
            val frameW = frame.cols()
            val frameH = frame.rows()
            if (fastPathWidth < 0) {
                fastPathWidth = frameW
                fastPathHeight = frameH
            } else if (frameW != fastPathWidth || frameH != fastPathHeight) {
                frame.release()
                Log.w(
                    TAG,
                    "Analysis fast path saw ${frameW}x$frameH at frame $counter, " +
                            "expected ${fastPathWidth}x$fastPathHeight; normalising the rest"
                )
                super.forEachAnalysisFrame(counter, targetWidth, stride, callback)
                return
            }
            try {
                if (!callback(counter, frame)) break
            } finally {
                frame.release()
            }
            // Same stride as the render pass: an undecodable frame that pass 2
            // never visits must not stop the analysis here.
            counter += stride
        }
    }

    override fun forEachFrame(start: Int, step: Int, progress: (Int, Int) -> Unit, callback: (Int, Int, Mat) -> Boolean) {
        forEachFrameInternal(start, step, progress, callback) { index -> getFrame(index) }
    }

    /**
     * Render-loop walk with the output-sized decode. See [getRenderFrame].
     */
    override fun forEachRenderFrame(
        start: Int,
        step: Int,
        targetWidth: Int,
        targetHeight: Int,
        progress: (Int, Int) -> Unit,
        callback: (Int, Int, Mat) -> Boolean
    ) {
        val sample = if (hasVaryingResolutions) 1 else renderSample(targetWidth, targetHeight)
        Log.d(
            TAG,
            "Render decode: ${baselineWidth}x$baselineHeight at 1/$sample " +
                    "for target ${targetWidth}x$targetHeight" +
                    if (hasVaryingResolutions) " (mixed resolutions: full path)" else ""
        )

        // A frame whose decoded size differs from the first render frame would
        // break the stacking filters (they add per-pixel) and the stabilization
        // ordinals. probeResolutions() only inspects the first 100 files, so an
        // outlier beyond that can slip through. Normalise it to the baseline box
        // and scale that box to the expected render size.
        var expectedWidth = -1
        var expectedHeight = -1
        forEachFrameInternal(start, step, progress, callback) { index ->
            val frame = getRenderFrame(index, targetWidth, targetHeight) ?: return@forEachFrameInternal null
            if (expectedWidth < 0) {
                expectedWidth = frame.cols()
                expectedHeight = frame.rows()
                frame
            } else if (frame.cols() != expectedWidth || frame.rows() != expectedHeight) {
                val decodedW = frame.cols()
                val decodedH = frame.rows()
                frame.release()
                Log.w(
                    TAG,
                    "Render frame $index was ${decodedW}x$decodedH, expected " +
                            "${expectedWidth}x$expectedHeight; normalising"
                )
                val full = getFrame(index) ?: return@forEachFrameInternal null
                val small = Mat()
                try {
                    Imgproc.resize(
                        full, small,
                        org.opencv.core.Size(expectedWidth.toDouble(), expectedHeight.toDouble()),
                        0.0, 0.0,
                        if (full.cols() > expectedWidth) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
                    )
                    small
                } catch (e: Exception) {
                    Log.w(TAG, "normalise failed for render frame $index", e)
                    small.release()
                    null
                } finally {
                    full.release()
                }
            } else {
                frame
            }
        }
    }

    /**
     * Sampled decode for the video render, so the per-frame transient is sized by
     * the output instead of by the sensor. Mixed-resolution folders keep the full
     * baseline fill/fit path; RAW and wide-depth frames are handled by
     * [getFrameRaw].
     *
     * [targetWidth]/[targetHeight] are in source orientation (the caller swaps
     * them for a 90/270 degree Transform rotation).
     */
    override fun getRenderFrame(index: Int, targetWidth: Int, targetHeight: Int): Mat? {
        if (index < 0 || index >= uris.size) return null
        if (hasVaryingResolutions) return getFrame(index)
        val sample = renderSample(targetWidth, targetHeight)
        if (sample <= 1) return getFrame(index)
        return getFrameRaw(index, sample)
    }

    /**
     * Largest power-of-two JPEG decoder sample that still covers the render
     * target, so pass 2 never upscales. On a 21.4 MP folder rendered at 1440p it
     * picks 2x (2672x2004), which keeps headroom for the stabilization crop while
     * cutting the per-frame Bitmap from 85.7 MB to 21.4 MB. See [DecodeScale].
     */
    private fun renderSample(targetWidth: Int, targetHeight: Int): Int = DecodeScale.sampleCovering(
        baselineWidth, baselineHeight, targetWidth, targetHeight
    )

    private fun forEachFrameInternal(
        start: Int,
        step: Int,
        progress: (Int, Int) -> Unit,
        callback: (Int, Int, Mat) -> Boolean,
        decode: (Int) -> Mat?
    ) {
        val stride = step.coerceAtLeast(1)
        var counter = start
        val totalFramesToProcess = (size - start).coerceAtLeast(0)
        var skipped = 0
        var consecutiveFailures = 0
        while (counter < size) {
            val frame = decode(counter)
            if (frame == null) {
                // ONE unreadable frame must not cancel the render. This used to be
                // `?: break`, so a single transient CvException in the decoder aborted
                // the whole sequence before frame 0 and the user got "Processing
                // Failed" with no output at all. Skip it, say so, and keep going.
                skipped++
                consecutiveFailures++
                Log.w(TAG, "Skipping undecodable frame $counter of $size " +
                        "(skipped=$skipped, consecutive=$consecutiveFailures)")
                if (consecutiveFailures >= MAX_CONSECUTIVE_DECODE_FAILURES) {
                    Log.e(TAG, "Stopping sequence walk: $consecutiveFailures consecutive " +
                            "frames failed to decode (delivered ${counter - start - skipped})")
                    break
                }
                // Keep the stride alignment: a failure must not shift every later
                // frame's sampling phase.
                counter += stride
                continue
            }
            consecutiveFailures = 0

            // FIX: Wrap in try/finally to guarantee memory cleanup even if callback throws
            try {
                progress(counter - start, totalFramesToProcess)
                val continueProcessing = callback(counter, size, frame)
                if (!continueProcessing) break
            } finally {
                frame.release() // Mandatory memory cleanup
            }
            
            // Input speed: an undecoded frame frame cannot fail, so this is the
            // only place a real render-time saving exists for photo sequences.
            counter += stride
        }
        if (skipped > 0) {
            Log.w(TAG, "forEachFrame finished with $skipped undecodable frame(s) skipped " +
                    "out of ${size - start}")
        }
    }

    override fun release() {
        // No persistent mats to release
    }
}
