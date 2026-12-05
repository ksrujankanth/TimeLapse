package com.dan.timelapse.screens

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.dan.timelapse.MainActivity
import com.dan.timelapse.MainViewModel
import com.dan.timelapse.R
import com.dan.timelapse.data.CropRatio
import com.dan.timelapse.databinding.TrayTransformBinding

class TransformFragment : Fragment() {
    private val model: MainViewModel by activityViewModels()
    private var _binding: TrayTransformBinding? = null
    private val binding get() = _binding!!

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
        setupSmoothingSlider()
        observeState()
    }

    private fun setupSmoothingSlider() {
        val slider = binding.sliderSmoothing
        slider.valueFrom = 5f
        slider.valueTo = 200f
        slider.stepSize = 5f
        val initial = (model.stabilizationSmoothing.value ?: 60).coerceIn(5, 200).toFloat()
        slider.value = initial
        binding.textSmoothingLabel.text = getString(R.string.smoothing_value, initial.toInt())
        binding.stabilizationSmoothingGroup.visibility =
            if (model.isStabilized.value == true) View.VISIBLE else View.GONE

        slider.addOnChangeListener { _, value, fromUser ->
            binding.textSmoothingLabel.text = getString(R.string.smoothing_value, value.toInt())
            if (fromUser) model.setStabilizationSmoothing(value.toInt())
        }
    }

    private fun applyStabilizeState(enabled: Boolean) {
        val btn = binding.btnStabilize
        btn.text = getString(if (enabled) R.string.stabilize_on else R.string.stabilize_off)
        btn.setIconResource(if (enabled) R.drawable.ic_stabilize else R.drawable.ic_stabilize_off)
        // An OFF toggle must still look tappable. The old code set alpha 0.5 on a
        // filled primary button, which read as "disabled".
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
            // Neutral outlined control, not a dimmed primary one: "off" is a valid
            // state, not a disabled action.
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            btn.setTextColor(onSurface)
            btn.iconTint = android.content.res.ColorStateList.valueOf(onSurfaceVariant)
            btn.strokeWidth = (resources.displayMetrics.density * 1.2f).toInt()
            btn.strokeColor = android.content.res.ColorStateList.valueOf(outline)
        }
        binding.stabilizationSmoothingGroup.visibility =
            if (enabled) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        super.onPause()
        model.pausePlayback()
    }

    override fun onResume() {
        super.onResume()
        
        view?.post {
            val activity = requireActivity() as? MainActivity
            
            // ONLY apply the saved math if we are looking at the Original Video
            if (activity?.isPlayingOriginalVideo == true) {
                val savedRotation = model.rotation.value ?: 0
                val savedCropRatio = model.cropRatio.value
                
                activity.applyVideoRotation(savedRotation)
                
                val ratioFloat = savedCropRatio?.let { getRatioFloat(it) }
                activity.applyVideoAspectRatio(ratioFloat)
            }
        }
    }

    private fun getRatioFloat(ratio: CropRatio): Float? {
        return when (ratio) {
            CropRatio.RATIO_1_1 -> 1f / 1f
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
    }

    private fun getCurrentRatios(): List<CropRatio> {
        val outW = model.outputWidth
        val outH = model.outputHeight

        // Fallback if dimensions aren't loaded yet
        if (outW == 0 || outH == 0) return landscapeRatios

        // Check the actual oriented physical dimensions
        val isPortrait = outH > outW
        
        // Return the correct list based on the CURRENT orientation
        // We no longer aggressively filter out ratios, so the user always has a predictable list.
        return if (isPortrait) portraitRatios else landscapeRatios
    }

    private fun setupSplitButtons() {
        android.util.Log.d("TimeLapse", "TransformFragment setupSplitButtons called")
        
        // Rotate Button - cycles 0 -> 90 -> 180 -> 270 -> 0
        binding.btnRotate.setOnClickListener {
            android.util.Log.d("TimeLapse", "Rotate button ONCLICK triggered")
            model.rotate()
        }


        // Ratio Button - dynamically finds the next valid aspect ratio
        binding.btnRatio.setOnClickListener {
            val ratios = getCurrentRatios()
            val currentRatio = model.cropRatio.value ?: CropRatio.SOURCE
            android.util.Log.d("TimeLapse", "Ratio button clicked - currentRatio=$currentRatio, ratios=$ratios")
            
            // Find where we are in the current valid list
            var currentIndex = ratios.indexOf(currentRatio)
            if (currentIndex == -1) currentIndex = 0
            
            // Cycle to the next valid ratio
            val nextIndex = (currentIndex + 1) % ratios.size
            val selectedRatio = ratios[nextIndex]
            
            android.util.Log.d("TimeLapse", "Setting crop ratio to: $selectedRatio")
            model.setCropRatio(selectedRatio)
            
            // Get the ratio float for preview update
            val ratioFloat = if (selectedRatio == CropRatio.SOURCE) null else getRatioFloat(selectedRatio)
            
            // Directly update preview to ensure it works
            (activity as? MainActivity)?.applyVideoAspectRatio(ratioFloat)
            

        }


        // Stabilize Toggle
        binding.btnStabilize.setOnClickListener {
            val currentState = model.isStabilized.value ?: false
            val newState = !currentState
            model.setStabilization(newState)

            // Explicit UI updates
            applyStabilizeState(newState)
        }


        // Edit Mask Button
        binding.btnStabilizeMenu.setOnClickListener {
            openMaskEditor()
        }
    }

    private fun openMaskEditor() {
        (activity as? MainActivity)?.let { mainActivity ->
            mainActivity.openMaskEditor()
        }
    }

    private fun observeState() {
        // Observe rotation to update button text 
        model.rotation.observe(viewLifecycleOwner) { rotation ->
            binding.btnRotate.text = "Rotate ${rotation}°"
        }


        // Observe ratio to update button text
        model.cropRatio.observe(viewLifecycleOwner) { ratio ->
            val displayText = ratio?.displayName ?: "Crop (original)"
            binding.btnRatio.text = displayText
        }


        // Observe stabilization state
        model.isStabilized.observe(viewLifecycleOwner) { isEnabled ->
            applyStabilizeState(isEnabled)
        }

        model.stabilizationSmoothing.observe(viewLifecycleOwner) { window ->
            val value = window.coerceIn(5, 200).toFloat()
            if (binding.sliderSmoothing.value != value) {
                binding.sliderSmoothing.value = value
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
