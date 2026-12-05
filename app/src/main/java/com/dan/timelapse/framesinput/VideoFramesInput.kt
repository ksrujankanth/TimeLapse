package com.dan.timelapse.framesinput

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.dan.timelapse.utils.UriFile
import com.dan.timelapse.utils.VideoContainerInfo
import com.dan.timelapse.utils.VideoContainerProbe
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.videoio.VideoCapture
import org.opencv.videoio.Videoio
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.roundToInt

class VideoFramesInput(private val _uriFile: UriFile) : FramesInput() {
    companion object {
        private const val TAG = "VideoFramesInput"

        /**
         * Absolute last resort. Only reached when the retriever, OpenCV, the container
         * probe AND duration*fps all failed (a truncated/empty file). It is not a valid
         * frame count: `forEachFrame` stops at `_size`, so a wrong value here truncates
         * the clip instead of raising an error. Keep it last.
         */
        private const val ASSUMED_FRAME_COUNT = 100

        private const val FALLBACK_FPS = 30
    }

    // V3.0 Architecture: The Temp File Bridge
    private var tempFile: File? = null

    private var _fps: Int = 0
    private var _width: Int = 0
    private var _height: Int = 0
    private var _size: Int = 0
    private var _rotation: Int = 0
    private var _durationMs: Long = 0L
    private val _name: String

    init {
        _name = _uriFile.name

        // 1. Create the Temp File Bridge immediately
        tempFile = File(_uriFile.context.cacheDir, "vid_${UUID.randomUUID()}.mp4")
        copyToTempFile()
        // Log whether the file actually exists (handles silent null-inputStream case)
        if (tempFile?.exists() == true && (tempFile?.length() ?: 0L) > 0L) {
            Log.d(TAG, "Temp file created at: ${tempFile?.absolutePath}")
        } else {
            Log.w(TAG, "Temp file missing after init — will retry on first VideoCapture open")
        }

        // 2. Extract Metadata natively (fast path for regular MP4s)
        val retriever = MediaMetadataRetriever()
        var durationMs = 0L
        var declaredFps = 0f
        try {
            retriever.setDataSource(_uriFile.context, _uriFile.uri)
            _rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            _width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
            _height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
            _size = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

            // Only camera-written files carry a capture frame rate. For everything else
            // the old code fell straight to 30 fps, so a 25 fps download played fast and
            // its frame <-> millisecond trim mapping was wrong.
            declaredFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull() ?: 0f
        } catch (e: Exception) {
            Log.e(TAG, "Metadata extraction failed", e)
        } finally {
            retriever.release()
        }

        var sizeSource = if (_size > 0) "metadata" else "unknown"
        if (declaredFps > 0f) _fps = declaredFps.roundToInt().coerceAtLeast(1)
        // A rate from the file's own capture metadata is trusted over any estimate.
        val fpsFromMetadata = declaredFps > 0f

        // 3. OpenCV probe: frame count, and the real frame rate when the container
        //    does not declare one.
        if (_size <= 0 || _fps <= 0) {
            val testCapture = openVideoCapture()
            if (testCapture.isOpened) {
                if (_size <= 0) {
                    val count = testCapture.get(Videoio.CAP_PROP_FRAME_COUNT)
                    if (count.isFinite() && count > 0.0) {
                        _size = count.roundToInt()
                        sizeSource = "opencv"
                    }
                }

                if (_fps <= 0) {
                    val realFps = testCapture.get(Videoio.CAP_PROP_FPS)
                    if (realFps.isFinite() && realFps > 0.0) {
                        _fps = realFps.roundToInt().coerceAtLeast(1)
                    }
                }
                testCapture.release()
            }
        }

        // 4. Fragmented MP4: an fMP4 keeps its samples in moof/trun boxes and leaves the
        //    moov sample table empty, so both probes above legitimately report nothing.
        //    MediaExtractor understands the fragments; walking the packet headers does
        //    not decode pixels, it just counts samples.
        if (_size <= 0 || _fps <= 0 || durationMs <= 0L) {
            val probe = probeContainer()
            if (probe != null) {
                if (_size <= 0 && probe.frameCount > 0) {
                    _size = probe.frameCount
                    sizeSource = "extractor-samples"
                }
                // The decoder's CAP_PROP_FPS is derived from the very sample table that
                // is empty in an fMP4; it reported 124 fps for this 25 fps clip. A rate
                // declared by the container (or measured from its sample timestamps)
                // wins unless the file itself stated a capture rate.
                if (!fpsFromMetadata && probe.frameRate > 0) _fps = probe.frameRate
                if (durationMs <= 0L) durationMs = probe.durationMs
                if (_width <= 0) _width = probe.width
                if (_height <= 0) _height = probe.height
            }
        }

        // 5. Duration x fps, for containers that report a length but no sample table.
        //    Set the default rate first so an unknown fps still yields an estimate
        //    instead of dropping to the blind 100.
        if (_fps <= 0) _fps = FALLBACK_FPS
        if (_size <= 0 && durationMs > 0L) {
            _size = ((durationMs / 1000.0) * _fps).roundToInt()
            sizeSource = "duration*fps"
        }

        // 6. Absolute last resort.
        if (_size <= 0) {
            _size = ASSUMED_FRAME_COUNT
            sizeSource = "fallback-$ASSUMED_FRAME_COUNT"
        }
        _durationMs = durationMs
        Log.d(
            TAG,
            "Initialized: ${_width}x${_height}, size=$_size ($sizeSource), " +
                    "fps=$_fps, durationMs=$durationMs, rotation=$_rotation"
        )
    }

    override val fps: Int get() = _fps
    override val name: String get() = _name
    override val durationMs: Long get() = _durationMs
    override var width: Int = if (_rotation == 90 || _rotation == 270) _height else _width
    override var height: Int = if (_rotation == 90 || _rotation == 270) _width else _height
    override val videoUri: Uri get() = _uriFile.uri
    override val size: Int get() = _size

    private fun copyToTempFile() {
        val file = tempFile ?: return
        try {
            _uriFile.context.contentResolver.openInputStream(_uriFile.uri)?.use { input ->
                FileOutputStream(file).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy to temp file", e)
        }
    }

    private fun ensureTempFile(): Boolean {
        val file = tempFile ?: return false
        // Fast path: file already exists and has content
        if (file.exists() && file.length() > 0L) return true
        // Slow path: re-copy from original URI
        Log.w(TAG, "Temp file missing or empty, re-copying from original URI")
        copyToTempFile()
        val ok = file.exists() && file.length() > 0L
        if (!ok) Log.e(TAG, "Temp file still missing after re-copy")
        return ok
    }

    /**
     * Header-only container probe, used when the retriever/OpenCV cannot report a
     * frame count. Shared with MFSR's VideoFrameSource so the fragmented-MP4 rules
     * live in one place (`utils/VideoContainerProbe`).
     */
    private fun probeContainer(): VideoContainerInfo? {
        val path = tempFile?.absolutePath ?: return null
        if (!ensureTempFile()) return null
        return VideoContainerProbe.probe(path)
    }

    private fun openVideoCapture(): VideoCapture {
        val path = tempFile?.absolutePath ?: return VideoCapture()

        // Ensure the temp file exists before trying VideoCapture
        if (!ensureTempFile()) {
            Log.e(TAG, "Cannot open VideoCapture — temp file unavailable")
            return VideoCapture()
        }

        // Priority 1: Hardware-accelerated CAP_ANDROID decoding
        var cap = VideoCapture(path, Videoio.CAP_ANDROID)
        if (cap.isOpened) {
            Log.d(TAG, "Opened via CAP_ANDROID: $path")
            return cap
        }
        cap.release()

        // Priority 2: Standard decoding fallback
        cap = VideoCapture(path, Videoio.CAP_ANY)
        if (cap.isOpened) {
            Log.d(TAG, "Opened via CAP_ANY: $path")
            return cap
        }
        cap.release()

        Log.e(TAG, "Failed to open VideoCapture for path: $path")
        return VideoCapture()
    }

    override fun firstFrame(): Mat {
        return getFrame(0) ?: Mat()
    }

    override fun forEachFrame(start: Int, step: Int, progress: (Int, Int) -> Unit, callback: (Int, Int, Mat) -> Boolean) {
        val videoCapture = openVideoCapture()
        if (!videoCapture.isOpened) {
            Log.e(TAG, "forEachFrame: Failed to open video capture.")
            return
        }
        val stride = step.coerceAtLeast(1)

        try {
            videoCapture.set(Videoio.CAP_PROP_CONVERT_RGB, 1.0)
            if (start > 0) {
                videoCapture.set(Videoio.CAP_PROP_POS_FRAMES, start.toDouble())
                
                // Fix 1: Fast-forward to exact start frame (keyframe trap)
                var currentPos = videoCapture.get(Videoio.CAP_PROP_POS_FRAMES).toInt()
                while (currentPos < start) {
                    if (!videoCapture.grab()) break
                    currentPos++
                }
            }

            var counter = start
            val totalFramesToProcess = (_size - start).coerceAtLeast(0)
            while (counter < _size) {

                // Input speed: advance the decoder without colour-converting and
                // copying the frame. read() is grab() + retrieve(), so dropping
                // the retrieve makes a 60x timelapse far cheaper than decoding
                // every source frame and throwing 59 of them away. The 1 ms
                // throttle stays on DELIVERED frames only, otherwise it alone
                // would cost one second per 1000 skipped source frames.
                if (stride > 1 && (counter - start) % stride != 0) {
                    videoCapture.grab()
                    counter++
                    continue
                }

                try { Thread.sleep(1) } catch (_: InterruptedException) {}
                
                val rawFrame = Mat()
                try {
                    if (!videoCapture.read(rawFrame) || rawFrame.empty()) {
                        // Skip corrupted frames but keep the loop alive to fulfill the required frame count
                        counter++ // Still increment to keep position accurate
                        continue
                    }

                    val processedFrame = Mat()
                    try {
                        when (_rotation) {
                            90 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_90_CLOCKWISE)
                            180 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_180)
                            270 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_90_COUNTERCLOCKWISE)
                            else -> rawFrame.copyTo(processedFrame)
                        }

                        progress(counter - start, totalFramesToProcess)
                        if (!callback(counter, _size, processedFrame)) break
                    } finally {
                        processedFrame.release()
                    }
                } finally {
                    rawFrame.release()
                }
                counter++
            }
        } finally {
            videoCapture.release()
        }
    }

    override fun getFrame(index: Int): Mat? {
        val videoCapture = openVideoCapture()
        return try {
            videoCapture.set(Videoio.CAP_PROP_CONVERT_RGB, 1.0)
            videoCapture.set(Videoio.CAP_PROP_POS_FRAMES, index.toDouble())

            // Fix 1: Check where the decoder actually landed (keyframe trap)
            var currentPos = videoCapture.get(Videoio.CAP_PROP_POS_FRAMES).toInt()

            // Fast-forward silently until we hit the exact requested index
            while (currentPos < index) {
                if (!videoCapture.grab()) break
                currentPos++
            }

            val rawFrame = Mat()
            if (!videoCapture.read(rawFrame) || rawFrame.empty()) {
                rawFrame.release()
                null
            } else {
                val processedFrame = Mat()
                when (_rotation) {
                    90 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_90_CLOCKWISE)
                    180 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_180)
                    270 -> Core.rotate(rawFrame, processedFrame, Core.ROTATE_90_COUNTERCLOCKWISE)
                    else -> rawFrame.copyTo(processedFrame)
                }
                rawFrame.release()
                processedFrame
            }
        } finally {
            videoCapture.release()
        }
    }

    override fun release() {
        tempFile?.let {
            if (it.exists()) it.delete()
        }
    }
}
