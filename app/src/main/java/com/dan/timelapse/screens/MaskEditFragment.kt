package com.dan.timelapse.screens

import android.graphics.*
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.*
import android.annotation.SuppressLint
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.dan.timelapse.MainActivity
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.R
import com.dan.timelapse.databinding.MaskEditFragmentBinding
import com.dan.timelapse.widgets.MaskMode
import com.dan.timelapse.widgets.MaskView
import com.dan.timelapse.widgets.ZoomableFrameLayout
import org.opencv.android.Utils
import org.opencv.core.Mat

class MaskEditFragment : Fragment() {
    private val model: MainViewModel by activityViewModels()
    private var _binding: MaskEditFragmentBinding? = null
    private val binding get() = _binding!!
    private lateinit var maskView: MaskView
    private lateinit var videoContainer: ZoomableFrameLayout

    companion object {
        // Brush radius in dp - about 5mm radius (typical finger width)
        // This stays consistent across all screen densities
        private const val RADIUS_DP = 15f
    }

    private var currentMode = Mode.DRAW

    // Bitmaps for mask
    private var maskBitmap: Bitmap? = null
    private var imageWidth = 0
    private var imageHeight = 0
    
    // Auto-play state
    private var isAutoPlayEnabled = true

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = MaskEditFragmentBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val activity = requireActivity() as MainActivity
        maskView = activity.findViewById(R.id.maskOverlay)
        videoContainer = activity.findViewById(R.id.video_container)

        // Initialize mask bitmap from existing mask or create new
        initializeMaskBitmap()

        // Set brush radius
        maskView.setBrushRadius(convertDpToPixel(RADIUS_DP))
        
        // Mask stroke callback — the user controls stabilization independently via the Transform tab
        maskView.onStrokeDrawn = { }
        
        // Set up zoom listener to adjust brush size when zooming
        videoContainer.onZoomListener = object : ZoomableFrameLayout.OnZoomListener {
            override fun onZoom(scale: Float, translationX: Float, translationY: Float) {
                maskView.setZoomLevel(scale)
            }

            override fun onZoomReset() {
                maskView.setZoomLevel(1f)
            }
            
            override fun onZoomStart() {
                // Pause video during pinch/zoom for smoother performance
                if (isAutoPlayEnabled) {
                    activity.stopPreviewLoop()
                }
            }
            
            override fun onZoomEnd() {
                // Resume video when pinch/zoom ends
                if (isAutoPlayEnabled) {
                    activity.startPreviewLoop(Int.MAX_VALUE)
                }
            }
        }

        binding.modeGroup.clipToOutline = true
        setupModeButtons()
        setupMoreSheet(activity)

        // Start video playback
        if (isAutoPlayEnabled) {
            activity.startPreviewLoop(Int.MAX_VALUE)
        }
    }

    private fun initializeMaskBitmap() {
        // Get dimensions from frames input
        val input = model.framesInput.value
        if (input != null) {
            imageWidth = input.width
            imageHeight = input.height
        } else {
            // Fallback dimensions
            imageWidth = 1920
            imageHeight = 1080
        }

        // Create or restore mask bitmap
        val existingMask = model.firstFrameMask.value
        if (existingMask != null && !existingMask.empty()) {
            maskBitmap = Bitmap.createBitmap(
                existingMask.cols(),
                existingMask.rows(),
                Bitmap.Config.ARGB_8888
            )
            Utils.matToBitmap(existingMask, maskBitmap)
            imageWidth = existingMask.cols()
            imageHeight = existingMask.rows()
        } else {
            maskBitmap = Bitmap.createBitmap(
                imageWidth,
                imageHeight,
                Bitmap.Config.ARGB_8888
            )
            // Initialize with black (transparent mask)
            val canvas = Canvas(maskBitmap!!)
            canvas.drawColor(Color.BLACK)
        }
        
        // Set the bitmap on the mask view
        if (::maskView.isInitialized) {
            maskView.setImageDimensions(imageWidth, imageHeight)
            maskView.setExternalMaskBitmap(maskBitmap)
        }
    }

    private fun setupModeButtons() {
        // One owner: the toggle group reports the selection, setActiveMode applies
        // the canvas behaviour. The old code painted backgrounds directly on the
        // buttons, which replaced their ripple/shape with a flat rectangle.
        binding.modeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnModeZoom -> setActiveMode(Mode.ZOOM)
                R.id.btnModeDraw -> setActiveMode(Mode.DRAW)
                R.id.btnModeErase -> setActiveMode(Mode.ERASE)
            }
        }
        setActiveMode(Mode.DRAW)

        // Top floating navigation handlers
        binding.btnMaskClose.setOnClickListener {
            (requireActivity() as? com.dan.timelapse.MainActivity)?.closeMaskEditorToTransform()
        }

        binding.btnMaskDone.setOnClickListener {
            // Convert the drawn mask Bitmap back to a binary Mat and save it
            maskBitmap?.let { bmp ->
                val maskMat = Mat()
                org.opencv.android.Utils.bitmapToMat(bmp, maskMat)

                // Convert ARGB to grayscale for OpenCV tracking
                org.opencv.imgproc.Imgproc.cvtColor(maskMat, maskMat, org.opencv.imgproc.Imgproc.COLOR_RGBA2GRAY)

                // Threshold to ensure it's strictly binary (0 or 255)
                org.opencv.imgproc.Imgproc.threshold(maskMat, maskMat, 10.0, 255.0, org.opencv.imgproc.Imgproc.THRESH_BINARY)

                model.setFirstFrameMask(maskMat)
            }

            (requireActivity() as? com.dan.timelapse.MainActivity)?.closeMaskEditorToTransform()
        }
    }

    private enum class Mode { ZOOM, DRAW, ERASE }

    private fun setActiveMode(mode: Mode) {
        currentMode = mode

        val target = when (mode) {
            Mode.ZOOM -> R.id.btnModeZoom
            Mode.DRAW -> R.id.btnModeDraw
            Mode.ERASE -> R.id.btnModeErase
        }
        if (binding.modeGroup.checkedButtonId != target) {
            binding.modeGroup.check(target)
        }

        when (mode) {
            Mode.ZOOM -> {
                // Enable zoom on video container
                videoContainer.isZoomEnabled = true
                // Set mask view to zoom mode (will pass touches through)
                maskView.setMode(MaskMode.ZOOM)
            }
            Mode.DRAW -> {
                // Disable zoom
                videoContainer.isZoomEnabled = false
                // Set mask view to draw mode
                maskView.setMode(MaskMode.DRAW)
            }
            Mode.ERASE -> {
                // Disable zoom
                videoContainer.isZoomEnabled = false
                // Set mask view to erase mode
                maskView.setMode(MaskMode.ERASE)
            }
        }
    }

    private fun convertDpToPixel(dp: Float): Float {
        return dp * (resources.displayMetrics.densityDpi.toFloat() / DisplayMetrics.DENSITY_DEFAULT)
    }

    private fun setMask(value: Int) {
        maskBitmap?.let { bmp ->
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.rgb(value, value, value))
            maskView.invalidate()
        }
    }

    /** All mask settings in one bottom sheet: switches, radios and actions. */
    @SuppressLint("InflateParams")
    private fun setupMoreSheet(activity: MainActivity) {
        binding.btnMore.setOnClickListener {
            val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
            val sheetView = layoutInflater.inflate(R.layout.dialog_mask_more, null)
            sheet.setContentView(sheetView)

            val autoPlay = sheetView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
                R.id.switchMaskAutoPlay
            )
            autoPlay.isChecked = isAutoPlayEnabled
            autoPlay.setOnCheckedChangeListener { _, checked ->
                isAutoPlayEnabled = checked
                if (checked) activity.startPreviewLoop(Int.MAX_VALUE) else activity.stopPreviewLoop()
            }

            val modeGroup = sheetView.findViewById<android.widget.RadioGroup>(R.id.maskModeGroup)
            val smoothGroup = sheetView.findViewById<android.widget.RadioGroup>(R.id.maskSmoothGroup)
            val cropGroup = sheetView.findViewById<android.widget.RadioGroup>(R.id.maskCropGroup)

            modeGroup.check(
                if (model.alignToFirstFrame.value == true) R.id.maskModeLock else R.id.maskModeSmooth
            )
            val smoothing = model.stabilizationSmoothing.value ?: 60
            smoothGroup.check(
                when {
                    smoothing <= 35 -> R.id.maskSmoothLight
                    smoothing <= 90 -> R.id.maskSmoothMedium
                    else -> R.id.maskSmoothStrong
                }
            )
            val cropPercent = (((model.stabilizationZoom.value ?: 1.05f) - 1f) * 100).toInt()
            cropGroup.check(
                when {
                    cropPercent < 1 -> R.id.maskCropNone
                    cropPercent <= 7 -> R.id.maskCropFive
                    else -> R.id.maskCropTen
                }
            )

            // Listeners after the initial checks so opening the sheet never changes settings.
            modeGroup.setOnCheckedChangeListener { _, id ->
                model.setAlignToFirstFrame(id == R.id.maskModeLock)
            }
            smoothGroup.setOnCheckedChangeListener { _, id ->
                model.setStabilizationSmoothing(
                    when (id) {
                        R.id.maskSmoothLight -> 30
                        R.id.maskSmoothMedium -> 60
                        else -> 120
                    }
                )
            }
            cropGroup.setOnCheckedChangeListener { _, id ->
                model.setStabilizationCropPercent(
                    when (id) {
                        R.id.maskCropNone -> 0
                        R.id.maskCropFive -> 5
                        else -> 10
                    }
                )
            }

            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskUndo).apply {
                isEnabled = maskView.canUndo()
                setOnClickListener { maskView.undo(); sheet.dismiss() }
            }
            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskRedo).apply {
                isEnabled = maskView.canRedo()
                setOnClickListener { maskView.redo(); sheet.dismiss() }
            }
            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskEraseAll)
                .setOnClickListener { maskView.beginEdit(); setMask(0); sheet.dismiss() }
            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskFillAll)
                .setOnClickListener { maskView.beginEdit(); setMask(255); sheet.dismiss() }
            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskInvert)
                .setOnClickListener { maskView.beginEdit(); invertMask(); sheet.dismiss() }
            sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.maskSheetDone)
                .setOnClickListener { sheet.dismiss() }

            sheet.show()
        }
    }

    private fun invertMask() {
        maskBitmap?.let { bmp ->
            // THE FIX: Simply invert all pixels (0 -> 255, 255 -> 0)
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            
            for (i in pixels.indices) {
                val pixel = pixels[i]
                val gray = Color.red(pixel)
                val inverted = 255 - gray
                pixels[i] = Color.argb(Color.alpha(pixel), inverted, inverted, inverted)
            }
            
            bmp.setPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            maskView.setExternalMaskBitmap(bmp)
            maskView.invalidate()
        }
    }

    private fun saveMask() {
        maskBitmap?.let { bmp ->
            val maskMat = Mat()
            Utils.bitmapToMat(bmp, maskMat)
            
            // Convert to grayscale if needed
            if (maskMat.channels() > 1) {
                val grayMat = Mat()
                org.opencv.imgproc.Imgproc.cvtColor(maskMat, grayMat, org.opencv.imgproc.Imgproc.COLOR_RGBA2GRAY)
                maskMat.release()
                model.setFirstFrameMask(grayMat)
            } else {
                model.setFirstFrameMask(maskMat)
            }
        }
    }

    private fun saveMaskAndClose(activity: MainActivity) {
        saveMask()
        activity.showToast("Mask saved")
        activity.closeMaskEditorToTransform()
    }

    override fun onDestroyView() {
        // Auto-save mask before closing
        val activity = requireActivity() as? MainActivity
        if (activity != null) {
            saveMask()
            activity.stopPreviewLoop()
        }
        
        super.onDestroyView()
        _binding = null
    }
}
