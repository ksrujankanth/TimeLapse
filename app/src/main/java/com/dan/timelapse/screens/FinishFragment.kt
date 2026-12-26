package com.dan.timelapse.screens

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import com.dan.timelapse.Effect
import com.dan.timelapse.MainActivity
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.R
import com.dan.timelapse.VideoProcessor
import com.dan.timelapse.databinding.TrayFinishBinding
import com.dan.timelapse.export.ProcessedFrameSink
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.ImagesFramesInput
import com.dan.timelapse.output.ImageOutputFormat
import com.dan.timelapse.utils.InputSpeed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FinishFragment : AppFragment() {

    private var _binding: TrayFinishBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = TrayFinishBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupSplitButtons()
        setupH265Support()
        setupAdvancedPanel()

        model.isSaveReady.observe(viewLifecycleOwner, Observer { isReady ->
            updateView(isReady)
        })

        // A setting changed after a render (e.g. input speed) leaves the file on
        // disk stale; Save/Share must not hand it over as if it were current.
        model.isRenderValid.observe(viewLifecycleOwner) {
            updateView(model.isSaveReady.value == true)
        }

        model.toastMessage.observe(viewLifecycleOwner) { message ->
            showToast(message)
        }
        
        // Observe processed image for MFSR output
        model.processedImageUri.observe(viewLifecycleOwner) { uri ->
            if (uri != null) {
                model.isPlaying.postValue(false)
                // The image display is handled in MainActivity's processedImageUri observer
                // VideoView is NOT hidden - it stays visible but covered by the high-res image
            }
        }
        
        // Update image helper text when selected frame changes
        model.selectedFramePositionMs.observe(viewLifecycleOwner) {
            updateImageHelperText()
        }
        model.imageOutputFormat.observe(viewLifecycleOwner) {
            updateImageHelperText()
        }

        // Observe all video settings for dynamic subtext
        model.resolution.observe(viewLifecycleOwner) { updateHelperText() }
        model.outputFps.observe(viewLifecycleOwner) { updateHelperText() }
        model.encodingH265.observe(viewLifecycleOwner) { updateHelperText() }

        updateView(model.isSaveReady.value ?: false)
        // Don't auto-play - wait for user to click
        
        // Disable video buttons for MFSR (image-only output)
        model.visualEffect.observe(viewLifecycleOwner) {
            updateView(model.isSaveReady.value == true)
        }
        // The still section works from the current preview, so it must refresh when
        // media is loaded rather than only when a render finishes.
        model.framesInput.observe(viewLifecycleOwner) {
            updateView(model.isSaveReady.value == true)
        }
    }

    private fun setupSplitButtons() {
        val activity = requireActivity() as? MainActivity

        // Share Video Button (60%)
        binding.btnShareVideo.setOnClickListener {
            if (model.isSaveReady.value == true) {
                activity?.shareVideo()
            }
        }

        // Save to Gallery Button (20%)
        binding.btnSaveVideoGallery.setOnClickListener {
            if (model.isSaveReady.value == true) {
                model.saveVideoToGallery(model.getFormattedExportName("mp4"))
                showToast(getString(R.string.toast_saving_video))
            }
        }

        // Video Settings Button (20%)
        binding.btnVideoSettings.setOnClickListener {
            showVideoSettingsSheet()
        }

        // Share Image Button (60%)
        binding.btnShareImage.setOnClickListener {
            if (stillNeedsRender()) {
                model.pendingFullResAction = "SHARE"
                showToast(getString(R.string.toast_rendering_fullres))
                model.triggerFullResRender()
            } else {
                // Prefer the actual rendered image on disk (MFSR output or a previous
                // full-res still). Falling back to the preview bitmap downscales a
                // 40MP MFSR result to 2048px.
                val renderedImage = model.getProcessedImageFile()
                if (renderedImage != null) {
                    (requireActivity() as? MainActivity)?.shareFileUri(renderedImage)
                } else {
                    val bitmap = activity?.getRenderedVideoFrame()
                        ?: activity?.getSelectedSourceFrameBitmap()
                        ?: activity?.getCurrentPreviewBitmap()
                    bitmap?.let { activity?.shareImage(it) } ?: showToast(getString(R.string.toast_no_image))
                }
            }
        }

        // Save Image to Gallery Button (20%)
        binding.btnSaveImageGallery.setOnClickListener {
            if (stillNeedsRender()) {
                model.pendingFullResAction = "SAVE"
                showToast(getString(R.string.toast_rendering_fullres))
                model.triggerFullResRender()
            } else {
                val renderedImage = model.getProcessedImageFile()
                if (renderedImage != null) {
                    val imageName = model.getFormattedExportName(renderedImage.extension)
                    model.saveFileToGalleryAsImage(renderedImage, imageName)
                    showToast(getString(R.string.toast_saving_image))
                } else {
                    // This branch has no rendered Mat, so it can only encode the
                    // 8-bit preview bitmap. JPEG is the honest format for that.
                    val imageName = model.getFormattedExportName("jpg")
                    val bitmap = activity?.getRenderedVideoFrame()
                        ?: activity?.getSelectedSourceFrameBitmap()
                        ?: activity?.getCurrentPreviewBitmap()
                    bitmap?.let {
                        model.saveImageToGallery(it, imageName)
                        showToast(getString(R.string.toast_saving_image))
                    } ?: showToast(getString(R.string.toast_no_image))
                }
            }
        }

        // Image Settings Button (20%): Save format + frame picker
        binding.btnImageSettings.setOnClickListener {
            showImageSettingsSheet()
        }
    }

    // The sheet owns the layout params, so there is no real parent to inflate against.
    @SuppressLint("InflateParams")
    private fun showVideoSettingsSheet() {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
        val sheetView = layoutInflater.inflate(R.layout.dialog_video_settings, null)
        sheet.setContentView(sheetView)

        val h265 = sheetView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switchH265Settings
        )
        val unsupported = sheetView.findViewById<android.widget.TextView>(
            R.id.textH265SettingsUnsupported
        )
        val group = sheetView.findViewById<android.widget.RadioGroup>(R.id.resolutionGroup)
        val res4k = sheetView.findViewById<com.google.android.material.radiobutton.MaterialRadioButton>(
            R.id.res4k
        )

        val supported = model.isH265Supported.value ?: false
        h265.isEnabled = supported
        unsupported.visibility = if (supported) View.GONE else View.VISIBLE
        h265.isChecked = supported && model.encodingH265.value == true

        val checkedId = when (model.resolution.value) {
            com.dan.timelapse.utils.Settings.RES_720P -> R.id.res720p
            com.dan.timelapse.utils.Settings.RES_4K -> R.id.res4k
            else -> R.id.res1080p
        }
        group.check(checkedId)

        // 4K is a downscale-only cap. Disable it when the source cannot supply it.
        val input = model.framesInput.value
        val sourceLongEdge = if (input != null) maxOf(input.width, input.height) else 0
        val can4k = sourceLongEdge >= 3840 || input == null
        res4k.isEnabled = can4k
        if (!can4k && group.checkedRadioButtonId == R.id.res4k) {
            // A 4K request cannot survive a smaller source: the renderer only
            // downscales. Fall back to 1080p rather than leaving a disabled radio
            // selected while the model still claims 4K.
            model.setResolution(com.dan.timelapse.utils.Settings.RES_1080P)
            updateHelperText()
            group.check(R.id.res1080p)
        }

        // Set the listeners after the initial check so opening the sheet never
        // triggers a spurious re-render.
        h265.setOnCheckedChangeListener { _, isChecked ->
            if (!supported) return@setOnCheckedChangeListener
            model.setEncodingH265(isChecked)
            sheet.dismiss()
            requestReRender(
                getString(
                    if (isChecked) R.string.reencoding_h265 else R.string.reencoding_h264
                )
            )
        }
        group.setOnCheckedChangeListener { _, id ->
            val res = when (id) {
                R.id.res720p -> com.dan.timelapse.utils.Settings.RES_720P
                R.id.res4k -> com.dan.timelapse.utils.Settings.RES_4K
                else -> com.dan.timelapse.utils.Settings.RES_1080P
            }
            if (model.resolution.value != res) {
                model.setResolution(res)
                updateHelperText()
                sheet.dismiss()
                requestReRender(
                    getString(
                        R.string.rerendering_at, resolutionLabel(res)
                    )
                )
            }
        }
        val advancedSwitch = sheetView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switchAdvancedSettings
        )
        advancedSwitch.isChecked = binding.panelAdvancedVideo.visibility == View.VISIBLE
        advancedSwitch.setOnCheckedChangeListener { _, isChecked ->
            binding.panelAdvancedVideo.visibility = if (isChecked) View.VISIBLE else View.GONE
            sheet.dismiss()
        }
        sheetView.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.btnVideoSettingsDone
        ).setOnClickListener { sheet.dismiss() }

        sheet.show()
    }

    // The sheet owns the layout params, so there is no real parent to inflate against.
    @SuppressLint("InflateParams")
    private fun showImageSettingsSheet() {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
        val sheetView = layoutInflater.inflate(R.layout.dialog_image_settings, null)
        sheet.setContentView(sheetView)

        val group = sheetView.findViewById<android.widget.RadioGroup>(R.id.imageFormatGroup)
        val selected = model.imageOutputFormat.value ?: ImageOutputFormat.AUTO
        val checkedId = when (selected) {
            ImageOutputFormat.AUTO -> R.id.formatAuto
            ImageOutputFormat.DNG -> R.id.formatDng
            ImageOutputFormat.TIFF -> R.id.formatTiff
            ImageOutputFormat.PNG -> R.id.formatPng
            ImageOutputFormat.JPEG -> R.id.formatJpeg
        }
        group.check(checkedId)

        // DNG/TIFF are advanced, source-specific formats. Regular JPEG/video
        // users see Auto/JPEG/PNG first; DNG and TIFF appear automatically for
        // RAW or high-bit sources (or when one is already selected), and any
        // user can reveal them explicitly with "More formats".
        val input = model.framesInput.value
        val isRawSource = (input as? ImagesFramesInput)?.hasRawFrames == true
        val isHighBitSource = input?.isHighBitDepth == true
        val dngRow = sheetView.findViewById<View>(R.id.formatDng)
        val tiffRow = sheetView.findViewById<View>(R.id.formatTiff)
        val moreButton = sheetView.findViewById<View>(R.id.btnMoreFormats)
        val advancedByDefault = isRawSource || isHighBitSource ||
            selected == ImageOutputFormat.DNG || selected == ImageOutputFormat.TIFF
        fun showAdvanced(visible: Boolean) {
            val visibility = if (visible) View.VISIBLE else View.GONE
            dngRow.visibility = visibility
            tiffRow.visibility = visibility
            moreButton.visibility = if (visible) View.GONE else View.VISIBLE
        }
        showAdvanced(advancedByDefault)
        moreButton.setOnClickListener { showAdvanced(true) }

        val resolved = model.resolvedImageOutputFormat()
        val formatNote = if (selected == ImageOutputFormat.AUTO) {
            getString(R.string.format_helper_auto, resolved.label)
        } else {
            getString(R.string.format_helper_selected, selected.label)
        }
        val helperParts = mutableListOf(
            formatNote,
            getString(R.string.format_helper_16bit)
        )
        if (resolvedEffect().baseEffect == Effect.LIGHTEST_PIXELS) {
            helperParts.add(getString(R.string.format_helper_light_trails))
        }
        sheetView.findViewById<android.widget.TextView>(R.id.textFormatHelper).text =
            helperParts.joinToString("\n")

        group.setOnCheckedChangeListener { _, id ->
            val format = when (id) {
                R.id.formatAuto -> ImageOutputFormat.AUTO
                R.id.formatDng -> ImageOutputFormat.DNG
                R.id.formatTiff -> ImageOutputFormat.TIFF
                R.id.formatPng -> ImageOutputFormat.PNG
                else -> ImageOutputFormat.JPEG
            }
            sheet.dismiss()
            (requireActivity() as? MainActivity)?.applyImageOutputFormat(format)
        }
        sheetView.findViewById<View>(R.id.rowPickFrame).setOnClickListener {
            sheet.dismiss()
            (requireActivity() as? MainActivity)?.enterFrameSelectionMode()
        }
        // Export all frames: available for any loaded source (video or image
        // sequence), except effects that produce ONE still image — there is no
        // rendered frame sequence to export for Clean Stack, Star Stack or MFSR.
        val exportRow = sheetView.findViewById<View>(R.id.rowExportFrames)
        val exportInput = model.framesInput.value
        exportRow.visibility =
            if (exportInput != null && !resolvedEffect().isStillOnly) View.VISIBLE else View.GONE
        exportRow.setOnClickListener {
            sheet.dismiss()
            showFramesExportDialog()
        }
        sheetView.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.btnImageSettingsDone
        ).setOnClickListener { sheet.dismiss() }

        sheet.show()
    }

    // ── Export all frames (processed output) ────────────────────────────────

    private var framesExportDialog: androidx.appcompat.app.AlertDialog? = null
    private var framesExportObserver: Observer<Int>? = null

    private fun showFramesExportDialog() {
        if (model.isProcessing.value == true) {
            showToast(getString(R.string.export_frames_busy))
            return
        }
        val input = model.framesInput.value ?: return
        val effect = resolvedEffect()
        if (effect.isStillOnly) {
            showToast(getString(R.string.export_frames_still_effect))
            return
        }
        val format = model.resolvedImageOutputFormat()
        val frames = plannedOutputFrames(input, effect)
        if (frames < 2) {
            showToast(getString(R.string.finish_video_not_ready))
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_export_frames, null)
        val nameField = dialogView.findViewById<android.widget.EditText>(R.id.exportFramesName)
        val defaultName = input.name.substringBeforeLast(".")
            .ifBlank { "frames" } + "_frames"
        nameField.setText(defaultName)

        val dims = "${model.outputWidth}×${model.outputHeight}"
        dialogView.findViewById<android.widget.TextView>(R.id.exportFramesSummary).text =
            resources.getQuantityString(
                R.plurals.export_frames_summary, frames, frames, dims, format.label
            )
        dialogView.findViewById<android.widget.TextView>(R.id.exportFramesEstimate).text =
            getString(R.string.export_frames_estimate, humanBytes(estimateBytes(frames, format)))

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.export_all_frames)
            .setView(dialogView)
            .setPositiveButton(R.string.export_frames_start) { _, _ ->
                val typed = nameField.text?.toString().orEmpty()
                val base = typed.ifBlank { defaultName }
                startFramesExport(input, uniqueFolderName(base), format, frames)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun resolvedEffect(): Effect {
        val base = model.visualEffect.value ?: Effect.NONE
        return if (model.isEndless.value == true) base.toEndless() else base
    }

    /** Output frames this render will produce, matching VideoProcessor's arithmetic. */
    private fun plannedOutputFrames(input: FramesInput, effect: Effect): Int {
        val last = (input.size - 1).coerceAtLeast(0)
        val trim = model.trimRange.value ?: Pair(1f, input.size.toFloat())
        val start = (trim.first.toInt() - 1).coerceIn(0, last)
        val end = (trim.second.toInt() - 1).coerceIn(start, last)
        val stride = InputSpeed.strideFor(effect, model.skipFrames.value ?: 1)
        val delivered = InputSpeed.deliveredCount(end - start + 1, stride)
        val window = InputSpeed.effectiveWindow(model.frameBlending.value ?: 10, delivered)
        return if (effect.usesStackWindow) {
            InputSpeed.windowedOutputCount(delivered, window)
        } else {
            delivered
        }
    }

    /** Rough per-format estimate; the dialog says "~" because content compressibility varies. */
    private fun estimateBytes(frames: Int, format: ImageOutputFormat): Long {
        val px = model.outputWidth.toLong() * model.outputHeight.toLong()
        val bytesPerPixel = when (format) {
            ImageOutputFormat.DNG -> 6.0   // uncompressed 3×16-bit linear
            ImageOutputFormat.TIFF -> 3.0  // uncompressed 8-bit RGB
            ImageOutputFormat.PNG -> 2.0   // lossless, photographic content
            else -> 0.15                   // JPEG q95
        }
        return (px * bytesPerPixel * frames).toLong()
    }

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
        else -> "%.0f KB".format(bytes / 1000.0)
    }

    /** Never reuse a folder: suffix _2, _3… until the RELATIVE_PATH is unused. */
    private fun uniqueFolderName(base: String): String {
        val sanitized = ProcessedFrameSink.sanitize(base)
        val resolver = requireContext().contentResolver
        val collection = android.provider.MediaStore.Images.Media
            .getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        for (suffix in 1..99) {
            val candidate = if (suffix == 1) sanitized else "${sanitized}_$suffix"
            val path = ProcessedFrameSink.relativePathFor(candidate)
            val exists = try {
                resolver.query(
                    collection,
                    arrayOf(android.provider.MediaStore.Images.Media._ID),
                    "${android.provider.MediaStore.Images.Media.RELATIVE_PATH} = ?",
                    arrayOf(path),
                    null
                )?.use { it.moveToFirst() } ?: false
            } catch (e: Exception) {
                false
            }
            if (!exists) return candidate
        }
        return "${sanitized}_${System.currentTimeMillis()}"
    }

    private fun startFramesExport(
        input: FramesInput,
        folderName: String,
        format: ImageOutputFormat,
        plannedFrames: Int
    ) {
        model.resetProcessingState()
        val appContext = requireContext().applicationContext
        val sink = ProcessedFrameSink(
            context = appContext,
            folderName = folderName,
            format = format,
            rawMetadataSource = input.rawMetadataSource,
            cancelCheck = { model.isProcessingCancelled.value == true }
        )
        val processor = VideoProcessor(
            model, requireActivity(), model.outputWidth, model.outputHeight
        )
        processor.onProgress = { current, total ->
            val percent = if (total > 0) (current * 100 / total) else 0
            model.updateRenderProgress(percent)
        }

        showFramesExportProgress(plannedFrames)
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = processor.startRendering("", sink)
            withContext(Dispatchers.Main) {
                dismissFramesExportProgress()
                val cancelled = model.isProcessingCancelled.value == true
                val folder = sink.folderRelativePath()
                when {
                    cancelled -> showToast(
                        resources.getQuantityString(
                            R.plurals.export_frames_cancelled, sink.framesWritten(), sink.framesWritten()
                        )
                    )
                    !ok && sink.framesWritten() == 0 -> showToast(
                        processor.failureMessage ?: getString(R.string.finish_video_not_ready)
                    )
                    sink.framesFailed() > 0 -> showToast(
                        resources.getQuantityString(
                            R.plurals.export_frames_failed, sink.framesFailed(), sink.framesFailed()
                        )
                    )
                    else -> showToast(
                        resources.getQuantityString(
                            R.plurals.export_frames_complete,
                            sink.framesWritten(), sink.framesWritten(), folder
                        )
                    )
                }
            }
        }
    }

    private fun showFramesExportProgress(frameCount: Int) {
        dismissFramesExportProgress()
        if (!isAdded) return
        val dialogView = layoutInflater.inflate(R.layout.dialog_export_frames_progress, null)
        val bar = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(
            R.id.exportFramesProgressBar
        )
        val percentLabel = dialogView.findViewById<android.widget.TextView>(R.id.exportFramesPercent)

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.export_frames_progress_title)
            .setMessage(resources.getQuantityString(
                R.plurals.export_frames_progress_message, frameCount, frameCount
            ))
            .setView(dialogView)
            .setNegativeButton(R.string.cancel) { _, _ -> model.cancelProcessing() }
            .setCancelable(false)
            .create()
        framesExportDialog = dialog
        dialog.show()

        val observer = Observer<Int> { percent ->
            val safe = percent.coerceIn(0, 100)
            bar.setProgressCompat(safe, true)
            percentLabel.text = getString(R.string.export_frames_percent, safe)
        }
        framesExportObserver = observer
        model.renderProgress.observe(viewLifecycleOwner, observer)
    }

    private fun dismissFramesExportProgress() {
        framesExportObserver?.let { observer ->
            if (isAdded) model.renderProgress.removeObserver(observer)
        }
        framesExportObserver = null
        framesExportDialog?.dismiss()
        framesExportDialog = null
    }

    private fun resolutionLabel(res: Int): String = when (res) {
        com.dan.timelapse.utils.Settings.RES_720P -> "720p"
        com.dan.timelapse.utils.Settings.RES_4K -> "4K"
        else -> "1080p"
    }

    /**
     * The Finish tab shows the settings of the file that is about to be saved.
     * Changing one of them must re-apply it, otherwise Save/Share silently
     * writes the previously rendered file. FPS-only changes are handled by the
     * fast remux path in MainActivity; the rest re-render.
     */
    private fun requestReRender(message: String) {
        if (model.framesInput.value == null) return
        showToast(message)
        model.triggerStudioProcess()
    }

    private fun updateHelperText() {
        val resolution = when (model.resolution.value) {
            com.dan.timelapse.utils.Settings.RES_720P -> "720p"
            com.dan.timelapse.utils.Settings.RES_1080P -> "1080p"
            com.dan.timelapse.utils.Settings.RES_4K -> "4K"
            else -> "1080p"
        }
        val fps = model.outputFps.value ?: 30
        
        // Build modifiers string dynamically
        val modifiers = StringBuilder()
        if (model.encodingH265.value == true) {
            modifiers.append(", HEVC")
        }
        
        binding.textVideoHelper.text = getString(R.string.helper_video_specs, resolution, fps, modifiers.toString())
    }

    // showImageSettingsMenu removed in favor of direct UI overlay

    private var syncingH265Switch = false

    private fun setupH265Support() {
        model.checkHardwareSupport(requireContext())
        model.isH265Supported.observe(viewLifecycleOwner) { supported ->
            binding.switchH265.isEnabled = supported
            binding.switchH265Sublabel.visibility = if (supported) View.GONE else View.VISIBLE
            if (!supported) {
                syncingH265Switch = true
                binding.switchH265.isChecked = false
                syncingH265Switch = false
                // Never leave the model claiming HEVC on hardware that cannot encode it.
                if (model.encodingH265.value == true) {
                    model.setEncodingH265(false)
                }
            }
        }

        model.encodingH265.observe(viewLifecycleOwner) { isEnabled ->
            if (binding.switchH265.isChecked != isEnabled) {
                syncingH265Switch = true
                binding.switchH265.isChecked = isEnabled
                syncingH265Switch = false
            }
            updateHelperText()
        }

        binding.switchH265.setOnCheckedChangeListener { _, isChecked ->
            if (syncingH265Switch) return@setOnCheckedChangeListener
            model.setEncodingH265(isChecked)
            requestReRender("Re-encoding with ${if (isChecked) "H.265" else "H.264"}...")
        }
    }

    private fun setupAdvancedPanel() {
        // Hidden by default; the "Advanced settings" menu item toggles it.
        binding.panelAdvancedVideo.visibility = View.GONE

        // Bitrate slider: 1..100% of the resolution/fps-aware baseline bitrate.
        val initialQuality = (model.fileQuality.value ?: 90).coerceIn(1, 100)
        binding.sliderBitrate.value = initialQuality.toFloat()
        binding.textBitrateLabel.text = getString(R.string.label_bitrate_value, initialQuality)
        binding.sliderBitrate.addOnChangeListener { _, value, _ ->
            binding.textBitrateLabel.text = getString(R.string.label_bitrate_value, value.toInt())
        }
        binding.sliderBitrate.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {}

            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                model.setFileQuality(slider.value.toInt())
                requestReRender("Re-encoding at ${slider.value.toInt()}% bitrate...")
            }
        })

        // FPS slider: 1..60. Changing FPS alone is a fast timestamp remux.
        val initialFps = (model.outputFps.value ?: 30).coerceIn(1, 60)
        binding.sliderFps.valueFrom = 1f
        binding.sliderFps.valueTo = 60f
        binding.sliderFps.value = initialFps.toFloat()
        binding.textFpsLabel.text = getString(R.string.label_frame_rate_value, initialFps)
        binding.sliderFps.addOnChangeListener { _, value, _ ->
            binding.textFpsLabel.text = getString(R.string.label_frame_rate_value, value.toInt())
        }
        binding.sliderFps.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {}

            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                val fps = slider.value.toInt().coerceIn(1, 60)
                model.setOutputFps(fps)
                // Keep the live preview speed in step with the export rate.
                model.setPreviewFps(fps)
                requestReRender("Changing frame rate to $fps fps...")
            }
        })
    }

    /**
     * True when the still must be rendered before it can be shared or saved.
     *
     * A rendered still whose settings changed since (new effect, intensity, input
     * speed…) holds pixels from the OLD settings, so re-render it from the current
     * ones instead of shipping it. A still that was never rendered is NOT stale:
     * the handlers fall back to the current frame, and blocking that would hide a
     * working action.
     */
    private fun stillNeedsRender(): Boolean {
        val format = model.resolvedImageOutputFormat()
        val rendered = model.getProcessedImageFile()
        val stale = rendered != null && model.isStillRenderValid.value != true
        return model.isFullResExportEnabled.value == true ||
            (format != ImageOutputFormat.JPEG && rendered == null) ||
            stale
    }

    private fun updateView(isReady: Boolean) {
        val isMFSR = model.visualEffect.value == Effect.SUPER_RESOLUTION
        // `isReady` only says a render happened. It must ALSO match the current
        // settings: after an input-speed change the file on disk is from the old
        // speed, and Save/Share would publish the wrong clip.
        val videoFresh = model.isRenderValid.value == true
        val videoReady = isReady && !isMFSR && videoFresh &&
            model.processedVideoUri.value != null
        // A still can be exported from the live preview even before a video render:
        // the image handler already has that fallback. Gating it on videoReady hid a
        // working action behind a disabled button.
        val hasMedia = model.framesInput.value != null

        // Let Material draw the disabled state. The old code ALSO multiplied alpha by
        // 0.38-0.4 on top of the disabled container tint, so a disabled Share button
        // was a barely visible smudge instead of a legible "not yet" state.
        binding.btnShareVideo.isEnabled = videoReady
        binding.btnShareImage.isEnabled = hasMedia
        binding.btnSaveVideoGallery.isEnabled = videoReady
        binding.btnSaveImageGallery.isEnabled = hasMedia
        binding.btnVideoSettings.isEnabled = !isMFSR
        binding.btnShareVideo.alpha = 1f
        binding.btnSaveVideoGallery.alpha = 1f
        binding.btnVideoSettings.alpha = 1f
        binding.btnShareImage.alpha = 1f
        binding.btnSaveImageGallery.alpha = 1f

        binding.tvVideoHint.visibility = if (videoReady) View.GONE else View.VISIBLE
        val staleVideo = isReady && !isMFSR && !videoFresh &&
            model.processedVideoUri.value != null
        binding.tvVideoHint.text = getString(
            when {
                isMFSR -> R.string.finish_video_mfsr
                staleVideo -> R.string.finish_video_stale
                else -> R.string.finish_video_not_ready
            }
        )
        
        // Update helper text with resolution info
        val resolution = when (model.resolution.value) {
            com.dan.timelapse.utils.Settings.RES_720P -> "720p"
            com.dan.timelapse.utils.Settings.RES_1080P -> "1080p"
            com.dan.timelapse.utils.Settings.RES_4K -> "4K"
            else -> "1080p"
        }
        val fps = model.outputFps.value ?: 30
        
        // Build modifiers string dynamically
        val modifiers = StringBuilder()
        if (model.encodingH265.value == true) {
            modifiers.append(", HEVC")
        }
        
        binding.textVideoHelper.text = getString(R.string.helper_video_specs, resolution, fps, modifiers.toString())
        
        // Update image helper text with selected frame info
        updateImageHelperText()
    }    
    private fun updateImageHelperText() {
        val input = model.framesInput.value
        val frameIndex = model.resolveSelectedSourceFrameIndex()
        val frameText = if (frameIndex != null && input != null) {
            if (model.processedVideoUri.value != null &&
                input is com.dan.timelapse.framesinput.VideoFramesInput) {
                val totalSeconds = model.renderedPositionMsForSourceFrame(frameIndex) / 1000
                val minutes = totalSeconds / 60
                val seconds = totalSeconds % 60
                "Frame %d/%d (%d:%02d)".format(frameIndex + 1, input.size, minutes, seconds)
            } else {
                "Frame ${frameIndex + 1} of ${input.size}"
            }
        } else {
            getString(R.string.current_frame)
        }
        val format = model.resolvedImageOutputFormat()
        val requested = model.imageOutputFormat.value ?: ImageOutputFormat.AUTO
        binding.textImageHelper.text = if (requested == ImageOutputFormat.AUTO) {
            getString(R.string.helper_image_auto_format, frameText, format.label)
        } else {
            getString(R.string.helper_image_format, frameText, format.label)
        }
    }

    override fun onResume() {
        super.onResume()
        updateView(model.isSaveReady.value ?: false)
    }

    override fun onDestroyView() {
        dismissFramesExportProgress()
        super.onDestroyView()
        _binding = null
    }
}
