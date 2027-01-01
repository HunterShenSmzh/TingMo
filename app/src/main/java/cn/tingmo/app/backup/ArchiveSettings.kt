package cn.tingmo.app

import android.content.Context
import org.json.JSONObject

/** Portable keys travel separately. Device ciphertext is only used for local rollback. */
internal object ArchiveSettings {
    private val stores = listOf("options", "listen", "shelf-ui", "reading-v1", ThemeFile.STORE, "immersive-sound")
    private val serviceFields =
        setOf(
            "ds",
            "moss",
            "fish",
            "fishKey",
            "useFish",
            "mimo",
            "mimoKey",
            "useMimo",
            "custom",
            "customKey",
            "samples",
            "sampleHttp",
            "sampleHttpKey",
            "openAi",
            "openAiKey",
            "anthropic",
            "anthropicKey",
            "textApi",
            "useCustom",
            "useHub",
        )

    private fun areas(spec: ArchiveSpec, journal: Boolean) =
        if (journal && spec.keys) stores + "speech-engine" else stores

    private val strings =
        setOf(
            "model",
            "direction",
            "dict",
            "template",
            "narratorVoice",
            "supportVoice",
            "guestVoice",
            "voiceStyle",
            "prices",
        )
    private val switches =
        setOf(
            "rhythm",
            "language",
            "pronunciation",
            "freeDialogue",
            "mergeShortV2",
            "streaming",
            "voiceDesign",
            "publicWhenOff",
        )
    private val bookKey = Regex("""(?:rules|purify|seconds)\.[0-9]+""")
    internal val layout =
        mapOf(
            "font" to readerFonts.indices,
            "weight" to 0..2,
            "size" to 12..44,
            "letter" to -5..30,
            "line" to 0..32,
            "paragraph" to 0..40,
            "indent" to 0..4,
            "left" to 0..68,
            "right" to 0..68,
            "top" to 0..72,
            "bottom" to 0..72,
            "title" to 0..2,
            "titleSize" to 0..16,
            "aboveTitle" to 0..56,
            "belowTitle" to 0..56,
        )
    internal val flags = setOf("underline", "justify", "bottomAlign")
    private val reader =
        buildMap<String, IntRange> {
            put("theme", papers.indices)
            put("night", papers.indices)
            put("day", papers.indices)
            put("appearanceMode", 0..2)
            put("turn", Turn.entries.indices)
            put("transform", 0..2)
            put("orientation", 0..2)
            put("autoTime", 3..90)
            put("timeout", 0..5)
            put("speakerMode", 0..2)
            put("brightness", 2..100)
            put("opacity", 5..100)
            put("fontVersion", 0..Int.MAX_VALUE)
            put("imageVersion", 0..Int.MAX_VALUE)
            for (i in 0..8) put("zone$i", ReadAction.entries.indices)
            for (label in listOf("top", "bottom")) {
                for (i in 0..2) put("$label$i", tipOptions.indices)
                put("margin$label", 0..64)
                put("space$label", 0..18)
            }
            for (i in papers.indices) {
                put("ink.$i", Int.MIN_VALUE..Int.MAX_VALUE)
                put("paper.$i", Int.MIN_VALUE..Int.MAX_VALUE)
            }
        }
    private val readerFlags =
        setOf(
            "shared",
            "systemBrightness",
            "hideTop",
            "hideBottom",
            "cutout",
            "select",
            "tap",
            "volume",
            "volumeAudio",
            "spread",
            "continuous",
            "split",
            "guided",
            "showtop",
            "showbottom",
            "linetop",
            "linebottom",
        ) + papers.indices.map { "image.$it" }
    private val style = Regex("""style\.[0-9]+\.""")
    private val keyCode = Regex("""key[0-9]{1,5}""")

    internal fun readingRange(k: String): IntRange? =
        when {
            k.startsWith("seconds.") -> 0..Int.MAX_VALUE
            k.matches(keyCode) -> hardwareActions.indices
            else -> reader[k] ?: layout[k.replaceFirst(style, "")]
        }

    private fun allowed(area: String, key: String, spec: ArchiveSpec, journal: Boolean): Boolean {
        if (area == "reading-v1" && key.matches(bookKey)) return spec.library
        if (!spec.settings) return false
        if (
            journal &&
                spec.keys &&
                (area == "speech-engine" || area == "options" && key in serviceFields)
        )
            return true
        return when (area) {
            "options" ->
                key in strings || key in switches || key == "designLimit" || key == "parallelism" ||
                    key == "llmTimeoutSeconds" || key == "ttsTimeoutSeconds"
            "listen" ->
                key in
                    setOf(
                        "pacing",
                        "minimumGap",
                        "expression",
                        "skipLongSilence",
                        "speed",
                        "align",
                        "playerTheme",
                        "backSeconds",
                        "forwardSeconds",
                    )
            "immersive-sound" -> key in setOf("scene", "score", "sceneLevel", "scoreLevel",
                "effectsLevel", "pureVoice", "effectsEnabled", "mixAmbience", "duck", "last.music-v1",
                "last.ambience-v1", "last.effects-v1")
            "shelf-ui" -> key in setOf("grid", "sort", "desc", "covers", "columns", "positions")
            ThemeFile.STORE -> key == ThemeFile.KEY
            "reading-v1" ->
                key.length <= 80 &&
                    (readingRange(key) != null ||
                        key in readerFlags ||
                        key.replaceFirst(style, "") in flags)
            else -> false
        }
    }

    fun collect(
        context: Context,
        spec: ArchiveSpec,
        secrets: List<String> = emptyList(),
        journal: Boolean = false,
    ): JSONObject {
        val data = JSONObject()
        for (area in areas(spec, journal)) {
            val obj = JSONObject()
            context.getSharedPreferences(area, 0).all.forEach { (key, value) ->
                if (
                    allowed(area, key, spec, journal) &&
                        value != null &&
                        secrets.none { it.isNotBlank() && value is String && value.contains(it) }
                )
                    obj.put(key, value)
            }
            data.put(area, obj)
        }
        return data
    }

    fun apply(
        context: Context,
        spec: ArchiveSpec,
        data: JSONObject,
        dryRun: Boolean = false,
        trusted: Boolean = false,
    ) {
        val selected = areas(spec, trusted)
        require(data.keys().asSequence().all { it in selected })
        for (area in selected) {
            if ((area == ThemeFile.STORE || area == "immersive-sound") && !data.has(area)) continue
            val prefs = context.getSharedPreferences(area, 0)
            val editor = prefs.edit()
            prefs.all.keys.filter { allowed(area, it, spec, trusted) }.forEach { editor.remove(it) }
            val obj = data.getJSONObject(area)
            for (key in obj.keys()) {
                require(allowed(area, key, spec, trusted)) { "备份包含不受支持的设置项" }
                val v = obj.get(key)
                if (!trusted)
                    when (area) {
                        "options" ->
                            when (key) {
                                in switches -> require(v is Boolean)
                                "parallelism" -> require(v is Int && v in 1..4)
                                "llmTimeoutSeconds", "ttsTimeoutSeconds" ->
                                    require(v is Int && v in 0..MAX_MODEL_TIMEOUT_SECONDS)
                                "designLimit" -> require(v is Int && v in 1..50)
                                else -> {
                                    require(v is String)
                                    when (key) {
                                        "dict" -> Script.dictionary(v)
                                        "template" -> MossSpeech.preview(v)
                                        "prices" -> PriceBook.decode(v)
                                        "narratorVoice",
                                        "supportVoice",
                                        "guestVoice" -> VoiceMode.valueOf(v)
                                    }
                                }
                            }
                        "listen" ->
                            when (key) {
                                "pacing" -> require(v is Int && v in Pacing.labels.indices)
                                "minimumGap" -> require(v is Int && v in 0..Pacing.MAX_GAP)
                                "playerTheme" -> require(v is Int && v in 0..2)
                                "backSeconds",
                                "forwardSeconds" -> require(v is Int && v in jumpChoices)
                                "speed" -> require(v is Number && v.toFloat() in .1f..5f)
                                else -> require(v is Boolean)
                            }
                        "immersive-sound" -> when (key) {
                            "sceneLevel", "scoreLevel", "effectsLevel" -> require(v is Number && v.toFloat() in 0f..1f)
                            "duck" -> require(v is Int && v in 0..3)
                            "scene", "last.ambience-v1" -> require(v is String && (v in sceneIds || v == "" || v == "auto"))
                            "score", "last.music-v1" -> require(v is String &&
                                (v in scoreIds || v == "" || v == "auto" || extraScore.matches(v) || v.personalMusic()))
                            "last.effects-v1" -> require(v == "" || v == "auto")
                            else -> require(v is Boolean)
                        }
                        "shelf-ui" ->
                            when (key) {
                                "sort" -> require(v is Int && v in ShelfOrder.entries.indices)
                                "positions" ->
                                    require(
                                        v is String &&
                                            v.split(',').all {
                                                it.removePrefix("series-").toLongOrNull()?.let { id
                                                    ->
                                                    id > 0
                                                } == true
                                            }
                                    )
                                "covers" -> require(v is Int && v in 0..2)
                                "columns" -> require(v is Int && (v == 0 || v in 2..4))
                                else -> require(v is Boolean)
                            }
                        ThemeFile.STORE -> {
                            require(v is String)
                            ThemeFile.decode(v)
                        }
                        "reading-v1" -> {
                            val range = readingRange(key)
                            when {
                                key.startsWith("rules.") -> {
                                    require(v is String)
                                    replacementRules(v)
                                }
                                range != null -> require(v is Int && v in range)
                                else -> require(v is Boolean)
                            }
                        }
                    }
                when (v) {
                    is String -> editor.putString(key, v)
                    is Boolean -> editor.putBoolean(key, v)
                    is Number ->
                        if (
                            area == "listen" && key == "speed" ||
                                area == "immersive-sound" && key.endsWith("Level") ||
                                area == "speech-engine" && key in setOf("speed", "pitch")
                        )
                            editor.putFloat(key, v.toFloat())
                        else {
                            require(v is Int)
                            editor.putInt(key, v)
                        }
                    else -> error("备份配置类型不支持")
                }
            }
            if (!dryRun) check(editor.commit()) { "无法写入本机设置" }
        }
    }
}
