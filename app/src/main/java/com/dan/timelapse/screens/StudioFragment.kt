package com.dan.timelapse.screens

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import android.view.MotionEvent
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.dan.timelapse.Effect
import com.dan.timelapse.MainActivity
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.R
import com.dan.timelapse.databinding.TrayStudioBinding
import com.dan.timelapse.framesinput.FramesInput
import com.dan.timelapse.framesinput.VideoFramesInput
import com.dan.timelapse.ui.EffectPickerDialog
import com.dan.timelapse.utils.InputSpeed
import kotlin.math.roundToInt

class StudioFragment : Fragment() {
    private val model: MainViewModel by activityViewModels()
    private var _binding: TrayStudioBinding? = null
    private val binding get() = _binding!!

    // Spinner position -> Effect. Effect.UI_ORDER is the single source of truth for the
    // picker order, so the labels, the previews and the render cannot drift apart.
    private val effectOrdinals: IntArray = Effect.UI_ORDER.map { it.ordinal }.toIntArray()

    /** Hardware ceiling for Intensity, set once from total RAM. */
    private var samplingMaxByRam = 30f

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = TrayStudioBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupSliderMaxBasedOnRAM()
        setupEffects()
        setupGenerateButton()
        setupScaleControls()
        setupEffectControlGroups()

        binding.buttonStarRuns.setOnClickListener {
            (requireActivity() as? com.dan.timelapse.MainActivity)
                ?.onStarStackRunsClicked()
        }
        model.starRunLabel.observe(viewLifecycleOwner) { label ->
            binding.buttonStarRuns.text =
                label ?: getString(R.string.star_runs_auto)
        }
    }

    private fun setupSliderMaxBasedOnRAM() {
        val activityManager = requireActivity().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        val totalMemoryGB = memoryInfo.totalMem / (1024.0 * 1024.0 * 1024.0)

        // High-end device: 6GB+ RAM = 30 max, Lower-end: 20 max
        val maxSliderValue = if (totalMemoryGB >= 6.0) 30f else 20f
        samplingMaxByRam = maxSliderValue
        binding.sliderSampling.valueTo = maxSliderValue

        // Ensure current value doesn't exceed new max
        if (binding.sliderSampling.value > maxSliderValue) {
            binding.sliderSampling.value = maxSliderValue.toFloat()
        }
    }

    private fun setupEffects() {
        // The picker is a full-screen gallery, not a dropdown: twelve animated previews
        // cannot be shown at a legible size inside a popup anchored to this field.
        binding.spinnerEffect.setOnClickListener { showEffectPicker() }
        binding.spinnerEffectLayout.setEndIconOnClickListener { showEffectPicker() }

        // Get current effect ordinal and find matching spinner position
        val currentEffectOrdinal = model.visualEffect.value?.ordinal ?: 0
        val spinnerPosition = effectOrdinals.indexOf(currentEffectOrdinal).takeIf { it >= 0 } ?: 0
        bindEffectSelection(spinnerPosition)

        // Observe endless state changes
        model.isEndless.observe(viewLifecycleOwner) { isEndless ->
            binding.switchEndless.isChecked = isEndless
            refreshIntensityControls()
        }

        // Endless toggle - only enable/disable based on effect
        binding.switchEndless.setOnCheckedChangeListener { _, isChecked ->
            // Check if current effect supports endless
            val currentEffectOrdinalValue = model.visualEffect.value?.ordinal ?: 0
            val currentEffect = Effect.entries.getOrElse(currentEffectOrdinalValue) { Effect.NONE }

            if (!currentEffect.supportsEndless) {
                binding.switchEndless.isChecked = false
                return@setOnCheckedChangeListener
            }
            model.setEndless(isChecked)
        }

        // Observe visual effect changes to update UI (e.g., when loading from saved state)
        model.visualEffect.observe(viewLifecycleOwner) { effect ->
            val effectOrdinal = effect.ordinal
            val position = effectOrdinals.indexOf(effectOrdinal).takeIf { it >= 0 } ?: 0
            updateEndlessToggleState(position, effectOrdinals)

            // SUPER_RESOLUTION doesn't support endless, so the toggle is forced off.
            // The intensity row itself is owned by refreshIntensityControls().
            if (effect == Effect.SUPER_RESOLUTION) {
                binding.switchEndless.isChecked = false
            }
            refreshIntensityControls()

            // The speed summary must not promise a stride the renderer will skip.
            updateSpeedSummary()
            binding.blendWeightGroup.visibility =
                if (supportsBlendBias(effect)) View.VISIBLE else View.GONE
        }

        // Sampling slider - set initial value with safe clamping
        val initialValue = (model.frameBlending.value ?: 10).toFloat()
        binding.sliderSampling.value = initialValue.coerceIn(
            binding.sliderSampling.valueFrom, 
            binding.sliderSampling.valueTo
        )
        updateSamplingValue(binding.sliderSampling.value.toInt())

        // Force the UI to immediately respect the saved Endless toggle state on load
        refreshIntensityControls()

        binding.sliderSampling.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                // When user interacts with slider, turn off endless mode
                model.setEndless(false)
                
                // Hard floor at 2 frames - single-frame stacking is meaningless
                val safeValue = value.toInt().coerceAtLeast(2)
                model.setFrameBlending(safeValue)
                updateSamplingValue(safeValue)
            }
        }

        setupBlendWeightControls()

        binding.btnHoldPreview.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    (activity as? MainActivity)?.beginOriginalPreview()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    (activity as? MainActivity)?.endOriginalPreview()
                    true
                }
                else -> true
            }
        }
        model.processedVideoUri.observe(viewLifecycleOwner) { uri ->
            updateHoldPreviewVisibility(uri != null, model.framesInput.value)
        }

        // Intensity bounds follow the loaded media, the trim and the input speed.
        model.framesInput.observe(viewLifecycleOwner) { input ->
            updateHoldPreviewVisibility(model.processedVideoUri.value != null, input)
            refreshIntensityControls()
        }

        model.trimRange.observe(viewLifecycleOwner) { refreshIntensityControls() }

        // Input speed changes how many frames the stack actually receives.
        model.skipFrames.observe(viewLifecycleOwner) { refreshIntensityControls() }
        
        // Observe frameBlending changes from ViewModel with safe clamping
        model.frameBlending.observe(viewLifecycleOwner) { blendingValue ->
            // When ViewModel changes, NEVER apply blindly. Clamp it.
            val targetValue = blendingValue?.toFloat() ?: binding.sliderSampling.valueFrom
            val safeValue = targetValue.coerceIn(
                binding.sliderSampling.valueFrom, 
                binding.sliderSampling.valueTo
            )
            
            if (binding.sliderSampling.value != safeValue) {
                binding.sliderSampling.value = safeValue
            }
            
            // Update the label to reflect the blending value. The value chip is
            // hidden with the intensity block for effects that do not use it.
            if (resolvedEffect().usesIntensity) {
                updateSamplingValue(blendingValue ?: 10)
            }
        }
    }

    private fun showEffectPicker() {
        val currentEffectOrdinal = model.visualEffect.value?.ordinal ?: 0
        val selected = effectOrdinals.indexOf(currentEffectOrdinal).takeIf { it >= 0 } ?: 0
        // A tile that cannot render the loaded source must say so before the user
        // picks it, not after "Apply effect" refuses. Every multi-frame effect has
        // its own floor (Effect.minimumFrames: 8 for Clean Stack, 2 for the rest),
        // so a single image cannot select a stack, transition or Super Resolution.
        val input = model.framesInput.value
        val frameCount = input?.size ?: 0
        EffectPickerDialog.show(
            context = requireContext(),
            selectedIndex = selected,
            unavailableReason = { effect ->
                when {
                    effect != Effect.NONE && frameCount < effect.minimumFrames ->
                        getString(
                            R.string.effect_needs_frames,
                            effect.friendlyName,
                            effect.minimumFrames
                        )

                    else -> null
                }
            }
        ) { position ->
            model.setVisualEffect(effectOrdinals.getOrElse(position) { Effect.NONE.ordinal })
            bindEffectSelection(position)
        }
    }

    /** Updates every control that depends on the chosen picker position. */
    private fun bindEffectSelection(position: Int) {
        val effects = resources.getStringArray(R.array.effect_names)
        val descriptions = resources.getStringArray(R.array.effect_descriptions)
        binding.spinnerEffect.setText(effects.getOrElse(position) { effects[0] }, false)
        binding.textEffectDescription.text = descriptions.getOrElse(position) { descriptions[0] }

        updateEndlessToggleState(position, effectOrdinals)
        refreshIntensityControls()

        // If endless was enabled but the new effect doesn't support it, switch it off.
        val effect = Effect.entries.getOrElse(effectOrdinals.getOrElse(position) { 0 }) { Effect.NONE }
        if (!effect.supportsEndless && model.isEndless.value == true) {
            model.setEndless(false)
        }
    }

    private fun updateEndlessToggleState(spinnerPosition: Int, effectOrdinals: IntArray) {
        val effectOrdinal = effectOrdinals.getOrNull(spinnerPosition) ?: 0
        val effect = Effect.entries.getOrElse(effectOrdinal) { Effect.NONE }
        val supportsEndless = effect.supportsEndless
        val isNoneEffect = effect == Effect.NONE

        binding.switchEndless.isEnabled = supportsEndless

        // A control that cannot act is GONE, not disabled: the switch (and its
        // explanatory line below) only exists for the nine effects that have an
        // Endless variant. Leaving a dead switch next to the effect field made the
        // tray look broken for HDR, Transition, Clean Stack, Star Stack and
        // Super Resolution.
        binding.switchEndless.visibility = if (supportsEndless) View.VISIBLE else View.GONE
        if (!supportsEndless) binding.switchEndless.isChecked = false

        // "Endless" is a one-word label for "accumulate instead of sliding window".
        // Explain it only where the switch can be used.
        binding.textEndlessHelper.visibility =
            if (supportsEndless) View.VISIBLE else View.GONE

        // Show/hide None effect helper text. For None the description says the same
        // thing, so only one of the two lines is ever visible.
        binding.textNoneEffectHelper.visibility = if (isNoneEffect) View.VISIBLE else View.GONE
        binding.textEffectDescription.visibility = if (isNoneEffect) View.GONE else View.VISIBLE
        binding.textHelperStacking.visibility = View.GONE
    }

    /** The effect the renderer will actually run: endless variants resolved. */
    private fun resolvedEffect(): Effect {
        val base = model.visualEffect.value ?: Effect.NONE
        return if (model.isEndless.value == true) base.toEndless() else base
    }

    /**
     * The single owner of the Intensity row. Two rules live here:
     *
     *  - A windowed filter emits nothing until its window is FULL, so a window as
     *    large as the selection emits exactly ONE frame and the renderer refuses
     *    it. The slider is capped at `delivered - 1`, the widest window that still
     *    renders (two frames), because stacking a burst into a near-still image is
     *    a real use case here, not just clip making.
     *  - Super Resolution has no stacking window at all: it fuses the selection
     *    into a single image. A hidden slider with an explanation is honest; a
     *    dead control labelled "Locked" was not.
     */
    private fun refreshIntensityControls() {
        val effect = resolvedEffect()
        val isStar = effect == Effect.STAR_STACK
        val usesIntensity = effect.usesIntensity

        // The slider means a different thing per effect family: a sliding window
        // for the stacks, a step count for Transition, a maximum frame count for
        // the two still stackers. One generic sentence described only the first.
        binding.textSamplingLabel.setText(
            when (effect.baseEffect) {
                Effect.TRANSITION -> R.string.helper_intensity_transition
                Effect.CLEAN_STACK -> R.string.helper_intensity_clean
                Effect.STAR_STACK -> R.string.helper_intensity_star
                else -> R.string.helper_intensity
            }
        )

        // The two single-effect parameters. Each block is GONE for every other
        // effect, so nothing on screen can be changed without changing the render.
        binding.srScaleGroup.visibility =
            if (effect == Effect.SUPER_RESOLUTION) View.VISIBLE else View.GONE
        binding.starSkyGroup.visibility = if (isStar) View.VISIBLE else View.GONE
        binding.cleanControlsGroup.visibility =
            if (effect.baseEffect == Effect.CLEAN_STACK) View.VISIBLE else View.GONE
        binding.starControlsGroup.visibility = if (isStar) View.VISIBLE else View.GONE
        binding.srDetailGroup.visibility =
            if (effect == Effect.SUPER_RESOLUTION) View.VISIBLE else View.GONE
        binding.motionControlsGroup.visibility =
            if (effect.baseEffect == Effect.MOTION_EXTRACTION) View.VISIBLE else View.GONE
        binding.lightTrailsControlsGroup.visibility =
            if (effect.baseEffect == Effect.LIGHTEST_PIXELS) View.VISIBLE else View.GONE
        binding.hdrControlsGroup.visibility =
            if (effect == Effect.HDR) View.VISIBLE else View.GONE

        // A control that cannot do anything must not occupy a row. Hide the whole
        // block ("Intensity", the value chip, the slider and its helper) and put
        // ONE explanation in its place. A greyed-out slider was eating a third of
        // the tray for effects that have no window at all.
        binding.intensityHeader.visibility = if (usesIntensity) View.VISIBLE else View.GONE
        binding.sliderSampling.visibility = if (usesIntensity) View.VISIBLE else View.GONE
        binding.textSamplingLabel.visibility = if (usesIntensity) View.VISIBLE else View.GONE

        // Star Stack's session run selector is independent of the intensity row.
        // A video has no EXIF/folder sessions to segment; it stacks one window
        // around the picked frame.
        val starRunsAvailable = isStar && model.framesInput.value !is VideoFramesInput
        binding.buttonStarRuns.visibility = if (starRunsAvailable) View.VISIBLE else View.GONE
        if (starRunsAvailable) {
            binding.buttonStarRuns.text = model.starRunLabel.value
                ?: getString(R.string.star_runs_auto)
        }

        if (!usesIntensity) {
            // NONE already owns textNoneEffectHelper ("Standard video: ..."), so a
            // second note here would be duplication. Difference is not in the
            // picker at all (it is only reachable from an old session).
            val note = when {
                effect == Effect.SUPER_RESOLUTION -> R.string.intensity_sr_note
                effect.name.startsWith("ENDLESS_") -> R.string.intensity_no_window_note
                else -> null
            }
            binding.textIntensityNote.visibility =
                if (note != null) View.VISIBLE else View.GONE
            if (note != null) binding.textIntensityNote.setText(note)
            return
        }

        // Star Stack uses the value as a maximum frame count, not a video window.
        binding.textIntensityNote.visibility = if (isStar) View.VISIBLE else View.GONE
        if (isStar) {
            binding.textIntensityNote.setText(R.string.intensity_star_note)
        }

        val frameCount = model.framesInput.value?.size ?: 0
        val rawCount = model.framesInput.value?.rawFrameCount ?: frameCount
        // Star Stack prefers RAW frames when the selection has them, but it stacks
        // JPEGs too (the processor falls back to every frame). Using the RAW count
        // alone disabled the slider on an all-JPEG astro sequence.
        val starPool = if (rawCount > 0) rawCount else frameCount
        val stackable = if (isStar) starPool else frameCount
        // The renderer's own floor, not the XML default: Clean Stack needs 8
        // aligned frames, so offering 2 to 7 was a lie.
        val floor = effect.minIntensity.toFloat()

        // Delivered frames exactly as the renderer counts them: trim range and
        // input-speed stride both shrink what the stack actually sees.
        val last = (frameCount - 1).coerceAtLeast(0)
        val trim = model.trimRange.value
        val start = ((trim?.first?.toInt() ?: 1) - 1).coerceIn(0, last)
        val end = ((trim?.second?.toInt() ?: frameCount) - 1).coerceIn(start, last)
        val stride = InputSpeed.strideFor(effect, model.skipFrames.value ?: 1)
        val delivered = InputSpeed.deliveredCount(end - start + 1, stride)

        // Star Stack is a still stack, not a video window: it may use every RAW
        // frame in the selection (up to the processor's own 600-frame ceiling).
        var cap = if (isStar) 600f else samplingMaxByRam
        if (stackable > 0) cap = minOf(cap, stackable.toFloat())
        if (!isStar && effect.usesStackWindow) {
            cap = minOf(cap, InputSpeed.maxWindowKeepingOutputs(delivered).toFloat())
        }
        // Material Slider requires valueTo strictly greater than valueFrom.
        val newTo = maxOf(floor + 1f, cap)
        if (binding.sliderSampling.valueTo != newTo) {
            binding.sliderSampling.valueTo = newTo
        }
        // Raise the thumb before raising the minimum: Material rejects a value
        // below valueFrom. The listener runs with fromUser=false and writes nothing.
        if (binding.sliderSampling.value < floor) {
            binding.sliderSampling.value = floor
        }
        if (binding.sliderSampling.valueFrom != floor) {
            binding.sliderSampling.valueFrom = floor
        }

        // Never leave the thumb, or the stored value, outside the range that can
        // render. This also repairs a session restored with a stale intensity.
        val current = model.frameBlending.value ?: 10
        val clamped = current.coerceIn(floor.toInt(), newTo.toInt())
        if (clamped != current) model.setFrameBlending(clamped)
        if (binding.sliderSampling.value != clamped.toFloat()) {
            binding.sliderSampling.value = clamped.toFloat()
        }

        // A windowed effect needs at least 3 delivered frames to emit 2 outputs at
        // its floor intensity; below that nothing can be rendered for it.
        val tooFewFrames = if (isStar) stackable < 2
            else effect.usesStackWindow && delivered < 3
        val enabled = !tooFewFrames &&
            model.isEndless.value != true &&
            effect != Effect.NONE &&
            (if (isStar) stackable >= 2 else frameCount >= floor)
        binding.sliderSampling.isEnabled = enabled
        // Material draws the disabled track/thumb itself. The old 0.38 alpha was
        // applied on top, which made a merely-unavailable slider nearly invisible.
    }

    private fun updateSamplingValue(value: Int) {
        binding.textSamplingValue.text =
            resources.getQuantityString(R.plurals.intensity_value, value, value)
    }

    private fun setupBlendWeightControls() {
        val slider = binding.sliderBlendWeight
        val initial = (model.blendBias.value ?: 50).coerceIn(0, 100)
        slider.value = initial.toFloat()
        updateBlendWeightLabel(initial)
        binding.blendWeightGroup.visibility =
            if (supportsBlendBias(model.visualEffect.value)) View.VISIBLE else View.GONE

        slider.addOnChangeListener { _, value, fromUser ->
            updateBlendWeightLabel(value.toInt())
            if (fromUser) model.setBlendBias(value.toInt())
        }

        model.blendBias.observe(viewLifecycleOwner) { bias ->
            val value = (bias ?: 50).coerceIn(0, 100)
            if (slider.value != value.toFloat()) slider.value = value.toFloat()
            updateBlendWeightLabel(value)
        }
    }

    /** Only the two weighted-average families use the bias control. */
    private fun supportsBlendBias(effect: Effect?): Boolean = when (effect) {
        Effect.AVERAGE_WEIGHTED_FOR_LAST,
        Effect.AVERAGE_WEIGHTED_FOR_LIGHT,
        Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LAST,
        Effect.ENDLESS_AVERAGE_WEIGHTED_FOR_LIGHT -> true
        else -> false
    }

    private fun updateBlendWeightLabel(value: Int) {
        binding.textBlendWeight.text =
            getString(R.string.blend_weight_value, value.coerceIn(0, 100))
    }

    /**
     * Super Resolution output scale and Star Stack sky brightness.
     *
     * Both belong to exactly one effect, so their blocks are hidden for every other
     * effect (see [refreshIntensityControls]). The SR value is a CEILING, not a
     * promise: `MfsrScalePolicy` still clamps it by free RAM, contributing frames
     * and the 64 MP cap, and the helper says so.
     */
    private fun setupScaleControls() {
        val scaleSlider = binding.sliderSrScale
        // Snap before writing to the Slider: Material throws on a value that is not
        // valueFrom + n*stepSize, and a restored session could carry one.
        scaleSlider.value = (model.mfsrMaxScale.value ?: 4f).coerceIn(1f, 4f).roundToInt().toFloat()
        updateSrScaleValue(scaleSlider.value.toInt())
        scaleSlider.addOnChangeListener { _, value, fromUser ->
            updateSrScaleValue(value.toInt())
            if (fromUser) model.setMfsrMaxScale(value)
        }
        model.mfsrMaxScale.observe(viewLifecycleOwner) { value ->
            val safe = (value ?: 4f).coerceIn(1f, 4f).roundToInt().toFloat()
            if (scaleSlider.value != safe) scaleSlider.value = safe
            updateSrScaleValue(safe.toInt())
        }

        val skySlider = binding.sliderStarSky
        val initialSky = model.starSkyBrightness.value
            ?: com.dan.timelapse.deepsky.StarStackMath.DEFAULT_SKY_SLIDER
        skySlider.value = initialSky.coerceIn(0, 100).toFloat()
        updateStarSkyValue(skySlider.value.toInt())
        skySlider.addOnChangeListener { _, value, fromUser ->
            updateStarSkyValue(value.toInt())
            if (fromUser) model.setStarSkyBrightness(value.toInt())
        }
        model.starSkyBrightness.observe(viewLifecycleOwner) { value ->
            val safe = (value ?: com.dan.timelapse.deepsky.StarStackMath.DEFAULT_SKY_SLIDER)
                .coerceIn(0, 100)
            if (skySlider.value != safe.toFloat()) skySlider.value = safe.toFloat()
            updateStarSkyValue(safe)
        }
    }

    private fun updateSrScaleValue(value: Int) {
        binding.textSrScaleValue.text = if (value <= 1) {
            getString(R.string.sr_scale_value_1x)
        } else {
            getString(R.string.sr_scale_value, value)
        }
    }

    private fun updateStarSkyValue(value: Int) {
        binding.textStarSkyValue.text = getString(
            R.string.star_sky_value,
            com.dan.timelapse.deepsky.StarStackMath.skyLevelForSlider(value)
        )
    }

    private var syncingEffectControls = false

    /**
     * Per-effect controls: Clean Stack options, Star Stack stage switches,
     * Super Resolution detail, and Motion Extract mode/amplification. Visibility
     * is owned by [refreshIntensityControls]; this only binds state.
     */
    private fun setupEffectControlGroups() {
        fun bindSwitch(
            view: com.google.android.material.materialswitch.MaterialSwitch,
            live: androidx.lifecycle.LiveData<Boolean>,
            default: Boolean,
            setter: (Boolean) -> Unit
        ) {
            view.isChecked = live.value ?: default
            view.setOnCheckedChangeListener { _, checked ->
                if (!syncingEffectControls) setter(checked)
            }
            live.observe(viewLifecycleOwner) { value ->
                val safe = value ?: default
                if (view.isChecked != safe) {
                    syncingEffectControls = true
                    view.isChecked = safe
                    syncingEffectControls = false
                }
            }
        }

        bindSwitch(binding.switchCleanGhost, model.cleanGhostReject, true) {
            model.setCleanGhostReject(it)
        }
        bindSwitch(binding.switchCleanMatchBrightness, model.cleanMatchBrightness, true) {
            model.setCleanMatchBrightness(it)
        }
        bindSwitch(binding.switchCleanChroma, model.cleanChromaDenoise, true) {
            model.setCleanChromaDenoise(it)
        }
        bindSwitch(binding.switchStarHotPixels, model.starRepairHotPixels, true) {
            model.setStarRepairHotPixels(it)
        }
        bindSwitch(binding.switchStarSkyglow, model.starRemoveSkyglow, true) {
            model.setStarRemoveSkyglow(it)
        }
        bindSwitch(binding.switchStarChroma, model.starDenoiseChroma, true) {
            model.setStarDenoiseChroma(it)
        }
        bindSwitch(binding.switchSrDetail, model.mfsrDetailEnhance, true) {
            model.setMfsrDetailEnhance(it)
        }
        bindSwitch(binding.switchMotionAbsolute, model.motionExtractAbsolute, false) {
            model.setMotionExtractAbsolute(it)
        }
        bindSwitch(binding.switchMotionAlign, model.motionExtractAlign, true) {
            model.setMotionExtractAlign(it)
        }
        bindSwitch(binding.switchHdrAlign, model.hdrAlignBracket, true) {
            model.setHdrAlignBracket(it)
        }

        val alignGroup = binding.lightTrailsAlignGroup
        fun syncLightTrailsAlign(
            mode: com.dan.timelapse.stabilization.LightTrailsAlignTarget
        ) {
            val id = when (mode) {
                com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF -> R.id.btnLightTrailsOff
                com.dan.timelapse.stabilization.LightTrailsAlignTarget.SCENE -> R.id.btnLightTrailsScene
                com.dan.timelapse.stabilization.LightTrailsAlignTarget.STARS -> R.id.btnLightTrailsStars
            }
            if (alignGroup.checkedButtonId != id) {
                syncingEffectControls = true
                alignGroup.check(id)
                syncingEffectControls = false
            }
        }
        syncLightTrailsAlign(
            model.lightTrailsAlign.value
                ?: com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF
        )
        alignGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || syncingEffectControls) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnLightTrailsScene ->
                    com.dan.timelapse.stabilization.LightTrailsAlignTarget.SCENE
                R.id.btnLightTrailsStars ->
                    com.dan.timelapse.stabilization.LightTrailsAlignTarget.STARS
                else -> com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF
            }
            model.setLightTrailsAlign(mode)
        }
        model.lightTrailsAlign.observe(viewLifecycleOwner) { mode ->
            syncLightTrailsAlign(
                mode ?: com.dan.timelapse.stabilization.LightTrailsAlignTarget.OFF
            )
        }

        val detailSlider = binding.sliderCleanDetail
        val initialDetail = (model.cleanDetail.value ?: 50).coerceIn(0, 100)
        detailSlider.value = initialDetail.toFloat()
        updateCleanDetailLabel(initialDetail)
        detailSlider.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt().coerceIn(0, 100)
            updateCleanDetailLabel(percent)
            if (fromUser) model.setCleanDetail(percent)
        }
        model.cleanDetail.observe(viewLifecycleOwner) { value ->
            val safe = (value ?: 50).coerceIn(0, 100)
            if (detailSlider.value != safe.toFloat()) detailSlider.value = safe.toFloat()
            updateCleanDetailLabel(safe)
        }

        val gainSlider = binding.sliderMotionGain
        val initialGain = (model.motionExtractGain.value ?: 1).coerceIn(1, 4)
        gainSlider.value = initialGain.toFloat()
        updateMotionGainLabel(initialGain)
        gainSlider.addOnChangeListener { _, value, fromUser ->
            val gain = value.toInt().coerceIn(1, 4)
            updateMotionGainLabel(gain)
            if (fromUser) model.setMotionExtractGain(gain)
        }
        model.motionExtractGain.observe(viewLifecycleOwner) { value ->
            val safe = (value ?: 1).coerceIn(1, 4)
            if (gainSlider.value != safe.toFloat()) gainSlider.value = safe.toFloat()
            updateMotionGainLabel(safe)
        }
    }

    private fun updateCleanDetailLabel(value: Int) {
        binding.textCleanDetailLabel.text = getString(R.string.clean_detail_value, value)
    }

    private fun updateMotionGainLabel(value: Int) {
        binding.textMotionGainLabel.text = getString(R.string.motion_gain_value, value)
    }

    /**
     * Filled button = render needed, tonal = the output matches the settings.
     *
     * Uses the declared colour tokens (the same ones the filled and tonal pill
     * styles resolve to), so light and dark stay in step and no raw hex enters code.
     */
    private fun styleRenderButton(stale: Boolean) {
        val button = binding.btnGenerate
        val background = androidx.core.content.ContextCompat.getColor(
            requireContext(),
            if (stale) R.color.colorPrimary else R.color.colorSecondaryContainer
        )
        val foreground = androidx.core.content.ContextCompat.getColor(
            requireContext(),
            if (stale) R.color.colorOnPrimary else R.color.colorOnSecondaryContainer
        )
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(background)
        button.setTextColor(foreground)
        button.iconTint = android.content.res.ColorStateList.valueOf(foreground)
    }

    private fun setupGenerateButton() {
        // The render button IS the freshness indicator: filled when the output on
        // screen predates the settings (this button is the next step), tonal when
        // it matches. No toast and no badge — the state is the affordance.
        model.isRenderValid.observe(viewLifecycleOwner) { valid ->
            styleRenderButton(stale = valid != true)
        }

        binding.btnGenerate.setOnClickListener {
            // Phase 1: Force sync: read the current selection from the UI and push to VM
            val uiEffectsArray = resources.getStringArray(R.array.effect_names)
            val currentText = binding.spinnerEffect.text?.toString() ?: ""
            val indexFromUI = uiEffectsArray.indexOf(currentText).coerceAtLeast(0)
            val ordinal = effectOrdinals.getOrNull(indexFromUI) ?: Effect.NONE.ordinal
            model.setVisualEffect(ordinal)

            // Phase 2: Trigger render now that VM state is synchronized
            model.triggerStudioProcess()
        }

        binding.btnGenerateMenu.setOnClickListener { _ ->
            showGenerateOptionsSheet()
        }
        
        // Observe speed multiplier to update the summary text
        model.speedMultiplier.observe(viewLifecycleOwner) {
            updateSpeedSummary()
            refreshIntensityControls()
        }
    }

    /**
     * The single source of the speed copy in this tray.
     *
     * Speed is only worth mentioning when it does something:
     *  - 1x: hidden. Nothing is decimated, so there is nothing to explain.
     *  - an effect that consumes every frame: hidden at 1x; at >1x a warning that
     *    names THE effect and says the speed is being ignored.
     *  - everything else: the usual "Nx speed · skips N-1 frames".
     *
     * A permanent "not used by <some other effect>" chip is noise, and naming
     * Super Resolution on Star Stack is simply wrong.
     */
    private fun updateSpeedSummary() {
        val speed = model.speedMultiplier.value ?: 1
        val effect = resolvedEffect().baseEffect
        when {
            speed <= 1 -> {
                binding.tvSpeedSummary.visibility = View.GONE
            }
            effect.ignoresInputSpeed -> {
                binding.tvSpeedSummary.visibility = View.VISIBLE
                binding.tvSpeedSummary.text = getString(
                    R.string.input_speed_ignored, effect.friendlyName, speed
                )
            }
            else -> {
                binding.tvSpeedSummary.visibility = View.VISIBLE
                val skipped = (speed - 1).coerceAtLeast(1)
                binding.tvSpeedSummary.text = resources.getQuantityString(
                    R.plurals.speed_summary, skipped, speed, skipped
                )
            }
        }
        // The static helper under the slider explains the control; the speed chip
        // above carries the only variable part. Two copies of the same sentence
        // read as a bug.
        binding.textHelperStacking.visibility = View.GONE
    }

    private fun showGenerateOptionsSheet() {
        val bottomSheetDialog = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
        val view = layoutInflater.inflate(R.layout.dialog_speed_slider, null)
        bottomSheetDialog.setContentView(view)

        val sliderInput = view.findViewById<com.google.android.material.slider.Slider>(R.id.sliderInputSpeed)
        val tvInputLabel = view.findViewById<android.widget.TextView>(R.id.tvInputSpeedLabel)
        val tvInputHint = view.findViewById<android.widget.TextView>(R.id.tvInputSpeedHint)
        val sliderOutput = view.findViewById<com.google.android.material.slider.Slider>(R.id.sliderOutputSpeed)
        val tvOutputLabel = view.findViewById<android.widget.TextView>(R.id.tvOutputSpeedLabel)

        // Configure Input Slider
        sliderInput.valueFrom = 0f
        sliderInput.valueTo = (model.speedOptions.size - 1).toFloat()
        val currentSpeed = model.speedMultiplier.value ?: 1
        sliderInput.value = model.speedOptions.indexOf(currentSpeed).coerceAtLeast(0).toFloat()

        // Effects that consume every frame deliberately ignore this value. A live
        // slider that changes nothing is worse than a disabled one that names the
        // effect and says why. Only mention the ignored speed when it is above 1x;
        // "1x is ignored" would be nonsense.
        val effect = resolvedEffect().baseEffect
        if (model.isInputSpeedApplicable()) {
            tvInputLabel.text = getString(R.string.input_speed_value, currentSpeed)
        } else {
            sliderInput.isEnabled = false
            tvInputLabel.text = if (currentSpeed > 1) {
                getString(R.string.input_speed_ignored, effect.friendlyName, currentSpeed)
            } else {
                getString(R.string.input_speed_locked)
            }
            tvInputHint.text = getString(R.string.input_speed_locked_hint)
        }

        // Both sliders are PENDING until Done. A single input-speed step is a full
        // re-encode of the clip, which on a large sequence runs for minutes with no
        // cancel affordance pointing at the sheet that started it, so scrubbing
        // must not start one. Done commits the values; the render itself still
        // waits for the user to press Apply effect.
        var pendingSpeedIndex = sliderInput.value.toInt()

        sliderInput.addOnChangeListener { _, value, _ ->
            pendingSpeedIndex = value.toInt()
            val speed = model.speedOptions[pendingSpeedIndex]
            tvInputLabel.text = getString(R.string.input_speed_value, speed)
        }

        // Configure Output Slider
        sliderOutput.valueFrom = 0f
        sliderOutput.valueTo = (model.previewFpsOptions.size - 1).toFloat()
        val currentFps = model.previewFps.value ?: 30
        sliderOutput.value = model.previewFpsOptions.indexOf(currentFps).coerceAtLeast(0).toFloat()
        var pendingFpsIndex = sliderOutput.value.toInt()
        tvOutputLabel.text = getString(R.string.preview_fps_value, currentFps)

        sliderOutput.addOnChangeListener { _, value, _ ->
            pendingFpsIndex = value.toInt()
            val fps = model.previewFpsOptions[pendingFpsIndex]
            tvOutputLabel.text = getString(R.string.preview_fps_value, fps)
        }
        
        // Auto-save switch
        val switchAutoSave = view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchAutoSave)
        switchAutoSave.isChecked = model.autoSaveAfterRender.value ?: false
        switchAutoSave.setOnCheckedChangeListener { _, isChecked ->
            model.setAutoSaveAfterRender(isChecked)
            Toast.makeText(
                requireContext(),
                if (isChecked) getString(R.string.auto_save_on) else getString(R.string.auto_save_off),
                Toast.LENGTH_SHORT
            ).show()
        }

        // Preserve audio switch
        val switchPreserveAudio = view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchPreserveAudio)
        switchPreserveAudio.isChecked = model.preserveAudio.value ?: false
        switchPreserveAudio.setOnCheckedChangeListener { _, isChecked ->
            model.setPreserveAudio(isChecked)
        }

        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSpeedDone)
            ?.setOnClickListener {
                val fps = model.previewFpsOptions[pendingFpsIndex]
                if (fps != (model.previewFps.value ?: 30)) {
                    model.setPreviewFps(fps)
                    model.setOutputFps(fps)
                }
                // The speed sheet used to render on every slider release. Commit
                // only what the user confirmed; Apply effect is the render trigger.
                if (model.isInputSpeedApplicable()) {
                    val speed = model.speedOptions[pendingSpeedIndex]
                    if (speed != (model.speedMultiplier.value ?: 1)) {
                        model.setSpeedMultiplierFromIndex(pendingSpeedIndex)
                    }
                }
                val mainActivity = activity as? com.dan.timelapse.MainActivity
                if (mainActivity != null &&
                    model.framesInput.value is com.dan.timelapse.framesinput.ImagesFramesInput &&
                    mainActivity.isPlayingOriginalVideo
                ) {
                    mainActivity.startPreviewLoop(Int.MAX_VALUE)
                }
                bottomSheetDialog.dismiss()
            }

        bottomSheetDialog.show()
    }

    /** Hold-to-preview works for video and image sequences (both have a rendered preview). */
    private fun updateHoldPreviewVisibility(hasRender: Boolean, input: FramesInput?) {
        val previewable = input is VideoFramesInput ||
                input is com.dan.timelapse.framesinput.ImagesFramesInput
        binding.btnHoldPreview.visibility =
            if (hasRender && previewable) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
