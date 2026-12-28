package cn.tingmo.app

// A manual selection belongs to the reader. Switching readers never grants another service
// permission to process the same voices or to create private voices.
internal val Options.sampleReader: String
    get() = when {
        usesHub -> "hub:" + hub.modelId
        usesMimo -> "mimo:" + mimo.mode.name
        usesFish -> "fish"
        usesCustom -> "custom"
        else -> "moss"
    }

internal val Options.recommendedSource: SampleSource
    get() = when {
        usesMimo -> SampleSource.MIMO
        usesFish -> SampleSource.FISH
        usesHub -> SampleSource.entries.firstOrNull { it.designer == hub.modelId } ?: SampleSource.HUB
        usesCustom -> SampleSource.HUB
        else -> SampleSource.MOSS
    }

private fun SampleSettings.selection() = sources.joinToString(":") { it.name }

internal val Options.explicitSamples: Boolean
    get() = samples.choices[sampleReader] == samples.selection()

internal val Options.usesNativeHub: Boolean
    get() = usesHub && samples.primary.designer == hub.modelId && samples.fallback == null &&
        (!explicitSamples || samples.address(this).trim() == hub.address.trim())

internal val Options.importsSamples: Boolean
    get() = (provider === MossSpeech || usesFish) && explicitSamples && samples.primary != recommendedSource

internal val Options.autoFishSolo: Boolean
    get() = usesFish && importsSamples && narratorRef.isBlank() && fish.voice.isBlank()

internal val Options.referenceSources: List<SampleSource>
    get() = samples.sources.filter { it != SampleSource.HUB || samples.address(this).isNotBlank() }

internal fun Options.chooseSamples(first: SampleSource, backup: SampleSource? = null): Options {
    val target = if (usesMimo && first != SampleSource.MIMO) copy(mimo = mimo.copy(mode = MiMoMode.CLONE)) else this
    val selected = samples.copy(primary = first, fallback = backup)
    return target.copy(samples = selected.copy(choices = samples.choices + (target.sampleReader to selected.selection())))
}

internal fun Options.selectReader(reader: Options): Options {
    if (reader.sampleReader == sampleReader) return reader
    val choices = samples.choices.toMutableMap()
    if (!explicitSamples && (usesCustom && tts.requiresAudio || usesHub && hub.model.acceptsRef) &&
        (samples.primary != recommendedSource || samples.fallback != null) &&
        (samples.primary != SampleSource.HUB || samples.hubModel.isNotBlank())) {
        choices[sampleReader] = samples.selection()
    }
    val saved = choices[reader.sampleReader]?.split(':')?.map(SampleSource::valueOf)
    return reader.copy(samples = samples.copy(
        primary = saved?.first() ?: reader.recommendedSource,
        fallback = saved?.getOrNull(1),
        choices = choices,
    ))
}

// Older versions stored HUB as a placeholder even on readers which never consumed it.
internal fun Options.restoreSource(): Options {
    if (explicitSamples) return this
    if (usesCustom && !usesMimo || (usesMimo && mimo.mode == MiMoMode.CLONE || usesHub) &&
        (samples.primary != SampleSource.HUB || samples.hubModel.isNotBlank())) return this
    return copy(samples = samples.copy(primary = recommendedSource, fallback = null))
}
