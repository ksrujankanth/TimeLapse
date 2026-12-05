package com.dan.timelapse.output

/**
 * Output format for still images (Super Resolution and the Finish screen's
 * full-res still). Video output is always MP4 and is not affected.
 *
 * DNG is a 16-bit *linear* RGB DNG: it preserves the full rendered result
 * (including MFSR's above-Nyquist detail) and opens as a high-bit-depth image
 * in Photoshop/Lightroom, darktable, RawTherapee and other DNG-aware editors.
 * It is already demosaiced, so RAW-only tools deliberately remain unavailable;
 * the app does not pretend to write a camera sensor mosaic.
 *
 * TIFF and PNG preserve 16 bits losslessly; JPEG is 8-bit.
 */
enum class ImageOutputFormat(
    val prefKey: String,
    val extension: String,
    val mimeType: String,
    val label: String
) {
    AUTO("auto", "", "", "Auto"),
    DNG("dng", "dng", "image/x-adobe-dng", "DNG (Linear RGB)"),
    TIFF("tiff", "tif", "image/tiff", "TIFF (16-bit)"),
    PNG("png", "png", "image/png", "PNG"),
    JPEG("jpeg", "jpg", "image/jpeg", "JPEG");

    val isLossless: Boolean get() = this == DNG || this == TIFF || this == PNG

    companion object {
        fun fromPref(value: String?): ImageOutputFormat =
            entries.firstOrNull { it.prefKey == value?.trim()?.lowercase() } ?: AUTO

        fun fromExtension(extension: String?): ImageOutputFormat? {
            return when (extension?.trim()?.lowercase()) {
                "dng" -> DNG
                "tif", "tiff" -> TIFF
                "png" -> PNG
                "jpg", "jpeg" -> JPEG
                else -> null
            }
        }
    }
}

/** Pure decision rules, kept out of the ViewModel so they are JVM-testable. */
object ImageFormatRules {

    /**
     * Resolve AUTO against the source:
     *   camera RAW -> DNG (the "RAW in, high-bit-depth out" default)
     *   16-bit TIFF/PNG -> PNG (the behaviour this app shipped before format choice)
     *   anything else -> JPEG
     */
    fun resolve(
        requested: ImageOutputFormat,
        sourceIsRaw: Boolean,
        sourceIsHighBitDepth: Boolean
    ): ImageOutputFormat = when {
        requested != ImageOutputFormat.AUTO -> requested
        sourceIsRaw -> ImageOutputFormat.DNG
        sourceIsHighBitDepth -> ImageOutputFormat.PNG
        else -> ImageOutputFormat.JPEG
    }

    /** Extension for a MediaStore row; DNG uses Adobe's registered MIME. */
    fun mimeForExtension(extension: String?): String =
        ImageOutputFormat.fromExtension(extension)?.mimeType ?: "image/jpeg"

    /**
     * Save-format memory is per source kind. A photographer who wants DNG for
     * camera RAW should not have that choice forced on their phone JPEG batch,
     * and a JPEG preference must not silently downgrade the next RAW render.
     */
    fun preferenceKey(sourceIsRaw: Boolean): String =
        if (sourceIsRaw) "image_output_format_raw" else "image_output_format_standard"
}
