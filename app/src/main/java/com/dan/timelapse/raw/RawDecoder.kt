package com.dan.timelapse.raw

import android.util.Log
import org.opencv.core.Mat

/**
 * JNI bridge to LibRaw (vendored in app/src/main/cpp/libraw).
 *
 * The native library "timelapse" is loaded by TimeLapseApp.onCreate(); this object
 * deliberately has no static initializer so plain JVM unit tests can use the pure
 * extension rules without loading OpenCV or the native library.
 */
object RawDecoder {

    private const val TAG = "RawDecoder"

    /**
     * Camera RAW containers LibRaw 0.21 understands. Extension matching is used
     * because Android providers are inconsistent with MIME types: a DNG is often
     * declared as image/x-adobe-dng, sometimes image/dng, sometimes a generic image
     * wildcard, and some cloud providers return application/octet-stream.
     */
    val EXTENSIONS: Set<String> = setOf(
        "dng", "cr2", "cr3", "nef", "nrw", "arw", "sr2", "srf", "orf", "rw2",
        "raf", "pef", "ptx", "dcr", "kdc", "mrw", "x3f", "3fr", "erf", "mef",
        "mos", "iiq", "rwl", "raw", "r3d", "gpr", "srw", "mdc", "crw"
    )

    private val RAW_MIME_HINTS = setOf(
        "image/x-adobe-dng", "image/dng", "image/x-dng",
        "image/x-canon-cr2", "image/x-canon-cr3", "image/x-canon-crw",
        "image/x-nikon-nef", "image/x-nikon-nrw", "image/x-sony-arw",
        "image/x-sony-sr2", "image/x-sony-srf", "image/x-olympus-orf",
        "image/x-panasonic-rw2", "image/x-panasonic-raw", "image/x-fuji-raf",
        "image/x-pentax-pef", "image/x-pentax-raw", "image/x-sigma-x3f",
        "image/raw", "image/x-raw"
    )

    fun extensionOf(name: String?): String =
        name?.substringAfterLast('.', "")?.lowercase() ?: ""

    fun isRawName(name: String?): Boolean = extensionOf(name) in EXTENSIONS

    fun isRawMime(mime: String?): Boolean {
        val m = mime?.trim()?.lowercase() ?: return false
        if (m in RAW_MIME_HINTS) return true
        if (!m.startsWith("image/")) return false
        // Providers spell the subtype several ways: image/x-canon-cr2,
        // image/x.dng, image/cr3. The last dash- or dot-separated token is
        // the format extension, so compare it against the decoder's list.
        val subtype = m.removePrefix("image/")
        return subtype.substringAfterLast('-') in EXTENSIONS ||
            subtype.substringAfterLast('.') in EXTENSIONS
    }

    data class Probe(
        val width: Int,
        val height: Int,
        val flip: Int,
        val colors: Int,
        val bitsPerSample: Int,
        val sensorColors: Int
    )

    /** Header-only probe; does not unpack or demosaic, so it is cheap. */
    fun probe(path: String): Probe? {
        val values = try {
            nativeProbe(path)
        } catch (e: Throwable) {
            Log.w(TAG, "probe failed for $path", e)
            null
        } ?: return null
        if (values.size < 6) return null
        return Probe(values[0], values[1], values[2], values[3], values[4], values[5])
    }

    /**
     * Demosaic [path] into a new RGB Mat.
     *
     * [keepDepth] == true returns CV_16UC3; false returns CV_8UC3. [halfSize]
     * halves the linear dimensions in the decoder (analysis previews only).
     *
     * [fixedExposure] disables LibRaw's per-frame auto-bright. The 16-bit Light
     * Trails still stack uses it so every frame is developed on the same scale;
     * otherwise a darker frame is brightened more than a hazy one and wins the
     * `Core.max` with its sky noise. White balance is still as-shot, so lock WB
     * in the camera app for a sequence.
     */
    fun decode(
        path: String,
        keepDepth: Boolean,
        halfSize: Boolean = false,
        fixedExposure: Boolean = false,
        linear: Boolean = false
    ): Mat? {
        val mat = Mat()
        val error = try {
            nativeDecode(path, mat.nativeObj, keepDepth, halfSize, fixedExposure, linear)
        } catch (e: Throwable) {
            Log.w(TAG, "decode failed for $path", e)
            mat.release()
            return null
        }
        if (error != null || mat.empty()) {
            if (error != null) Log.w(TAG, "decode failed for $path: $error")
            mat.release()
            return null
        }
        return mat
    }

    /**
     * Camera-space colour information for the deep-sky stack.
     *
     * [wb] holds the as-shot white-balance gains (R, G, B) and [matrix] the
     * row-major camera -> linear sRGB 3x3 matrix. The star stack decodes camera
     * RAW in camera RGB with unit gains, averages N frames, and applies these
     * ONCE to the result. Applying them per frame (LibRaw's default) multiplies
     * single-frame noise by ~2-3x and is why warm pixels became colour speckle.
     */
    class CameraColor(val wb: FloatArray, val matrix: FloatArray)

    /**
     * Read [CameraColor] from a RAW header. Header-only: no unpack, no demosaic,
     * so this is cheap and can run on the render thread. Returns null for a file
     * LibRaw cannot identify or one without usable WB/matrix values.
     */
    fun colorInfo(path: String): CameraColor? {
        val values = try {
            nativeColorInfo(path)
        } catch (e: Throwable) {
            Log.w(TAG, "colorInfo failed for $path", e)
            null
        } ?: return null
        if (values.size < 13) return null
        val wb = floatArrayOf(values[0], values[1], values[2])
        if (wb.any { !it.isFinite() || it <= 0f }) return null
        val matrix = FloatArray(9) { values[4 + it] }
        if (matrix.any { !it.isFinite() }) return null
        return CameraColor(wb, matrix)
    }

    /**
     * Write [mat] as an uncompressed 16-bit linear DNG. The Mat may be CV_8UC3
     * or CV_16UC3, BGR channel order (the app's render output). Returns null on
     * success or a human-readable error.
     *
     * [sourceRawPath] is optional. When it points at the source camera RAW, the
     * DNG also carries the camera's Make/Model and the capture EXIF/XMP.
     */
    fun writeDng(path: String, mat: Mat, sourceRawPath: String? = null): String? = try {
        nativeWriteDng(path, mat.nativeObj, sourceRawPath ?: "")
    } catch (e: Throwable) {
        Log.w(TAG, "writeDng failed for $path", e)
        e.message ?: e.javaClass.simpleName
    }

    private external fun nativeProbe(path: String): IntArray?
    private external fun nativeColorInfo(path: String): FloatArray?
    private external fun nativeDecode(
        path: String,
        matAddr: Long,
        keepDepth16: Boolean,
        halfSize: Boolean,
        fixedExposure: Boolean,
        linear: Boolean
    ): String?
    private external fun nativeWriteDng(
        path: String,
        matAddr: Long,
        sourceRawPath: String
    ): String?
}
