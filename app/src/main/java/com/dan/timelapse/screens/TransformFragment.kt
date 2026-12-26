package com.dan.timelapse.screens

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.dan.timelapse.Effect
import com.dan.timelapse.MainActivity
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.R
import com.dan.timelapse.data.CropRatio
import com.dan.timelapse.databinding.TrayTransformBinding
import com.dan.timelapse.stabilization.StabilizationCanvasMode
import com.dan.timelapse.stabilization.StabilizationCropOverflow
import com.dan.timelapse.stabilization.StabilizationReferenceFrame
import com.dan.timelapse.stabilization.StabilizationTrackTarget
import com.google.android.material.button.MaterialButtonToggleGroup
import java.util.Locale
import kotlin.math.roundToInt

class TransformFragment : Fragment() {
    private val model: MainViewModel by activityViewModels()
    private var _binding: TrayTransformBinding? = null
    private val binding get() = _binding!!

    private var isSyncing = false

    companion object {
        const val SMOOTHING_LIGHT_MS = 250
        const val SMOOTHING_BALANCED_MS = 500
        const val SMOOTHING_HEAVY_MS = 1000
    }

    // Landscape aspect ratios
    private val landscapeRatios = listOf(
        CropRatio.SOURCE,
        CropRatio.RATIO_16_9,
        CropRatio.RATIO_4_3,
        CropRatio.RATIO_1_1,
        CropRatio.RATIO_9_16,
        CropRatio.RATIO_4_5
    )

    // Portrait aspect ratios (swapped for 90/270 rotation)
    private val portraitRatios = listOf(
        CropRatio.SOURCE,
        CropRatio.RATIO_9_16,
        CropRatio.RATIO_4_5,
        CropRatio.RATIO_1_1,
        CropRatio.RATIO_4_3,
        CropRatio.RATIO_16_9
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = TrayTransformBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupSplitButtons()
        setupSmoothingControls()
        setupCropControls()
        setupStabilizationControls()
        observeState()
        refreshStabilizationUi()
    }

    private fun setupSmoothingControls() {
        binding.smoothingPresetGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            val ms = when (checkedId) {
                R.id.btnSmoothLight -> SMOOTHING_LIGHT_MS
                R.id.btnSmoothBalanced -> SMOOTHING_BALANCED_MS
                R.id.btnSmoothHeavy -> SMOOTHING_HEAVY_MS
                else -> return@addOnButtonCheckedListener
            }
            model.setStabilizationSmoothingMs(ms)
        }
        binding.sliderSmoothing.addOnChangeListener { _, value, fromUser ->
            val ms = value.roundToInt()
            binding.textSmoothingLabel.text = smoothingLabel(ms)
            if (fromUser) model.setStabilizationSmoothingMs(ms)
        }
    }

    private fun setupCropControls() {
        binding.sliderMaxCrop.addOnChangeListener { _, value, fromUser ->
            val percent = value.roundToInt()
            binding.textMaxCropLabel.text = getString(R.string.max_crop_value, percent)
            if (fromUser) model.setStabilizationCropPercent(percent)
        }
    }

    private fun setupStabilizationControls() {
        binding.targetGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            val target = when (checkedId) {
                R.id.btnTargetAuto -> StabilizationTrackTarget.AUTO
                R.id.btnTargetScene -> StabilizationTrackTarget.SCENE
                R.id.btnTargetStars -> StabilizationTrackTarget.STARS
                R.id.btnTargetMask -> StabilizationTrackTarget.MASK
                else -> return@addOnButtonCheckedListener
            }
            model.setStabilizationTarget(target)
        }
        binding.motionGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnMotionSmooth -> model.setAlignToFirstFrame(false)
                R.id.btnMotionLock -> model.setAlignToFirstFrame(true)
            }
        }
        binding.referenceButtonGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            val reference = when (checkedId) {
                R.id.btnReferenceFirst -> StabilizationReferenceFrame.FIRST
                R.id.btnReferenceMiddle -> StabilizationReferenceFrame.MIDDLE
                R.id.btnReferencePicked -> StabilizationReferenceFrame.PICKED
                else -> return@addOnButtonCheckedListener
            }
            model.setStabilizationReference(reference)
        }
        binding.canvasGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnCanvasCrop -> StabilizationCanvasMode.CROP_TO_FILL
                R.id.btnCanvasFixed -> StabilizationCanvasMode.FIXED_FRAME
                R.id.btnCanvasExpand -> StabilizationCanvasMode.EXPAND_CANVAS
                else -> return@addOnButtonCheckedListener
            }
            model.setStabilizationCanvasMode(mode)
        }
        binding.overflowGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncing) return@addOnButtonCheckedListener
            val overflow = when (checkedId) {
                R.id.btnOverflowReduce -> StabilizationCropOverflow.REDUCE_TO_FIT
                R.id.btnOverflowExpand -> StabilizationCropOverflow.EXPAND_CANVAS
                else -> return@addOnButtonCheckedListener
            }
            model.setStabilizationCropOverflow(overflow)
        }
        binding.switchInvertMask.setOnCheckedChangeListener { _, checked ->
            if (!isSyncing) model.setStabilizationInvertMask(checked)
        }
        binding.switchRollStabilization.setOnCheckedChangeListener { _, checked ->
            if (!isSyncing) model.setStabilizationRoll(checked)
        }
    }

    private fun setupSplitButtons() {
        binding.btnRotate.setOnClickListener { model.rotate() }

        binding.btnRatio.setOnClickListener {
            val ratios = getCurrentRatios()
            val currentRatio = model.cropRatio.value ?: CropRatio.SOURCE
            val currentIndex = ratios.indexOf(currentRatio).takeIf { it >= 0 } ?: 0
            val selectedRatio = ratios[(currentIndex + 1) % ratios.size]
            model.setCropRatio(selectedRatio)
            val ratioFloat = if (selectedRatio == CropRatio.SOURCE) null else getRatioFloat(selectedRatio)
            (activity as? MainActivity)?.applyVideoAspectRatio(ratioFloat)
        }

        binding.btnStabilize.setOnClickListener {
            val newState = !(model.isStabilized.value ?: false)
            model.setStabilization(newState)
            refreshStabilizationUi()
        }

        binding.btnStabilizeMenu.setOnClickListener {
            (activity as? MainActivity)?.openMaskEditor()
        }
    }

    private fun getRatioFloat(ratio: CropRatio): Float? = when (ratio) {
        CropRatio.RATIO_1_1 -> 1f
        CropRatio.RATIO_4_3 -> 4f / 3f
        CropRatio.RATIO_3_4 -> 3f / 4f
        CropRatio.RATIO_16_9 -> 16f / 9f
        CropRatio.RATIO_9_16 -> 9f / 16f
        CropRatio.RATIO_4_5 -> 4f / 5f
        CropRatio.RATIO_5_4 -> 5f / 4f
        CropRatio.RATIO_21_9 -> 21f / 9f
        CropRatio.RATIO_9_21 -> 9f / 21f
        CropRatio.SOURCE -> null
    }

    private fun getCurrentRatios(): List<CropRatio> {
        val outW = model.outputWidth
        val outH = model.outputHeight
        if (outW == 0 || outH == 0) return landscapeRatios
        return if (outH > outW) portraitRatios else landscapeRatios
    }

    private fun observeState() {
        binding.btnRotate.text = getString(R.string.rotate_value, model.rotation.value ?: 0)
        binding.btnRatio.text = model.cropRatio.value?.displayName ?: "Crop (original)"

        model.rotation.observe(viewLifecycleOwner) { rotation ->
            binding.btnRotate.text = getString(R.string.rotate_value, rotation)
        }
        model.cropRatio.observe(viewLifecycleOwner) { ratio ->
            binding.btnRatio.text = ratio?.displayName ?: "Crop (original)"
        }

        model.visualEffect.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.isStabilized.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationTarget.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationInvertMask.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.alignToFirstFrame.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationReference.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationRoll.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationSmoothingMs.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationCanvasMode.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationCropOverflow.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationZoom.observe(viewLifecycleOwner) { refreshStabilizationUi() }
        model.stabilizationStatus.observe(viewLifecycleOwner) { status ->
            binding.textStabilizationStatus.text =
                status.ifBlank { getString(R.string.stabilization_status_pending) }
        }
    }

    private fun refreshStabilizationUi() {
        if (_binding == null) return
        val effect = model.visualEffect.value ?: Effect.NONE
        val builtIn = effect.hasBuiltInAlignment
        val userEnabled = model.isStabilized.value == true
        val enabled = builtIn || userEnabled
        binding.textAlignmentBuiltIn.isVisible = builtIn
        binding.stabilizationSection.isVisible = !builtIn
        // Canvas policy is shown for built-in alignment effects even though the
        // external Stabilize toggle is hidden; those processors always align.
        binding.canvasSection.isVisible = enabled
        if (!builtIn) {
            applyStabilizeState(userEnabled)
            binding.stabilizationControls.isVisible = userEnabled
        }
        if (!enabled) return

        val target = model.stabilizationTarget.value ?: StabilizationTrackTarget.AUTO
        val lock = model.alignToFirstFrame.value == true
        val canvasMode =
            model.stabilizationCanvasMode.value ?: StabilizationCanvasMode.CROP_TO_FILL
        val overflow = model.stabilizationCropOverflow.value
            ?: StabilizationCropOverflow.EXPAND_CANVAS
        val reference = model.stabilizationReference.value
            ?: StabilizationReferenceFrame.FIRST
        val smoothingMs = (model.stabilizationSmoothingMs.value ?: 500)
            .coerceIn(150, 1500)
        val cropPercent = (((model.stabilizationZoom.value ?: 1.10f) - 1f) * 100f)
            .roundToInt().coerceIn(5, 25)

        isSyncing = true
        try {
            syncGroup(
                binding.targetGroup,
                when (target) {
                    StabilizationTrackTarget.AUTO -> R.id.btnTargetAuto
                    StabilizationTrackTarget.SCENE -> R.id.btnTargetScene
                    StabilizationTrackTarget.STARS -> R.id.btnTargetStars
                    StabilizationTrackTarget.MASK -> R.id.btnTargetMask
                }
            )
            syncGroup(
                binding.motionGroup,
                if (lock) R.id.btnMotionLock else R.id.btnMotionSmooth
            )
            syncGroup(
                binding.referenceButtonGroup,
                when (reference) {
                    StabilizationReferenceFrame.FIRST -> R.id.btnReferenceFirst
                    StabilizationReferenceFrame.MIDDLE -> R.id.btnReferenceMiddle
                    StabilizationReferenceFrame.PICKED -> R.id.btnReferencePicked
                }
            )
            syncGroup(
                binding.canvasGroup,
                when (canvasMode) {
                    StabilizationCanvasMode.CROP_TO_FILL -> R.id.btnCanvasCrop
                    StabilizationCanvasMode.FIXED_FRAME -> R.id.btnCanvasFixed
                    StabilizationCanvasMode.EXPAND_CANVAS -> R.id.btnCanvasExpand
                }
            )
            syncGroup(
                binding.overflowGroup,
                when (overflow) {
                    StabilizationCropOverflow.REDUCE_TO_FIT -> R.id.btnOverflowReduce
                    StabilizationCropOverflow.EXPAND_CANVAS -> R.id.btnOverflowExpand
                }
            )
            val presetId = when (smoothingMs) {
                SMOOTHING_LIGHT_MS -> R.id.btnSmoothLight
                SMOOTHING_BALANCED_MS -> R.id.btnSmoothBalanced
                SMOOTHING_HEAVY_MS -> R.id.btnSmoothHeavy
                else -> null
            }
            syncGroup(binding.smoothingPresetGroup, presetId)

            binding.switchInvertMask.isChecked =
                model.stabilizationInvertMask.value == true
            binding.switchRollStabilization.isChecked =
                model.stabilizationRoll.value != false

            val sliderMs = (150 + ((smoothingMs - 150) / 50f).roundToInt() * 50)
                .coerceIn(150, 1500)
            if (binding.sliderSmoothing.value != sliderMs.toFloat()) {
                binding.sliderSmoothing.value = sliderMs.toFloat()
            }
            binding.textSmoothingLabel.text = smoothingLabel(sliderMs)

            if (binding.sliderMaxCrop.value != cropPercent.toFloat()) {
                binding.sliderMaxCrop.value = cropPercent.toFloat()
            }
            binding.textMaxCropLabel.text =
                getString(R.string.max_crop_value, cropPercent)
        } finally {
            isSyncing = false
        }

        binding.switchInvertMask.isVisible = target == StabilizationTrackTarget.MASK
        binding.stabilizationSmoothingGroup.isVisible = !lock
        binding.referenceGroup.isVisible = lock
        binding.cropFillGroup.isVisible = canvasMode == StabilizationCanvasMode.CROP_TO_FILL

        // Keep selected-state visibility coherent after a mode/target change.
        if (!builtIn) binding.splitPillStabilize.isVisible = true
    }

    private fun syncGroup(group: MaterialButtonToggleGroup, id: Int?) {
        if (id == null) {
            group.clearChecked()
        } else if (group.checkedButtonId != id) {
            group.check(id)
        }
    }

    private fun smoothingLabel(ms: Int): String {
        val seconds = String.format(Locale.US, "%.2f", ms / 1000.0)
        return getString(R.string.smoothing_value, seconds)
    }

    private fun applyStabilizeState(enabled: Boolean) {
        val btn = binding.btnStabilize
        btn.text = getString(if (enabled) R.string.stabilize_on else R.string.stabilize_off)
        btn.setIconResource(if (enabled) R.drawable.ic_stabilize else R.drawable.ic_stabilize_off)
        btn.alpha = 1f
        val primary = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.colorPrimary)
        val onPrimary = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.colorOnPrimary)
        val onSurface = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.colorOnSurface)
        val onSurfaceVariant = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.colorOnSurfaceVariant)
        val outline = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.colorOutline)
        if (enabled) {
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(primary)
            btn.setTextColor(onPrimary)
            btn.iconTint = android.content.res.ColorStateList.valueOf(onPrimary)
            btn.strokeWidth = 0
        } else {
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            btn.setTextColor(onSurface)
            btn.iconTint = android.content.res.ColorStateList.valueOf(onSurfaceVariant)
            btn.strokeWidth = (resources.displayMetrics.density * 1.2f).toInt()
            btn.strokeColor = android.content.res.ColorStateList.valueOf(outline)
        }
    }

    override fun onPause() {
        super.onPause()
        model.pausePlayback()
    }

    override fun onResume() {
        super.onResume()
        view?.post {
            val activity = requireActivity() as? MainActivity
            if (activity?.isPlayingOriginalVideo == true) {
                val savedRotation = model.rotation.value ?: 0
                val savedCropRatio = model.cropRatio.value
                activity.applyVideoRotation(savedRotation)
                val ratioFloat = savedCropRatio?.let { getRatioFloat(it) }
                activity.applyVideoAspectRatio(ratioFloat)
            }
        }
        refreshStabilizationUi()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
