package com.dan.timelapse.eta

/**
 * Builds the phase plan for each long-running path.
 *
 * The units used here are the contract with [EtaHeuristics]: a rate can only be
 * learned if every job of a phase measures the same thing. Keeping the
 * definitions in one place is what stops the "frames predicted from the whole
 * clip but measured on the selected frames" class of bug.
 */
object EtaSpecs {

    /**
     * The single rule for "will this render actually run an audio mux?".
     *
     * MUX used to be planned and begun unconditionally, which trained the mux
     * rate from image-sequence renders and from audio-off renders that never
     * muxed anything. Both call sites (VideoProcessor's plan and MainActivity's
     * measurement) must use this predicate.
     */
    fun shouldPlanMux(preserveAudio: Boolean, sourceIsVideo: Boolean): Boolean =
        preserveAudio && sourceIsVideo

    /**
     * Video render, including the post-loop work that the progress bar never
     * shows: timestamp retime, audio mux and the gallery write.
     *
     * @param deliveredFrames frames the render loop will actually consume
     *        (trim range / input-speed stride), i.e. the number in the dialog.
     */
    fun videoRender(
        signature: EtaSignature,
        deliveredFrames: Int,
        outWidth: Int,
        outHeight: Int,
        effect: String,
        stackWindow: Int,
        stabilized: Boolean,
        hasAudioMux: Boolean,
        temperatureC: Int
    ): EtaJobSpec {
        val frames = deliveredFrames.coerceAtLeast(1)
        val phases = ArrayList<EtaPhasePlan>(5)
        if (stabilized) {
            phases.add(EtaPhasePlan(EtaPhase.ANALYZE, EtaUnits.analysisUnits(frames, outWidth, outHeight)))
        }
        phases.add(
            EtaPhasePlan(
                EtaPhase.RENDER,
                EtaUnits.videoRenderUnits(frames, outWidth, outHeight, effect, stackWindow)
            )
        )
        phases.add(EtaPhasePlan(EtaPhase.RETIME, frames.toDouble()))
        if (hasAudioMux) phases.add(EtaPhasePlan(EtaPhase.MUX, 1.0))
        phases.add(EtaPhasePlan(EtaPhase.SAVE, 1.0))
        return EtaJobSpec(signature, phases, tailMs = 0.0, temperatureC = temperatureC)
    }

    /**
     * Multi-frame super resolution. [selectedFrames] can be an estimate at the
     * start (the processor refines it with [EtaJob.planUnits] once alignment has
     * picked the real set).
     */
    fun mfsrRender(
        signature: EtaSignature,
        scanFrames: Int,
        selectedFrames: Int,
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
        temperatureC: Int
    ): EtaJobSpec {
        val scan = scanFrames.coerceAtLeast(1)
        val selected = selectedFrames.coerceIn(1, scan)
        val inputMp = EtaUnits.megapixels(inputWidth, inputHeight).coerceAtLeast(0.01)
        val outputMp = EtaUnits.megapixels(outputWidth, outputHeight).coerceAtLeast(0.01)
        return EtaJobSpec(
            signature = signature,
            phases = listOf(
                EtaPhasePlan(EtaPhase.SCAN, scan * inputMp),
                EtaPhasePlan(EtaPhase.ALIGN, selected * inputMp),
                EtaPhasePlan(EtaPhase.FUSE, selected * (inputMp + outputMp)),
                EtaPhasePlan(EtaPhase.FINALIZE, outputMp),
                EtaPhasePlan(EtaPhase.SAVE, outputMp)
            ),
            temperatureC = temperatureC
        )
    }

    /** Single still exported at full resolution. */
    fun stillRender(
        signature: EtaSignature,
        outWidth: Int,
        outHeight: Int,
        temperatureC: Int
    ): EtaJobSpec {
        val mp = EtaUnits.stillUnits(outWidth, outHeight)
        return EtaJobSpec(
            signature = signature,
            phases = listOf(
                EtaPhasePlan(EtaPhase.RENDER, mp),
                EtaPhasePlan(EtaPhase.SAVE, 1.0)
            ),
            temperatureC = temperatureC
        )
    }

    /**
     * Folder scan / image batch / share materialisation. Units are items.
     *
     * [phases] is the ordered set of passes the loader will report into the
     * dialog (filter, index, probe). Planning them UP FRONT is what makes the
     * dialog's bar monotonic: if each pass is only added when it starts, the
     * predicted total grows mid-load and the percentage jumps backwards. The item
     * count for each pass is estimated from [items] and replaced with the real
     * count when that pass begins.
     */
    fun loadMedia(
        signature: EtaSignature,
        items: Int,
        temperatureC: Int,
        phase: EtaPhase = EtaPhase.LOAD,
        phases: List<EtaPhase> = listOf(phase)
    ): EtaJobSpec {
        val baseline = items.coerceAtLeast(1)
        // Preserve the caller's order and never plan the current pass twice.
        val ordered = LinkedHashSet<EtaPhase>(phases.size + 1).apply {
            addAll(phases)
            add(phase)
        }
        return EtaJobSpec(
            signature = signature,
            phases = ordered.map { EtaPhasePlan(it, projectedLoadItems(it, baseline)) },
            temperatureC = temperatureC
        )
    }

    /**
     * How many items a load pass will report, estimated from the count the loader
     * announced first.
     *
     * The probe reports the header pass and then the baseline verify as ONE range:
     * `probeLimit + verifyLimit` items. The probe reads at most [PROBE_LIMIT]
     * headers and the verify decodes at most [VERIFY_LIMIT] frames; every other
     * pass walks the whole input. These caps mirror ImagesFramesInput.
     */
    fun projectedLoadItems(phase: EtaPhase, baselineItems: Int): Double {
        val baseline = baselineItems.coerceAtLeast(1)
        return when (phase) {
            EtaPhase.PROBE ->
                (minOf(baseline, PROBE_LIMIT) + minOf(baseline, VERIFY_LIMIT)).toDouble()
            else -> baseline.toDouble()
        }
    }

    /** Header probes read at most this many files. Mirrors ImagesFramesInput. */
    const val PROBE_LIMIT = 100

    /** Baseline verification decodes at most this many frames. Mirrors ImagesFramesInput. */
    const val VERIFY_LIMIT = 10

    /**
     * The passes each media-load path reports, in emission order.
     *
     * Held here rather than inline in the Activity so the dialog and the wiring
     * test cannot drift apart. This matters: `EtaJob.updatePlanUnits` APPENDS an
     * undeclared phase to the END of the plan, and `progressPercent` counts every
     * earlier plan as complete — so a loader that reports a phase missing from its
     * list jumps the bar straight to ~100%. `everyDeclaredLoadPathIsMonotonic`
     * exercises these exact lists.
     */
    val FOLDER_LOAD_PHASES = listOf(EtaPhase.FILTER, EtaPhase.PROBE)
    val IMAGE_SELECTION_LOAD_PHASES =
        listOf(EtaPhase.INDEX, EtaPhase.FILTER, EtaPhase.PROBE)
    val SHARED_IMAGE_LOAD_PHASES = listOf(EtaPhase.LOAD, EtaPhase.PROBE)
}
