cmake_minimum_required(VERSION 3.22.1)

project("timelapse")

# 1. Define the Path to OpenCV JNI Libraries
# We anchor this to CMAKE_CURRENT_SOURCE_DIR (your 'cpp' folder) 
# and move up to the project root to find the 'opencv' module.
set(OPENCV_LIB_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../opencv/src/main/jniLibs/${ANDROID_ABI}")

# 2. Add the main OpenCV shared library as an IMPORTED target
add_library(opencv_java4 SHARED IMPORTED)
set_target_properties(opencv_java4 PROPERTIES 
    IMPORTED_LOCATION "${OPENCV_LIB_DIR}/libopencv_java4.so"
)

# 3. LibRaw — camera RAW decoding (DNG/CR2/CR3/NEF/ARW/ORF/RW2/RAF/...).
add_subdirectory(libraw)

# 4. Define your native timelapse library
add_library(timelapse SHARED
    timelapse.cpp
    mfsr_engine.cpp
    mfsr_jni.cpp
    clean_engine.cpp
    clean_jni.cpp
    raw_jni.cpp
    dng_writer.cpp
)

# 5. Mandatory 16 KB page-size support for Android 15+ (Tensor G3).
# The historical 'dcn' garbage-value failures were a Java-binding arity bug fixed in
# opencv/src/main/java/org/opencv/imgproc/Imgproc.java, NOT an alignment problem.
set_target_properties(timelapse PROPERTIES 
    LINK_OPTIONS "-Wl,-z,max-page-size=16384;-Wl,-z,common-page-size=16384"
)

# 6. Add Header Include Paths
include_directories("${CMAKE_CURRENT_SOURCE_DIR}/../../../../opencv/src/main/cpp/include")

# 7. Link Libraries
target_link_libraries(
    timelapse
    opencv_java4  # Use the imported target defined above
    libraw        # Camera RAW decoder
    log           # For Android logging
    atomic        # For native atomic operations
    m             # Math library
)