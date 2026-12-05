package com.dan.timelapse

import android.app.Application
import android.util.Log
import org.opencv.android.OpenCVLoader

class TimeLapseApp : Application() {
    companion object {
        private const val TAG = "TimeLapseApp"
        
        init {
            // MUST be in companion object init block to prevent n_delete crashes
            if (!OpenCVLoader.initDebug()) {
                Log.e(TAG, "FATAL: OpenCV failed to initialize.")
            } else {
                Log.d(TAG, "SUCCESS: OpenCV initialized correctly.")
                try {
                    System.loadLibrary("timelapse")
                } catch (e: UnsatisfiedLinkError) {
                    Log.e(TAG, "FATAL: Timelapse library failed.", e)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        // The app ships its own palette on purpose (see res/values/themes.xml).
        // Material You dynamic colour was enabled here and it produced two accents at
        // once: code paths that read @color/colorPrimary directly (the effect picker
        // border, the mask brush) stayed brand cyan while every ?attr/colorPrimary
        // component followed the wallpaper, so the UI showed cyan and pink together.
        // A photo/video editor also needs neutral surfaces that do not tint the user's
        // judgement of the media. Keep the fixed palette.

        // Read the learned ETA model off the main thread so the first render does
        // not pay for a SharedPreferences + JSON parse inside a progress dialog.
        Thread({
            try {
                com.dan.timelapse.eta.Eta.warmUp(this)
                Log.d(TAG, "ETA model warmed up (${com.dan.timelapse.eta.Eta.engine(this).jobsCompleted()} jobs learned)")
            } catch (e: Exception) {
                Log.w(TAG, "ETA warm-up failed", e)
            }
        }, "EtaWarmUp").start()
    }
}
