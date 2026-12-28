package cn.tingmo.app

import android.content.Context
import android.speech.tts.TextToSpeech
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

// Reference-driven TTS engines have no per-character prompt or built-in cast.
internal val HubModel.autoReference get() = tts && acceptsRef && !allowsPrompt

internal val Options.autoHubReference
    get() = usesHub && !usesNativeHub && (hub.model.autoReference ||
        hub.model.acceptsRef && (samples.primary != SampleSource.HUB || samples.hubModel.isNotBlank() || explicitSamples))

private fun Options.sampleScope() =
    if (samples.primary == SampleSource.HUB && samples.hubModel.isBlank() && !explicitSamples) ""
    else samples.sourceKey(this)

private fun Options.narratorKey() =
    (hubEndpoint(hub.address).toString() + "|" + hub.soloKey() +
        sampleScope().let { if (it.isBlank()) "" else "|$it" }).digest()

// Reconstruct an existing rendering for local comparisons, with no network or sample generation.
internal fun Options.savedHubSolo(context: Context, language: String = "Chinese"): HubVoice? {
    if (!autoHubReference || hub.reference.isNotEmpty() || hub.address.isBlank()) return null
    val refs = HubReferences(context)
    val key = runCatching { narratorKey() }.getOrNull() ?: return null
    val saved = refs.narrator(key) ?: return null
    return hub.solo().withSampleLanguage(hub.model, language).copy(ref = saved, sourceId = refs.source(saved))
}

/** Local matching belongs to the reader Hub. Explicit sample providers can run elsewhere. */
internal class HubAutoVoices(
    private val context: Context,
    private val settings: HubSettings,
    private val hub: AudioCppHub,
    private val refs: HubReferences,
    private val pending: (HubInstance, JSONObject) -> Boolean = { _, _ -> false },
    private val design: suspend (HubInstance, JSONObject, (String) -> Unit) -> Pcm,
) {
    private var inventory: List<HubInstance>? = null
    private var voices: List<HubLibraryVoice>? = null
    private var options = Options(provider = HubSpeech, hub = settings)
    private var api: Cloud? = null
    private var sourceKey = ""

    fun configure(api: Cloud, cfg: Options) {
        require(cfg.hub == settings)
        this.api = api
        options = cfg.copy(hubSession = null)
        sourceKey = cfg.sampleScope()
    }

    private suspend fun instances() = inventory ?: hub.instances().also { inventory = it }

    suspend fun selected() = hub.readyIn(instances(), settings.instance, settings.modelId)

    suspend fun alternatives() = instances().filter { it.modelId == settings.modelId }

    suspend fun library(): List<HubLibraryVoice> =
        voices ?: hub.voices().sortedBy { it.id }.also { voices = it }

    private suspend fun availableVoices() = try {
        library()
    } catch (e: ServiceError) {
        if (e.code != 404 && e.code != 405) throw e
        emptyList<HubLibraryVoice>().also { voices = it }
    }

    fun conflicts(key: String, used: Set<String>): Boolean {
        if (key in used) return true
        val id = refs.serverId(key)
        if (id != null) return used.any { refs.serverId(it) == id }
        val fingerprint = refs.fingerprint(key) ?: return false
        return used.any { refs.fingerprint(it) == fingerprint }
    }

    // The server path may change without invalidating a voice ID.
    suspend fun available(key: String): Boolean {
        if (key.isBlank()) return false
        val words = runCatching { refs.transcript(settings.address, key) }.getOrNull() ?: return false
        if (settings.model.needsTranscript && words.isBlank()) return false
        val id = refs.serverId(key)
        return if (id != null) availableVoices().any {
            it.id == id && (settings.modelId != "vibevoice" || ',' !in it.path) &&
                (!settings.model.acceptsTranscript || it.transcript.isBlank() || it.transcript == words)
        } else refs.available(key)
    }

    suspend fun solo(
        resuming: Boolean = false,
        language: String = "Chinese",
        report: (String) -> Unit,
    ): HubVoice {
        val base = settings.solo().withSampleLanguage(settings.model, language)
        if (!options.autoHubReference || base.ref.isNotBlank()) return base
        // The old key continues to work for an existing, locally matched narrator.
        val key = options.narratorKey()
        val saved = refs.narrator(key)
        if (saved != null && available(saved))
            return base.copy(ref = saved, sourceId = refs.source(saved))
        // Keep the old default for a partially completed solo recording.
        if (resuming && saved == null && !settings.model.needsRef) return base
        return assign(Actor(NARRATOR), base, emptySet(), language, solo = true, report = report).also {
            if (it.ref.isNotBlank()) refs.rememberNarrator(key, it.ref)
        }
    }

    suspend fun assign(
        actor: Actor,
        base: HubVoice,
        used: Set<String>,
        language: String = "Chinese",
        usedSourceIds: Set<String> = emptySet(),
        solo: Boolean = false,
        unassigned: List<Actor> = emptyList(),
        report: (String) -> Unit,
    ): HubVoice {
        val model = settings.model
        if (!options.autoHubReference || base.ref.isNotEmpty()) return base
        val who = actor.name
        val occupied = used.mapNotNullTo(hashSetOf()) { refs.serverId(it) }
        val fingerprints = used.mapNotNullTo(hashSetOf()) { refs.fingerprint(it) }
        val sources = usedSourceIds + used.mapNotNull { refs.source(it).takeIf(String::isNotBlank) }
        val key = listOf("hub-auto-v2", hub.origin, model.id, sourceKey, who, language, base.encode())
            .joinToString("|").digest()

        // A partially completed cast can resume without buying, downloading or generating
        // the previous speakers again. Account for the source ID as well as the audio bytes.
        refs.generated(key)?.let { ref ->
            val id = refs.source(ref)
            if (ref !in used && id !in sources && refs.fingerprint(ref)?.let { it in fingerprints } != true && available(ref))
                return base.copy(ref = ref, sourceId = id)
        }
        fun keep(sample: GeneratedSample): HubVoice {
            val pcm = sample.pcm
            pcm.checkSample()
            require(sample.text.isNotBlank() && sample.text.length <= 400)
            require(sample.sourceId.isNotBlank() && sample.sourceId !in sources &&
                refs.fingerprint(pcm) !in fingerprints) { "样音与已分配的声音重复" }
            val ref = refs.keepGenerated(key, settings.address, pcm.wav(), sample.text, sample.sourceId)
            return base.copy(ref = ref, sourceId = sample.sourceId)
        }

        var lastFailure: Exception? = null
        val preferred = options.samples.hubModel
        val tried = mutableSetOf<String>()
        suspend fun generate(preferredOnly: Boolean, saved: HubInstance? = null): HubVoice? {
            val active = if (saved != null) listOf(saved) else {
                selected()
                instances()
            }
            val models = saved?.let { listOf(it.modelId) }
                ?: helperModels.filter { (it == preferred) == preferredOnly }
            for (id in models) {
                val designer = HubModels.get(id)
                for (source in active.filter { it.modelId == id && it.id !in tried }) {
                    val config = HubSettings(address = settings.address).switchModel(id)
                    val presets = sources.filter { it.startsWith("preset:") }
                        .mapTo(hashSetOf()) { it.removePrefix("preset:") }
                    val preset = HubVoice.forActor(actor.copy(hubVoices = ""), config, used = presets)
                    val speaker = if (designer.presetStyle && preset.speaker in presets)
                        designer.voices.firstOrNull { it !in presets } ?: continue
                    else preset.speaker
                    val words = if (language == "Chinese") BREEZE_SAMPLE
                        else stockVoiceSample(language, actor.name == NARRATOR)
                    val direction = when {
                        designer.presetStyle -> preset.prompt
                        language == "Chinese" -> base.prompt
                        else -> listOf(actor.gender, actor.age, actor.style, language)
                            .filterNot { it.isBlank() || it == "unknown" }.joinToString("，")
                    }
                    val body = HubRequests.speech(
                        designer, words, direction, base.seed, designer.defaultGuidance, "",
                        speaker, language,
                    )
                    if (designer.id == "omnivoice") {
                        val distinct = designer.distinctDirection(direction, base.seed) { candidate ->
                            body.put("instruct", candidate)
                            "hub:" + (id + "|" + body).digest() in sources
                        }
                        body.put("instruct", distinct)
                    }
                    val sourceId = if (designer.presetStyle) "preset:$speaker"
                        else "hub:" + (id + "|" + body).digest()
                    if (sourceId in sources) continue
                    if (saved != null && !pending(source, body)) continue
                    tried += source.id
                    currentCoroutineContext().ensureActive()
                    refs.rememberDesigner(key, source)
                    report("用 ${designer.label} 准备样音 · $who")
                    val sample = try {
                        design(source, body, report)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (pending(source, body)) throw e
                        // Failed jobs and unusable result WAVs are definitive. A network drop
                        // or cancellation must preserve the ticket for the next run.
                        if (e !is HubTaskEnded && e !is IllegalArgumentException &&
                            !(e is ServiceError && e.code in setOf(400,404,409,422,429))) throw e
                        lastFailure = e
                        report("设计样音不可用，尝试备用来源 · $who")
                        continue
                    } finally {
                        if (!pending(source, body)) refs.rememberDesigner(key, null)
                    }
                    try {
                        return keep(GeneratedSample(sample, words, sourceId))
                    } catch (e: IllegalArgumentException) {
                        lastFailure = e
                        report("样音不合格，尝试备用来源 · $who")
                    }
                }
            }
            return null
        }
        // A running design owns its ticket even if the inventory order changed or a previously
        // unavailable source has recovered. Never start a duplicate while the job is pending.
        refs.pendingDesigner(key)?.let { saved ->
            generate(preferredOnly = false, saved = saved)?.let { return it }
            refs.rememberDesigner(key, null)
        }
        for (source in options.samples.sources) {
            if (source == SampleSource.HUB && !options.explicitSamples) break
            selected() // Check the target before contacting an external service.
            report("准备角色样音 · $who")
            try {
                val sample = checkNotNull(api).externalSample(options, source, actor, language, sources, context)
                return keep(sample)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                lastFailure = e
                report("样音来源不可用，尝试备用来源 · $who")
            }
        }
        if (options.explicitSamples && SampleSource.HUB in options.samples.sources)
            throw IllegalStateException("「$who」没有可用的制样模型，请检查所选来源", lastFailure)
        if (preferred.isNotBlank()) generate(preferredOnly = true)?.let { return it }
        // The reader can still design its own sample if a requested source fails.
        if (model.allowsPrompt)
            return base.copy(pin = model.canPin).withSampleLanguage(model, language)

        report("自动匹配 Hub 音色 · $who")
        val pool = availableVoices()
        val occupiedPaths = pool.filter { it.id in occupied }.mapTo(hashSetOf()) { it.path }
        val choice = pool.asSequence()
            .filterNot { it.id in occupied || it.path in occupiedPaths }
            .filterNot { model.needsTranscript && it.transcript.isBlank() }
            .filterNot { model.id == "vibevoice" && ',' in it.path }
            .filterNot { v -> !v.namedFor(actor) && unassigned.any { v.namedFor(it) } }
            .maxByOrNull { it.fit(actor) }
        fun libraryVoice(v: HubLibraryVoice): HubVoice {
            val ref = refs.server(settings.address, v.id, v.transcript)
            return base.copy(ref = ref, sourceId = refs.source(ref))
        }
        if (choice != null && (choice.namedFor(actor) || choice.genderScore(actor) >= 0))
            return libraryVoice(choice)

        generate(preferredOnly = false)?.let { return it }
        if (choice != null) {
            report("备用音色与角色描述不完全匹配 · $who")
            return libraryVoice(choice)
        }
        if (settings.reference.isNotBlank() && settings.reference !in used)
            return base.copy(ref = settings.reference)
        if (solo && !model.needsRef) return base
        if (options.samples.primary == SampleSource.HUB)
            throw IllegalStateException("「$who」缺少独立参考音，请检查 Hub 音色库或就绪模型", lastFailure)
        report("用手机离线语音准备参考音 · $who")
        try {
            return keep(offlineSample(actor, language, sources, fingerprints))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException(
                "「$who」缺少独立参考音，请检查样音来源、Hub 音色库或手机离线语音，也可为角色手选参考音。",
                lastFailure ?: e,
            )
        }
    }

    private fun HubLibraryVoice.namedFor(a: Actor) =
        (a.aliases + a.name).any { it.isNotBlank() && name.contains(it, ignoreCase = true) }

    private fun HubLibraryVoice.genderScore(a: Actor): Int {
        val label = name.lowercase()
        val gender = when {
            "女" in label || "female" in label -> "female"
            "男" in label || "male" in label -> "male"
            else -> "neutral"
        }
        return when {
            a.gender == "neutral" || gender == "neutral" -> 0
            a.gender == gender -> 30
            else -> -90
        }
    }

    private fun HubLibraryVoice.fit(a: Actor): Int {
        return (if (namedFor(a)) 1000 else 0) +
            genderScore(a) + Casting.tags(a.style).intersect(Casting.tags(name.lowercase())).size * 3
    }

    private suspend fun offlineSample(
        actor: Actor, language: String, used: Set<String>, fingerprints: Set<String>,
    ): GeneratedSample {
        val code = HubRequests.languageCode(language, listOf("zh","en","ja","ko","fr","de","es","ru"), "zh")
        val words = if (code == "zh") BREEZE_SAMPLE else stockVoiceSample(language, actor.name == NARRATOR)
        val pitches = when (actor.gender) {
            "female" -> listOf(1.12f, 1.2f, 1.07f)
            "male" -> listOf(.88f, .8f, .93f)
            else -> listOf(1f, .96f, 1.04f)
        }
        var failure: Exception? = null
        for (engine in systemEngines(context)) {
            fun sourceId(name: String, pitch: Float) = "phone:" + (engine.id + "|" + name + "|" + pitch).digest()
            try {
                val config = EngineConfig(engine = engine.id, language = if (code == "zh") "zh-CN" else code)
                val tts = initSystem(context, config)
                try {
                    val voices = tts.voices.orEmpty()
                        .filter { !it.isNetworkConnectionRequired && it.locale.language == code }
                        .sortedBy { it.name }
                    for (pitch in pitches) {
                        val available = voices.filter { sourceId(it.name, pitch) !in used }
                        if (available.isEmpty()) continue
                        val offset = (actor.name.hashCode() and Int.MAX_VALUE) % available.size
                        for (i in available.indices) {
                            val pick = available[(offset + i) % available.size]
                            currentCoroutineContext().ensureActive()
                            if (tts.setVoice(pick) != TextToSpeech.SUCCESS ||
                                tts.voice?.isNetworkConnectionRequired != false || tts.voice?.name != pick.name ||
                                tts.setPitch(pitch) != TextToSpeech.SUCCESS) continue
                            val file = File.createTempFile("hub-voice-", ".wav", context.cacheDir)
                            try {
                                systemSynthesis(tts, words, file)
                                val pcm = hubPcm(file.inputStream().use { it.readLimited(8 * 1024 * 1024) })
                                pcm.checkSample()
                                if (refs.fingerprint(pcm) !in fingerprints)
                                    return GeneratedSample(pcm, words, sourceId(pick.name, pitch))
                            } finally {
                                file.delete()
                            }
                        }
                    }
                } finally {
                    tts.shutdown()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failure = e
            }
        }
        throw IllegalStateException("手机没有适用于该语种的独立离线音色", failure)
    }
}
