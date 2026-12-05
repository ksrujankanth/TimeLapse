cmake_minimum_required(VERSION 3.22.1)

# LibRaw 0.21.3 — camera RAW decoder (DNG, CR2/CR3, NEF, ARW, ORF, RW2, RAF, ...).
#
# Vendored source, unmodified. Built without USE_JPEG/USE_ZLIB/USE_LCMS:
#   * LibRaw has its own lossless-JPEG decoder, which is what all main-image
#     compression schemes use.
#   * The optional libjpeg path only decodes Kodak JPEG raws and embedded
#     thumbnails; Android has no system libjpeg headers.
#   * USE_ZLIB only affects rare floating-point deflate DNGs.
#   * No camera profile is embedded; we output sRGB, which is what the app's
#     processing pipeline assumes.
#
# LIBRAW_NOTHREADS keeps the decoder single-threaded. The app already runs
# decoding on a background coroutine and an OpenMP runtime would fight the
# render thread for cores on a phone.

project(libraw CXX C)

set(LIBRAW_SOURCES
    src/libraw_datastream.cpp
    src/libraw_c_api.cpp
    src/tables/cameralist.cpp
    src/decoders/fuji_compressed.cpp
    src/decoders/crx.cpp
    src/decoders/fp_dng.cpp
    src/decoders/decoders_libraw.cpp
    src/decoders/unpack.cpp
    src/decoders/unpack_thumb.cpp
    src/integration/rawspeed_glue.cpp
    src/integration/dngsdk_glue.cpp
    src/tables/colorconst.cpp
    src/utils/utils_libraw.cpp
    src/utils/init_close_utils.cpp
    src/utils/decoder_info.cpp
    src/utils/open.cpp
    src/utils/phaseone_processing.cpp
    src/utils/thumb_utils.cpp
    src/write/tiff_writer.cpp
    src/preprocessing/subtract_black.cpp
    src/postprocessing/postprocessing_utils.cpp
    src/postprocessing/dcraw_process.cpp
    src/preprocessing/raw2image.cpp
    src/postprocessing/mem_image.cpp
    src/x3f/x3f_utils_patched.cpp
    src/x3f/x3f_parse_process.cpp
    src/utils/read_utils.cpp
    src/utils/curves.cpp
    src/utils/utils_dcraw.cpp
    src/tables/colordata.cpp
    src/decoders/canon_600.cpp
    src/decoders/decoders_dcraw.cpp
    src/decoders/decoders_libraw_dcrdefs.cpp
    src/decoders/generic.cpp
    src/decoders/kodak_decoders.cpp
    src/decoders/dng.cpp
    src/decoders/smal.cpp
    src/decoders/load_mfbacks.cpp
    src/metadata/sony.cpp
    src/metadata/nikon.cpp
    src/metadata/samsung.cpp
    src/metadata/cr3_parser.cpp
    src/metadata/canon.cpp
    src/metadata/epson.cpp
    src/metadata/olympus.cpp
    src/metadata/leica.cpp
    src/metadata/fuji.cpp
    src/metadata/adobepano.cpp
    src/metadata/pentax.cpp
    src/metadata/p1.cpp
    src/metadata/makernotes.cpp
    src/metadata/exif_gps.cpp
    src/metadata/kodak.cpp
    src/metadata/tiff.cpp
    src/metadata/ciff.cpp
    src/metadata/mediumformat.cpp
    src/metadata/minolta.cpp
    src/metadata/identify_tools.cpp
    src/metadata/hasselblad_model.cpp
    src/metadata/normalize_model.cpp
    src/metadata/identify.cpp
    src/metadata/misc_parsers.cpp
    src/tables/wblists.cpp
    src/postprocessing/postprocessing_aux.cpp
    src/postprocessing/postprocessing_utils_dcrdefs.cpp
    src/postprocessing/aspect_ratio.cpp
    src/demosaic/misc_demosaic.cpp
    src/demosaic/xtrans_demosaic.cpp
    src/demosaic/ahd_demosaic.cpp
    src/demosaic/dht_demosaic.cpp
    src/demosaic/aahd_demosaic.cpp
    src/demosaic/dcb_demosaic.cpp
    src/write/file_write.cpp
    src/preprocessing/ext_preprocess.cpp
    src/write/apply_profile.cpp
)

add_library(libraw STATIC ${LIBRAW_SOURCES})

target_include_directories(libraw PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
# PUBLIC: libraw.h changes class layout when this is defined, so every consumer
# (raw_jni.cpp) must see the same value.
target_compile_definitions(libraw PUBLIC LIBRAW_NOTHREADS)
target_compile_options(libraw PRIVATE -O3 -fexceptions)
