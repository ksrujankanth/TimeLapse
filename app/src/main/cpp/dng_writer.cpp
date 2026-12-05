// Uncompressed 16-bit linear-RGB DNG writer.
//
// The app's render is already demosaiced RGB in sRGB encoding. The honest DNG
// container for that is LinearRaw (34892), not a synthetic camera CFA: a
// re-mosaiced file would carry a sensor pattern the camera never produced, and
// RAW-only tools are entitled to reject it. Linear DNG opens with full 16-bit
// precision in Photoshop/Lightroom, darktable, RawTherapee and other DNG-aware
// editors.
//
// Colour: the app's pixels are sRGB encoded, so the writer applies the inverse
// sRGB transfer and stores linear light with ColorMatrix1 = XYZ(D65) -> linear
// sRGB and AsShotNeutral = (1,1,1). A reader reconstructs the same picture
// (up to its own tone curve).

#include "dng_writer.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <fstream>
#include <functional>
#include <string>
#include <utility>
#include <vector>

#include "libraw/libraw.h"
#include "opencv2/core.hpp"
#include "opencv2/imgproc.hpp"

#define DNG_TAG "DngWriter"
#define DNG_LOGI(...) __android_log_print(ANDROID_LOG_INFO, DNG_TAG, __VA_ARGS__)
#define DNG_LOGW(...) __android_log_print(ANDROID_LOG_WARN, DNG_TAG, __VA_ARGS__)
#define DNG_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, DNG_TAG, __VA_ARGS__)

namespace {

// ---------------------------------------------------------------------------
// TIFF primitives
// ---------------------------------------------------------------------------

enum TiffType : uint16_t {
    TIFF_BYTE = 1,
    TIFF_ASCII = 2,
    TIFF_SHORT = 3,
    TIFF_LONG = 4,
    TIFF_RATIONAL = 5,
    TIFF_SBYTE = 6,
    TIFF_UNDEFINED = 7,
    TIFF_SSHORT = 8,
    TIFF_SLONG = 9,
    TIFF_SRATIONAL = 10,
    TIFF_FLOAT = 11,
    TIFF_DOUBLE = 12,
};

struct Tag {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<uint8_t> bytes;  // little-endian value bytes
    uint32_t offset = 0;         // filled in when bytes.size() > 4
};

using Ifd = std::vector<Tag>;

void put16(std::vector<uint8_t>& b, uint16_t v) {
    b.push_back(static_cast<uint8_t>(v & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}

void put32(std::vector<uint8_t>& b, uint32_t v) {
    b.push_back(static_cast<uint8_t>(v & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

Tag makeByte(uint16_t tag, std::initializer_list<uint8_t> values) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_BYTE;
    t.count = static_cast<uint32_t>(values.size());
    t.bytes.assign(values.begin(), values.end());
    return t;
}

Tag makeByteBlob(uint16_t tag, const uint8_t* data, size_t size) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_BYTE;
    t.count = static_cast<uint32_t>(size);
    t.bytes.assign(data, data + size);
    return t;
}

Tag makeUndefined(uint16_t tag, const uint8_t* data, size_t size) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_UNDEFINED;
    t.count = static_cast<uint32_t>(size);
    t.bytes.assign(data, data + size);
    return t;
}

Tag makeAscii(uint16_t tag, const std::string& value) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_ASCII;
    t.count = static_cast<uint32_t>(value.size() + 1);
    t.bytes.assign(value.begin(), value.end());
    t.bytes.push_back(0);
    return t;
}

Tag makeShort(uint16_t tag, std::initializer_list<uint16_t> values) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_SHORT;
    t.count = static_cast<uint32_t>(values.size());
    for (uint16_t v : values) put16(t.bytes, v);
    return t;
}

Tag makeLong(uint16_t tag, std::initializer_list<uint32_t> values) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_LONG;
    t.count = static_cast<uint32_t>(values.size());
    for (uint32_t v : values) put32(t.bytes, v);
    return t;
}

Tag makeRationals(uint16_t tag,
                  std::initializer_list<std::pair<uint32_t, uint32_t>> values) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_RATIONAL;
    t.count = static_cast<uint32_t>(values.size());
    for (const auto& v : values) {
        put32(t.bytes, v.first);
        put32(t.bytes, v.second);
    }
    return t;
}

Tag makeSRationals(uint16_t tag,
                   std::initializer_list<std::pair<int32_t, int32_t>> values) {
    Tag t;
    t.tag = tag;
    t.type = TIFF_SRATIONAL;
    t.count = static_cast<uint32_t>(values.size());
    for (const auto& v : values) {
        put32(t.bytes, static_cast<uint32_t>(v.first));
        put32(t.bytes, static_cast<uint32_t>(v.second));
    }
    return t;
}

uint32_t ifdSize(size_t tagCount) {
    return 2 + static_cast<uint32_t>(tagCount) * 12 + 4;
}

uint32_t alignUp(uint32_t value, uint32_t alignment) {
    return (value + alignment - 1u) & ~(alignment - 1u);
}

void sortIfd(Ifd& ifd) {
    std::sort(ifd.begin(), ifd.end(),
              [](const Tag& a, const Tag& b) { return a.tag < b.tag; });
}

// ---------------------------------------------------------------------------
// Dates
// ---------------------------------------------------------------------------

std::string formatTime(std::time_t value) {
    if (value <= 0) return {};
    std::tm tm{};
#if defined(_WIN32)
    localtime_s(&tm, &value);
#else
    localtime_r(&value, &tm);
#endif
    char buf[32];
    std::strftime(buf, sizeof(buf), "%Y:%m:%d %H:%M:%S", &tm);
    return std::string(buf);
}

// ---------------------------------------------------------------------------
// sRGB transfer
// ---------------------------------------------------------------------------

const float* srgbLinearLut() {
    // Function-local static: C++11 guarantees this initialisation is thread-safe
    // (magic statics). The old `static std::vector` + isEmpty() lazy init could be
    // entered by the render thread and the Finish re-encode at the same time, and
    // one thread could observe the vector mid-resize (torn 16-bit pixels).
    static const std::vector<float> lut = [] {
        std::vector<float> table(65536);
        for (int i = 0; i < 65536; ++i) {
            const double v = i / 65535.0;
            table[i] = static_cast<float>(
                (v <= 0.04045) ? (v / 12.92) : std::pow((v + 0.055) / 1.055, 2.4));
        }
        return table;
    }();
    return lut.data();
}

// ---------------------------------------------------------------------------
// Source metadata (EXIF / XMP only; no pixels are read from the source)
// ---------------------------------------------------------------------------

struct CameraProfile {
    bool valid = false;
    std::string error;

    std::string make;
    std::string model;
    std::string uniqueModel;
    std::string originalFileName;
    std::string lens;
    std::string dateTime;

    float iso = 0.0f;
    float shutter = 0.0f;
    float aperture = 0.0f;
    float focal = 0.0f;

    std::vector<uint8_t> xmp;

    bool hasGps = false;
    double latitude[3] = {0, 0, 0};
    double longitude[3] = {0, 0, 0};
    double gpsTime[3] = {0, 0, 0};
    double altitude = 0.0;
    char latRef = 'N';
    char lonRef = 'E';
    char altRef = 0;
};

std::string safeString(const char* value) {
    return (value != nullptr && value[0] != '\0') ? std::string(value) : std::string();
}

std::string baseNameOf(const std::string& path) {
    const size_t slash = path.find_last_of("/\\");
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

/**
 * Opens the source RAW for metadata only. This is `open_file` (identify +
 * EXIF/XMP parsing), NOT a decode: no unpack, no demosaic, no `dcraw_process`.
 * The linear DNG does not need the camera matrix or white balance, so the
 * metadata pass is cheap even for a 40 MP RAW.
 */
bool loadCameraProfile(const std::string& path, CameraProfile& profile) {
    if (path.empty()) {
        profile.error = "no source RAW path";
        return false;
    }

    try {
        LibRaw raw;
        int rc = raw.open_file(path.c_str());
        if (rc != LIBRAW_SUCCESS) {
            profile.error = std::string("open_file: ") + libraw_strerror(rc);
            return false;
        }

        profile.make = safeString(raw.imgdata.idata.make);
        profile.model = safeString(raw.imgdata.idata.model);
        profile.uniqueModel = safeString(raw.imgdata.color.UniqueCameraModel);
        if (profile.uniqueModel.empty()) {
            profile.uniqueModel = (profile.make + " " + profile.model);
        }
        if (profile.uniqueModel.find_first_not_of(' ') == std::string::npos) {
            profile.uniqueModel = "TimeLapse DNG";
        }
        profile.originalFileName = baseNameOf(path);

        profile.lens = safeString(raw.imgdata.lens.Lens);
        if (profile.lens.empty()) profile.lens = safeString(raw.imgdata.lens.makernotes.Lens);

        profile.iso = raw.imgdata.other.iso_speed;
        profile.shutter = raw.imgdata.other.shutter;
        profile.aperture = raw.imgdata.other.aperture;
        profile.focal = raw.imgdata.other.focal_len;
        profile.dateTime = formatTime(raw.imgdata.other.timestamp);

        if (raw.imgdata.idata.xmplen > 0 && raw.imgdata.idata.xmpdata != nullptr) {
            const auto* begin =
                reinterpret_cast<const uint8_t*>(raw.imgdata.idata.xmpdata);
            profile.xmp.assign(begin, begin + raw.imgdata.idata.xmplen);
        }

        const auto& gps = raw.imgdata.other.parsed_gps;
        if (gps.gpsparsed && gps.latref != 0 && gps.longref != 0) {
            profile.hasGps = true;
            for (int i = 0; i < 3; ++i) {
                profile.latitude[i] = gps.latitude[i];
                profile.longitude[i] = gps.longitude[i];
                profile.gpsTime[i] = gps.gpstimestamp[i];
            }
            profile.altitude = gps.altitude;
            profile.latRef = gps.latref;
            profile.lonRef = gps.longref;
            profile.altRef = gps.altref;
        }

        profile.valid = true;
        DNG_LOGI("metadata: %s %s | iso=%.0f shutter=%.5f f=%.2f focal=%.1f "
                 "| lens=%s | date=%s | xmp=%zu",
                 profile.make.c_str(), profile.model.c_str(),
                 profile.iso, profile.shutter, profile.aperture, profile.focal,
                 profile.lens.c_str(), profile.dateTime.c_str(),
                 profile.xmp.size());
        return true;
    } catch (const std::exception& e) {
        profile.error = std::string("exception: ") + e.what();
        return false;
    } catch (...) {
        profile.error = "unknown exception";
        return false;
    }
}

// ---------------------------------------------------------------------------
// EXIF / GPS IFD builders
// ---------------------------------------------------------------------------

Ifd buildExifIfd(const CameraProfile& profile, int width, int height) {
    Ifd exif;
    exif.push_back(makeUndefined(36864, reinterpret_cast<const uint8_t*>("0232"), 4));

    if (profile.shutter > 0.0f && std::isfinite(profile.shutter)) {
        // Cameras write short exposures as an exact 1/n. Only use that form when
        // 1/exposure really is an integer; 0.3 s must stay 3/10, not 1/3.
        const double inverse = 1.0 / profile.shutter;
        const double nearest = std::round(inverse);
        uint32_t num;
        uint32_t den;
        if (profile.shutter < 1.0f && nearest >= 1.0 &&
            std::fabs(inverse - nearest) < 0.005 * inverse) {
            num = 1;
            den = static_cast<uint32_t>(nearest);
        } else {
            num = static_cast<uint32_t>(std::llround(profile.shutter * 1000000.0));
            den = 1000000;
        }
        exif.push_back(makeRationals(33434, {{num, den}}));
    }
    if (profile.aperture > 0.0f && std::isfinite(profile.aperture)) {
        exif.push_back(makeRationals(
            33437, {{static_cast<uint32_t>(std::lround(profile.aperture * 1000.0f)), 1000}}));
    }
    if (profile.iso > 0.0f && std::isfinite(profile.iso)) {
        exif.push_back(makeShort(34855, {static_cast<uint16_t>(
            std::min(65535.0f, std::max(1.0f, profile.iso)))}));
    }
    if (profile.focal > 0.0f && std::isfinite(profile.focal)) {
        exif.push_back(makeRationals(
            37386, {{static_cast<uint32_t>(std::lround(profile.focal * 1000.0f)), 1000}}));
    }
    if (!profile.dateTime.empty()) {
        exif.push_back(makeAscii(36867, profile.dateTime));
        exif.push_back(makeAscii(36868, profile.dateTime));
    }
    if (!profile.lens.empty()) {
        exif.push_back(makeAscii(42036, profile.lens));
    }
    exif.push_back(makeLong(40962, {static_cast<uint32_t>(width)}));
    exif.push_back(makeLong(40963, {static_cast<uint32_t>(height)}));
    return exif;
}

Ifd buildGpsIfd(const CameraProfile& profile) {
    Ifd gps;
    if (!profile.hasGps) return gps;

    auto degrees = [](double value) {
        const double abs = std::fabs(value);
        const uint32_t deg = static_cast<uint32_t>(abs);
        const double minutesValue = (abs - deg) * 60.0;
        const uint32_t min = static_cast<uint32_t>(minutesValue);
        const double sec = (minutesValue - min) * 60.0;
        return std::vector<std::pair<uint32_t, uint32_t>>{
            {deg, 1},
            {min, 1},
            {static_cast<uint32_t>(std::lround(sec * 10000.0)), 10000}};
    };

    const double latTotal = std::fabs(profile.latitude[0] +
                                      profile.latitude[1] / 60.0 +
                                      profile.latitude[2] / 3600.0);
    const double lonTotal = std::fabs(profile.longitude[0] +
                                      profile.longitude[1] / 60.0 +
                                      profile.longitude[2] / 3600.0);
    const auto lat = degrees(latTotal);
    const auto lon = degrees(lonTotal);

    gps.push_back(makeAscii(1, profile.latRef == 'S' ? "S" : "N"));
    gps.push_back(makeRationals(2, {lat[0], lat[1], lat[2]}));
    gps.push_back(makeAscii(3, profile.lonRef == 'W' ? "W" : "E"));
    gps.push_back(makeRationals(4, {lon[0], lon[1], lon[2]}));
    gps.push_back(makeByte(5, {static_cast<uint8_t>(
        (profile.altRef == 1 || profile.altRef == '1') ? 1 : 0)}));
    gps.push_back(makeRationals(
        6, {{static_cast<uint32_t>(std::lround(std::fabs(profile.altitude))), 1}}));
    gps.push_back(makeRationals(7, {
        {static_cast<uint32_t>(profile.gpsTime[0]), 1},
        {static_cast<uint32_t>(profile.gpsTime[1]), 1},
        {static_cast<uint32_t>(std::lround(profile.gpsTime[2] * 10000.0)), 10000}}));
    return gps;
}

// ---------------------------------------------------------------------------
// TIFF assembly
// ---------------------------------------------------------------------------

uint32_t assignExifGpsOffsets(Ifd& main, Ifd& exif, Ifd& gps) {
    sortIfd(main);
    sortIfd(exif);
    sortIfd(gps);

    const uint32_t mainSize = ifdSize(main.size());
    const uint32_t exifOffset = main.size() ? (8 + mainSize) : 0;
    const uint32_t exifSize = exif.size() ? ifdSize(exif.size()) : 0;
    const uint32_t gpsOffset = gps.size() ? (exifOffset + exifSize) : 0;

    auto setLong = [](Ifd& ifd, uint16_t tag, uint32_t value) {
        for (auto& t : ifd) {
            if (t.tag != tag) continue;
            t.bytes.clear();
            put32(t.bytes, value);
            t.count = 1;
            t.type = TIFF_LONG;
            return;
        }
    };
    if (exif.size()) {
        setLong(main, 34665, exifOffset);
        if (gps.size()) setLong(main, 34853, gpsOffset);
    }
    return gps.size() ? (gpsOffset + ifdSize(gps.size())) : (exifOffset + exifSize);
}

void assignPayloadOffsets(Ifd& ifd, uint32_t& cursor) {
    for (auto& tag : ifd) {
        if (tag.bytes.size() <= 4) continue;
        tag.offset = cursor;
        cursor += alignUp(static_cast<uint32_t>(tag.bytes.size()), 4);
    }
}

void writeIfd(std::ofstream& out, const Ifd& ifd) {
    std::vector<uint8_t> buffer;
    put16(buffer, static_cast<uint16_t>(ifd.size()));
    for (const auto& tag : ifd) {
        put16(buffer, tag.tag);
        put16(buffer, tag.type);
        put32(buffer, tag.count);
        if (tag.bytes.size() <= 4) {
            uint8_t inlineValue[4] = {0, 0, 0, 0};
            std::memcpy(inlineValue, tag.bytes.data(), tag.bytes.size());
            buffer.insert(buffer.end(), inlineValue, inlineValue + 4);
        } else {
            put32(buffer, tag.offset);
        }
    }
    put32(buffer, 0);
    out.write(reinterpret_cast<const char*>(buffer.data()),
              static_cast<std::streamsize>(buffer.size()));
}

void writePayloads(std::ofstream& out, const Ifd& ifd) {
    for (const auto& tag : ifd) {
        if (tag.bytes.size() <= 4) continue;
        out.seekp(static_cast<std::streamoff>(tag.offset));
        out.write(reinterpret_cast<const char*>(tag.bytes.data()),
                  static_cast<std::streamsize>(tag.bytes.size()));
    }
}

void addCommonTags(Ifd& main, const CameraProfile& profile, int width, int height) {
    main.push_back(makeLong(254, {0}));  // NewSubFileType
    main.push_back(makeLong(256, {static_cast<uint32_t>(width)}));
    main.push_back(makeLong(257, {static_cast<uint32_t>(height)}));
    main.push_back(makeShort(258, {16, 16, 16}));
    main.push_back(makeShort(259, {1}));  // uncompressed
    main.push_back(makeShort(262, {34892}));  // PhotometricInterpretation = LinearRaw
    if (!profile.make.empty()) main.push_back(makeAscii(271, profile.make));
    if (!profile.model.empty()) main.push_back(makeAscii(272, profile.model));
    main.push_back(makeLong(273, {0}));  // patched with the pixel offset
    main.push_back(makeShort(274, {1}));  // already oriented by LibRaw
    main.push_back(makeShort(277, {3}));  // SamplesPerPixel
    main.push_back(makeLong(278, {static_cast<uint32_t>(height)}));  // RowsPerStrip
    main.push_back(makeLong(279, {
        static_cast<uint32_t>(width) * static_cast<uint32_t>(height) * 6u}));
    main.push_back(makeRationals(282, {{300, 1}}));  // XResolution
    main.push_back(makeRationals(283, {{300, 1}}));  // YResolution
    main.push_back(makeShort(284, {1}));  // PlanarConfiguration
    main.push_back(makeShort(296, {2}));  // ResolutionUnit = inch
    main.push_back(makeAscii(305, "TimeLapse"));
    if (!profile.dateTime.empty()) main.push_back(makeAscii(306, profile.dateTime));
    main.push_back(makeShort(339, {1, 1, 1}));  // SampleFormat = uint
    // Placeholders so the Exif/GPS offsets can be patched without changing the
    // main IFD's size (which would move the very IFDs they point at).
    main.push_back(makeLong(34665, {0}));  // ExifIFD
    if (profile.hasGps) main.push_back(makeLong(34853, {0}));  // GPSInfo
    main.push_back(makeByte(50706, {1, 4, 0, 0}));  // DNGVersion 1.4
    main.push_back(makeByte(50707, {1, 1, 0, 0}));  // DNGBackwardVersion 1.1
    main.push_back(makeAscii(50708, profile.uniqueModel.empty()
                                        ? std::string("TimeLapse DNG")
                                        : profile.uniqueModel));
    if (!profile.originalFileName.empty()) {
        main.push_back(makeAscii(50827, profile.originalFileName));
    }
    main.push_back(makeRationals(50714, {{0, 1}, {0, 1}, {0, 1}}));  // BlackLevel
    main.push_back(makeLong(50717, {65535}));  // WhiteLevel
    // ColorMatrix1: XYZ (D65) -> linear sRGB, per the DNG spec. The app's
    // pixels are sRGB, so a reader reconstructs the same sRGB values.
    main.push_back(makeSRationals(50721, {
        {3240454, 10000000}, {-1537138, 10000000}, {-498531, 10000000},
        {-969266, 10000000}, {1876011, 10000000}, {41556, 10000000},
        {55643, 10000000}, {-204026, 10000000}, {1057225, 10000000}}));
    main.push_back(makeRationals(50727, {{1, 1}, {1, 1}, {1, 1}}));  // AnalogBalance
    main.push_back(makeRationals(50728, {{1, 1}, {1, 1}, {1, 1}}));  // AsShotNeutral
    main.push_back(makeSRationals(50730, {{0, 1}}));  // BaselineExposure
    main.push_back(makeShort(50778, {21}));  // CalibrationIlluminant1 = D65
    main.push_back(makeRationals(50718, {{1, 1}, {1, 1}}));  // DefaultScale
    main.push_back(makeRationals(50719, {{0, 1}, {0, 1}}));  // DefaultCropOrigin
    main.push_back(makeRationals(50720, {{static_cast<uint32_t>(width), 1},
                                         {static_cast<uint32_t>(height), 1}}));
    main.push_back(makeLong(50829, {0, 0, static_cast<uint32_t>(height),
                                    static_cast<uint32_t>(width)}));  // ActiveArea
}

void setStripOffset(Ifd& main, uint32_t pixelOffset) {
    for (auto& tag : main) {
        if (tag.tag != 273) continue;
        tag.bytes.clear();
        put32(tag.bytes, pixelOffset);
        tag.count = 1;
        tag.type = TIFF_LONG;
        return;
    }
}

bool writeTiff(const std::string& path, Ifd& main, Ifd& exif, Ifd& gps,
               const std::vector<uint8_t>& xmp,
               const std::function<bool(std::ofstream&)>& writePixels) {
    // The XMP tag must be part of the main IFD BEFORE its size is used to place
    // the Exif/GPS IFDs, otherwise those offsets point into the wrong place.
    if (!xmp.empty()) main.push_back(makeByteBlob(700, xmp.data(), xmp.size()));

    const uint32_t payloadStart = alignUp(assignExifGpsOffsets(main, exif, gps), 4);
    uint32_t cursor = payloadStart;
    assignPayloadOffsets(main, cursor);
    assignPayloadOffsets(exif, cursor);
    assignPayloadOffsets(gps, cursor);
    const uint32_t pixelOffset = alignUp(cursor, 16);

    setStripOffset(main, pixelOffset);
    sortIfd(main);

    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    if (!out) return false;

    const char header[8] = {'I', 'I', 42, 0,
                            static_cast<char>(8), 0, 0, 0};
    out.write(header, sizeof(header));
    writeIfd(out, main);
    if (!exif.empty()) writeIfd(out, exif);
    if (!gps.empty()) writeIfd(out, gps);
    writePayloads(out, main);
    writePayloads(out, exif);
    writePayloads(out, gps);

    out.seekp(static_cast<std::streamoff>(pixelOffset));
    if (!writePixels(out)) return false;
    out.flush();
    return static_cast<bool>(out);
}

bool prepareBgr(const cv::Mat& input, cv::Mat& out, cv::Mat& owned) {
    cv::Mat source = input;
    if (source.channels() == 1) {
        cv::cvtColor(source, owned, cv::COLOR_GRAY2BGR);
        source = owned;
    } else if (source.channels() == 4) {
        cv::cvtColor(source, owned, cv::COLOR_BGRA2BGR);
        source = owned;
    }
    if (source.channels() != 3) return false;
    if (source.depth() != CV_8U && source.depth() != CV_16U) {
        cv::Mat flattened = source.reshape(1);
        double minValue = 0.0, maxValue = 0.0;
        cv::minMaxLoc(flattened, &minValue, &maxValue);
        const double scale = maxValue <= 1.0001 ? 65535.0 : 257.0;
        cv::Mat converted;
        source.convertTo(converted, CV_16UC3, scale);
        owned = converted;
        source = owned;
    }
    out = source;
    return true;
}

}  // namespace

std::string writeLinearDng(const std::string& outputPath,
                           const cv::Mat& bgr,
                           const std::string& sourceRawPath) {
    if (outputPath.empty()) return "empty output path";
    if (bgr.empty()) return "empty image";

    try {
        cv::Mat owned;
        cv::Mat source;
        if (!prepareBgr(bgr, source, owned)) {
            return "image must have 1, 3 or 4 channels";
        }

        CameraProfile profile;
        // Metadata is best effort: a linear DNG is valid without it.
        if (!sourceRawPath.empty()) loadCameraProfile(sourceRawPath, profile);

        const int width = source.cols;
        const int height = source.rows;
        const uint32_t pixelBytes =
            static_cast<uint32_t>(width) * static_cast<uint32_t>(height) * 6u;

        Ifd main;
        addCommonTags(main, profile, width, height);

        Ifd exif = buildExifIfd(profile, width, height);
        Ifd gps = buildGpsIfd(profile);

        const float* lut = srgbLinearLut();
        auto writePixels = [&](std::ofstream& out) -> bool {
            std::vector<uint16_t> row(static_cast<size_t>(width) * 3);
            for (int y = 0; y < height; ++y) {
                if (source.depth() == CV_16U) {
                    const uint16_t* src = source.ptr<uint16_t>(y);
                    for (int x = 0; x < width; ++x) {
                        const float r = lut[src[x * 3 + 2]];
                        const float g = lut[src[x * 3 + 1]];
                        const float b = lut[src[x * 3 + 0]];
                        row[x * 3 + 0] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, r)) * 65535.0f));
                        row[x * 3 + 1] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, g)) * 65535.0f));
                        row[x * 3 + 2] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, b)) * 65535.0f));
                    }
                } else {
                    const uint8_t* src = source.ptr<uint8_t>(y);
                    for (int x = 0; x < width; ++x) {
                        const float r = lut[static_cast<uint16_t>(src[x * 3 + 2]) * 257];
                        const float g = lut[static_cast<uint16_t>(src[x * 3 + 1]) * 257];
                        const float b = lut[static_cast<uint16_t>(src[x * 3 + 0]) * 257];
                        row[x * 3 + 0] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, r)) * 65535.0f));
                        row[x * 3 + 1] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, g)) * 65535.0f));
                        row[x * 3 + 2] = static_cast<uint16_t>(
                            std::lround(std::min(1.0f, std::max(0.0f, b)) * 65535.0f));
                    }
                }
                out.write(reinterpret_cast<const char*>(row.data()),
                          static_cast<std::streamsize>(row.size() * sizeof(uint16_t)));
                if (!out) return false;
            }
            return true;
        };

        if (!writeTiff(outputPath, main, exif, gps, profile.xmp, writePixels)) {
            return "write failed";
        }
        DNG_LOGI("writeLinearDng: %s %dx%d (%.1f MB, %s %s)",
                 outputPath.c_str(), width, height, pixelBytes / (1024.0 * 1024.0),
                 profile.make.c_str(), profile.model.c_str());
        return {};
    } catch (const std::exception& e) {
        DNG_LOGE("writeLinearDng: exception: %s", e.what());
        return std::string("exception: ") + e.what();
    } catch (...) {
        DNG_LOGE("writeLinearDng: unknown exception");
        return "unknown exception";
    }
}
