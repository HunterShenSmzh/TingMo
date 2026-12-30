package cn.tingmo.app

import android.content.Context
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A portable name in the picker. The opaque key, never a URL or credential, goes into a role. */
internal data class ShelfVoice(
    val origin: String,
    val id: String,
    val name: String,
    val words: String = BREEZE_SAMPLE,
    val owner: String = "",
    val language: String = "Chinese",
) {
    val key get() = listOf("voice-shelf-v1", origin, id, owner, language, words).joinToString("\u0000").digest()
    val local get() = origin == "本机" || origin == "本机 Hub" || origin == "本机角色"

    fun encode() = JSONObject().put("origin", origin).put("id", id).put("name", name.take(120))
        .put("words", words).put("owner", owner).put("language", language).toString()

    companion object {
        fun decode(raw: String) = JSONObject(raw).let {
            ShelfVoice(it.getString("origin"), it.getString("id"), it.getString("name"),
                it.getString("words"), it.getString("owner"), it.getString("language"))
        }
    }
}

internal val Options.referenceDestination: String
    get() = if (usesHub) "hub:" + hubEndpoint(hub.address).toString().digest() + ":" + hub.modelId
        else if (provider === MossSpeech) "moss:" + moss.digest() else voiceScope

internal val Options.shelfHubs: List<String>
    get() = listOf(hub.address, samples.designerAddress).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

internal class VoiceShelf(private val context: Context) {
    private val prefs = context.getSharedPreferences("voice-shelf-v1", 0)
    private val dir = File(context.noBackupFilesDir, "voice-shelf")
    private fun file(key: String): AtomicFile {
        require(key.matches(Regex("[a-f0-9]{64}")))
        return AtomicFile(File(dir, "$key.wav"))
    }

    fun entry(key: String): ShelfVoice? = prefs.getString("item:$key", null)?.let(ShelfVoice::decode)
        ?.takeIf { it.key == key }

    fun items() = prefs.all.keys.filter { it.startsWith("item:") }.mapNotNull { entry(it.drop(5)) }
    fun selected(scope: String, key: String) =
        key.isNotBlank() && prefs.getBoolean("use:$scope:$key", false) && entry(key) != null

    fun remember(v: ShelfVoice) {
        require(v.words.length <= 400)
        check(prefs.edit().putString("item:" + v.key, v.encode()).commit())
    }

    // Scope grants are device-local and explicit. Discovering an old sample does not authorize upload.
    fun choose(v: ShelfVoice, scope: String): String {
        remember(v)
        check(prefs.edit().putBoolean("use:$scope:" + v.key, true).commit())
        return v.key
    }

    fun cached(v: ShelfVoice) = v.local || file(v.key).baseFile.isFile

    fun catalog(db: Library, cfg: Options): List<ShelfVoice> = buildList {
        val hub = HubReferences(context)
        val custom = CustomReferences(context)
        val local = hub.localItems().associateBy { it.id }
        db.query("SELECT DISTINCT name,breeze FROM roles WHERE breeze<>''") {
            getString(0) to getString(1)
        }.forEach { (name, bindings) ->
            for ((scope, raw) in hubBindings(bindings)) {
                if (scope.startsWith("custom:")) {
                    val voice = CustomVoice.decode(raw)
                    if (voice.ref.isNotBlank() && custom.available(scope, voice.ref) && entry(voice.ref) == null)
                        add(ShelfVoice("本机角色", voice.ref, name, voice.transcript, scope))
                } else local[HubVoice.decode(raw).ref]?.let { add(it.copy(name = name)) }
            }
        }
        addAll(local.values)
        addAll(items().filter { cached(it) })
        if (cfg.moss.isNotBlank()) {
            for (v in db.personal(cfg.moss) + db.voices()) if (v.available && !v.hidden)
                add(ShelfVoice("MOSS", v.id, v.name, owner = cfg.moss.digest()))
        }
        if (cfg.mimo.key.isNotBlank()) for ((i, id) in mimoVoices.withIndex()) {
            val lang = if (i < 4) "Chinese" else "English"
            add(ShelfVoice("MiMo", id, id, stockVoiceSample(lang), cfg.mimo.copy(mode = MiMoMode.PRESET).profile.scope, lang))
        }
        if (cfg.fish.key.isNotBlank()) {
            for (id in cfg.samples.fishIds.voiceIds() + cfg.fish.voice) if (fishId.matches(id))
                add(ShelfVoice("Fish", id, if (id == cfg.fish.voice) cfg.fish.title.ifBlank { id } else id,
                    owner = cfg.fish.key.digest()))
        }
        val hubs = cfg.shelfHubs
        for ((i, address) in hubs.withIndex()) {
            val prefix = if (hubs.size == 1) "" else if (i == 0) "朗读 · " else "制样 · "
            for (m in HubModels.speech) for (id in m.voices)
                add(ShelfVoice("Hub:" + m.id, id, prefix + m.label + " · " + id, owner = address.digest()))
        }
        for ((label, tts) in listOf("自定义" to cfg.custom, "自定义制样" to cfg.samples.custom)) {
            if (tts.access.url.isBlank() || !tts.hasVoiceId || tts.requiresAudio) continue
            for (id in tts.availableIds) add(ShelfVoice(label, id, tts.label + " · " + id, owner = tts.scope))
        }
    }.distinctBy { it.key }

    suspend fun registerMoss(v: ShelfVoice, cfg: Options, vm: Reader): String = withContext(Dispatchers.IO) {
        require(cfg.moss.isNotBlank())
        val key = "registered:" + cfg.moss.digest() + ":" + v.key
        val wav = resolve(v.key, cfg, vm.app.api)
        locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            prefs.getString(key, null) ?: run {
                val voice = vm.app.api.register(cfg.moss, v.name,
                    VoiceSample(wav, "wav", (wav.size - 44L) / 48), cfg.ttsTimeoutSeconds)
                check(prefs.edit().putString(key, voice.id).commit())
                vm.db.rememberVoices(cfg.moss, listOf(voice), label = v.name)
                voice.id
            }
        }
    }

    suspend fun fishSample(
        db: Library, api: Cloud, cfg: Options, book: Long, actor: Actor, language: String, report: (String) -> Unit,
    ): CustomVoice {
        val item = prepareRole(db, api, cfg, book, actor, language, report)
        val ref = choose(item, cfg.referenceDestination)
        return CustomVoice("", item.name, ref = ref, transcript = item.words, sourceId = "shelf:$ref")
    }

    // Remember the finished sample before attempting an upload. A retry can reuse the
    // same voice even if registration was interrupted. A series shares its cast.
    suspend fun prepareRole(
        db: Library, api: Cloud, cfg: Options, book: Long, actor: Actor, language: String, report: (String) -> Unit,
    ): ShelfVoice = withContext(Dispatchers.IO) {
        check(cfg.importsSamples)
        val sid = db.seriesId(book)
        val shared = sid != null && actor.name !in db.localVoices(book)
        val owner = if (shared) "series:$sid" else "book:$book"
        val group = listOf(owner, cfg.referenceDestination, cfg.samples.sourceKey(cfg)).joinToString("|").digest()
        val key = "role:$group:" + actor.name.digest()
        locks[(group.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            prefs.getString(key, null)?.let(::entry)?.takeIf { local(it) != null }?.let { return@withLock it }
            val used = prefs.getStringSet("sources:$group", emptySet()).orEmpty()
            val fingerprints = prefs.getStringSet("audio:$group", emptySet()).orEmpty()
            var last: Exception? = null
            for (source in cfg.referenceSources) {
                report("${source.label} 制作样音 · ${actor.name}")
                try {
                    val sample = api.externalSample(cfg, source, actor, language, used, context)
                    val id = HubReferences(context).fingerprint(sample.pcm)
                    check(id !in fingerprints) { "返回了重复样音" }
                    val item = importSample(actor.name, sample.pcm, sample.text)
                    check(prefs.edit().putString(key, item.key)
                        .putStringSet("sources:$group", used + sample.sourceId)
                        .putStringSet("audio:$group", fingerprints + id).commit())
                    return@withLock item
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    last = e
                }
            }
            throw IllegalStateException("「${actor.name}」制样失败，请检查样音来源", last)
        }
    }

    private fun store(v: ShelfVoice, audio: Pcm) {
        audio.checkSample()
        dir.mkdirs()
        val target = file(v.key)
        val output = target.startWrite()
        try {
            output.write(audio.wav())
            target.finishWrite(output)
        } catch (e: Exception) {
            target.failWrite(output)
            throw e
        }
        check(prefs.edit().putString("checksum:" + v.key, HubReferences(context).fingerprint(audio)).commit())
    }

    fun importSample(name: String, data: Pcm, text: String): ShelfVoice {
        data.checkSample()
        val item = ShelfVoice("本机", HubReferences(context).fingerprint(data), name.trim(), text.trim())
        store(item, data)
        remember(item)
        return item
    }

    private fun local(v: ShelfVoice): ByteArray? {
        if (v.origin == "本机角色") return CustomReferences(context).read(v.owner, v.id)
        if (v.origin == "本机 Hub") return HubReferences(context).checkedSample(v.id)
        val target = file(v.key)
        val checksum = prefs.getString("checksum:" + v.key, null) ?: return null
        return runCatching {
            val bytes = target.readFully()
            val pcm = hubPcm(bytes)
            pcm.checkSample()
            check(HubReferences(context).fingerprint(pcm) == checksum)
            bytes
        }.getOrNull()
    }

    suspend fun resolve(key: String, cfg: Options, api: Cloud): ByteArray = withContext(Dispatchers.IO) {
        check(selected(cfg.referenceDestination, key)) { "请在音色库中为当前模型重新选声" }
        val v = checkNotNull(entry(key))
        locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            local(v) ?: run {
                check(!v.local) { "本机样音缺失，请重新导入" }
                val pcm = render(v, cfg, api)
                store(v, pcm)
                pcm.wav()
            }
        }
    }

    private suspend fun render(v: ShelfVoice, cfg: Options, api: Cloud): Pcm {
        val line = Cue(1, v.words, lang = v.language)
        val changed = "来源已变更，请在音色库中重新选择"
        return when (v.origin) {
            "MOSS" -> {
                require(cfg.moss.isNotBlank() && cfg.moss.digest() == v.owner) { changed }
                val request = MossSpeech.render(line, v.id, Options())
                val cost = MossSpeech.charge(request.characters, prices = cfg.prices)
                val sample = cfg.meterSample(cost) {
                    api.stream(MossSpeech.streaming(request, listOf(v.words)).body, cfg.moss,
                        timeoutSeconds = cfg.ttsTimeoutSeconds)
                }
                hubPcm(sample.wav())
            }
            "Fish" -> {
                require(cfg.fish.key.isNotBlank() && cfg.fish.key.digest() == v.owner) { changed }
                val source = cfg.fish.copy(model = cfg.samples.fishModel)
                require(source.model.free)
                val body = JSONObject().put("text", v.words).put("reference_id", v.id)
                    .put("format", "pcm").put("sample_rate", 24000)
                val bytes = cfg.meterSample(source.charge(v.words.toByteArray().size)) {
                    api.fish.synthesize(source, body, timeoutSeconds = cfg.ttsTimeoutSeconds)
                }
                Pcm(24000, bytes, -1)
            }
            "MiMo", "自定义", "自定义制样" -> {
                val source = when (v.origin) {
                    "MiMo" -> Options(provider = MiMoSpeech, mimo = cfg.mimo.copy(mode = MiMoMode.PRESET))
                    "自定义" -> Options(provider = CustomSpeech, custom = cfg.custom)
                    else -> Options(provider = CustomSpeech, custom = cfg.samples.custom)
                }.copy(prices = cfg.prices, ttsTimeoutSeconds = cfg.ttsTimeoutSeconds)
                val tts = source.tts
                require(tts.scope == v.owner && !tts.requiresAudio && v.id in tts.availableIds) { changed }
                tts.validate()
                val request = source.provider.render(line, tts.solo().copy(id = v.id).encode(), source)
                val bytes = cfg.meterSample(source.speechCharge(request.characters)) {
                    source.provider.synthesize(api, request, source)
                }
                samplePcm(bytes)
            }
            else -> {
                val address = requireNotNull(cfg.shelfHubs.firstOrNull { it.digest() == v.owner }) { changed }
                if (v.origin == "Hub 音色库") hubPcm(AudioCppHub(address).voiceAudio(v.id))
                else {
                    require(v.origin.startsWith("Hub:")) { changed }
                    hubSample(context, cfg.copy(hub = HubSettings(address = address)), v.origin.removePrefix("Hub:"),
                        Actor(NARRATOR), v.language, emptySet(), v.id, v.words).pcm
                }
            }
        }
    }

    private companion object {
        val locks = List(16) { Mutex() }
    }
}
