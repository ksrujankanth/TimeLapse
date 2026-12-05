#pragma once

#include <string>

#include <opencv2/core.hpp>

/**
 * Writes an uncompressed 16-bit linear RGB DNG from the app's render output.
 *
 * The Mat may be CV_8UC3 or CV_16UC3, BGR channel order, sRGB encoded. The
 * writer converts to linear light, stores three 16-bit samples per pixel with
 * PhotometricInterpretation = LinearRaw (34892), and adds DNG 1.4 tags,
 * ColorMatrix1 (XYZ D65 -> linear sRGB) and AsShotNeutral (1,1,1). A DNG-aware
 * editor reconstructs the app's pixels up to its own tone curve.
 *
 * This is deliberately NOT a camera-CFA/Bayer file. The app's input has already
 * been demosaiced, and re-mosaicing it would be a synthetic sensor pattern that
 * RAW-only tools may reject (and that would discard MFSR's above-Nyquist
 * detail). A linear DNG is the honest container for processed RGB: it opens in
 * Photoshop/Lightroom, darktable, RawTherapee and other DNG-aware editors with
 * full 16-bit precision.
 *
 * sourceRawPath may be empty. When present, the source RAW is opened for
 * metadata only (Make/Model, capture EXIF, GPS, XMP); no pixel data is taken
 * from it. Returns an empty string on success, or a human-readable error.
 */
std::string writeLinearDng(const std::string& outputPath,
                           const cv::Mat& bgr,
                           const std::string& sourceRawPath);
