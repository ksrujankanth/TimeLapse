package com.dan.timelapse.widgets

import android.content.Context
import android.util.AttributeSet
import androidx.core.widget.NestedScrollView

/**
 * A NestedScrollView that never grows taller than [maxHeightRatio] of the window.
 *
 * The four trays are wrap-content panels anchored above the navigation bar. Most
 * states fit, but the Finish tray with its advanced panel open (H.265 + bitrate +
 * frame rate) is taller than a 640 dp window, and at a 1.3-2x font scale even the
 * Effects tray overflows. Without a cap the card grows off the top of the screen
 * and the controls at its top become unreachable. Capping the height and letting
 * the content scroll keeps every control reachable without changing the short,
 * quiet look of the common case.
 */
class MaxHeightNestedScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NestedScrollView(context, attrs, defStyleAttr) {

    /** Fraction of the screen height the tray may occupy. */
    var maxHeightRatio: Float = 0.72f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (resources.displayMetrics.heightPixels * maxHeightRatio).toInt()
        val capped = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, capped)
    }
}
