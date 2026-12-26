package com.dan.timelapse.clean

/**
 * JNI bridge to CleanEngine (C++). The library is loaded by TimeLapseApp.
 *
 * Kept separate from MFSRNative so the tested 1.5x/2x/4x path is untouched.
 */
object CleanNative {
    external fun createEngine(anchorAddr: Long, anchorIndex: Int, maxFrames: Int): Long
    external fun processFrame(engineAddr: Long, frameAddr: Long, index: Int): Boolean
    external fun buildReference(engineAddr: Long): Boolean
    external fun accumulateFrame(engineAddr: Long, frameAddr: Long, callIndex: Int): Boolean
    external fun finalizeEngine(engineAddr: Long, outputAddr: Long): Boolean
    external fun destroyEngine(engineAddr: Long)
    external fun getAcceptedFrames(engineAddr: Long): Int
    external fun getSigma(engineAddr: Long): Float
    external fun getTukeyScale(engineAddr: Long): Float
    external fun getAcceptedTransforms(engineAddr: Long): FloatArray
    external fun setCanvasTransform(
        engineAddr: Long,
        affine: FloatArray,
        outWidth: Int,
        outHeight: Int
    ): Boolean
    /** Clean Stack user controls (defaults preserve the tuned benchmark output). */
    external fun setOptions(
        engineAddr: Long,
        ghostReject: Boolean,
        matchBrightness: Boolean,
        detailAmount: Float,
        chromaDenoise: Boolean
    )
}
