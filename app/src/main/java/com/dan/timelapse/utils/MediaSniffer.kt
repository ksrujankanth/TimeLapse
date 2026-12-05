package com.dan.timelapse.utils

/**
 * Identifies a shared file by its first bytes.
 *
 * Why this exists: a share is only as good as the sender's MIME type. Some cloud providers
 * (Google Drive, and Photos for some item classes) declare `application/octet-stream` or a
 * star/star wildcard and answer `getType()` with the same, so a MIME-only router drops the
 * share even though the bytes are a perfectly good JPEG. Sniffing the header costs one small
 * read and turns "app appears in the share sheet and does nothing" into a load.
 *
 * This also recognises camera RAW containers. DNG is a TIFF, so a plain TIFF header is not
 * enough: the DNGVersion tag contains the ASCII text "DNG" in the first IFD. CR2/ORF/RW2/
 * RAF/X3F/CR3 have their own magic.
 *
 * Pure Kotlin on purpose: unit-tested on the JVM with header fixtures.
 */
object MediaSniffer {

    enum class Kind { IMAGE, VIDEO }

    data class Detection(val kind: Kind, val extension: String)

    /** Detect from a header buffer. [len] may be shorter than the array. */
    fun detect(bytes: ByteArray, len: Int = bytes.size): Detection? {
        fun at(i: Int): Int = if (i < len) bytes[i].toInt() and 0xFF else -1
        fun tag(offset: Int, text: String): Boolean {
            if (len < offset + text.length) return false
            for (i in text.indices) {
                if (at(offset + i) != text[i].code) return false
            }
            return true
        }
        fun contains(text: String, from: Int = 0): Boolean {
            val target = text.toByteArray(Charsets.US_ASCII)
            if (target.isEmpty() || len < target.size) return false
            var i = from
            while (i <= len - target.size) {
                var match = true
                for (j in target.indices) {
                    if (at(i + j) != (target[j].toInt() and 0xFF)) {
                        match = false
                        break
                    }
                }
                if (match) return true
                i++
            }
            return false
        }

        // Camera RAW containers with their own magic.
        if (tag(0, "FUJIFILMCCD-RAW")) return Detection(Kind.IMAGE, "raf")
        if (tag(0, "FOVb")) return Detection(Kind.IMAGE, "x3f")
        if (tag(0, "IIRO") || tag(0, "MMOR")) return Detection(Kind.IMAGE, "orf")
        if (tag(0, "IIU\u0000") || tag(0, "IIRS")) return Detection(Kind.IMAGE, "rw2")

        // JPEG: FF D8 FF
        if (at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) {
            return Detection(Kind.IMAGE, "jpg")
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (at(0) == 0x89 && tag(1, "PNG")) return Detection(Kind.IMAGE, "png")
        // TIFF: "II*\0" or "MM\0*". DNG and several camera RAWs are TIFF-based.
        if ((tag(0, "II") && at(2) == 0x2A && at(3) == 0x00) ||
            (tag(0, "MM") && at(2) == 0x00 && at(3) == 0x2A)
        ) {
            if (tag(8, "CR")) return Detection(Kind.IMAGE, "cr2")
            // The DNGVersion tag is binary (0xC612), not the ASCII text "DNG".
            // Parse the first IFD so a synthetic/minimal DNG is still recognised.
            if (tiffHasDngTag(bytes, len)) return Detection(Kind.IMAGE, "dng")
            if (contains("DNG")) return Detection(Kind.IMAGE, "dng")
            if (contains("NIKON")) return Detection(Kind.IMAGE, "nef")
            if (contains("SONY")) return Detection(Kind.IMAGE, "arw")
            return Detection(Kind.IMAGE, "tif")
        }
        if (tag(0, "GIF87a") || tag(0, "GIF89a")) return Detection(Kind.IMAGE, "gif")
        // WebP: "RIFF" .... "WEBP"
        if (tag(0, "RIFF") && tag(8, "WEBP")) return Detection(Kind.IMAGE, "webp")
        if (tag(0, "BM")) return Detection(Kind.IMAGE, "bmp")

        // ISO base media (MP4/MOV/3GP), HEIF and Canon CR3 all carry "ftyp" at offset 4.
        // The brand at offset 8 decides which one it is.
        if (tag(4, "ftyp")) {
            val brand = String(
                ByteArray(4) { i -> if (8 + i < len) bytes[8 + i] else 0 },
                Charsets.US_ASCII
            )
            if (brand == "crx " || brand == "cr3 ") {
                return Detection(Kind.IMAGE, "cr3")
            }
            val imageBrand = brand == "heic" || brand == "heix" || brand == "hevc" ||
                brand == "hevx" || brand == "mif1" || brand == "msf1" || brand == "avif"
            return if (imageBrand) {
                Detection(Kind.IMAGE, "heic")
            } else {
                Detection(Kind.VIDEO, "mp4")
            }
        }
        return null
    }

    /**
     * True when the TIFF's first IFD contains the DNGVersion / DNGBackwardVersion /
     * UniqueCameraModel tags. DNGVersion (0xC612) is binary, so searching for the
     * text "DNG" misses minimal but perfectly valid DNGs (including the app's own
     * synthetic test files and some camera output).
     */
    private fun tiffHasDngTag(bytes: ByteArray, len: Int): Boolean {
        if (len < 8) return false
        val little = (bytes[0].toInt() and 0xFF) == 0x49
        fun u16(off: Int): Int {
            if (off + 2 > len) return -1
            val a = bytes[off].toInt() and 0xFF
            val b = bytes[off + 1].toInt() and 0xFF
            return if (little) a or (b shl 8) else (a shl 8) or b
        }
        fun u32(off: Int): Long {
            if (off + 4 > len) return -1
            val a = (bytes[off].toInt() and 0xFF).toLong()
            val b = (bytes[off + 1].toInt() and 0xFF).toLong()
            val c = (bytes[off + 2].toInt() and 0xFF).toLong()
            val d = (bytes[off + 3].toInt() and 0xFF).toLong()
            return if (little) a or (b shl 8) or (c shl 16) or (d shl 24)
            else (a shl 24) or (b shl 16) or (c shl 8) or d
        }
        val ifd = u32(4)
        if (ifd < 8 || ifd + 2 > len) return false
        val count = u16(ifd.toInt())
        if (count <= 0 || count > 512) return false
        for (i in 0 until count) {
            val entry = ifd.toInt() + 2 + i * 12
            if (entry + 12 > len) return false
            when (u16(entry)) {
                50706, 50707, 50708 -> return true
            }
        }
        return false
    }
}
