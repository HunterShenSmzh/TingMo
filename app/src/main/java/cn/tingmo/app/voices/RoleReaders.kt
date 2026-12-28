package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase

// Book-local overrides refer to saved service profiles. Credentials and endpoints stay in Vault.
data class RoleReader(val model: String, val source: SampleSource? = null, val fallback: SampleSource? = null) {
    init {
        require(model == "moss" || model in knownModels || customScopePattern.matches(model)) { "未知的角色朗读模型" }
        if (model.startsWith("mimo:") && model != "mimo:CLONE") {
            require(source == null || source == SampleSource.MIMO)
        }
        require(fallback == null || source != null && source != fallback)
    }

    internal val scope: String
        get() = when {
            model == "moss" -> ""
            model.startsWith("fish:") -> fishScope
            model.startsWith("hub:") -> model.substringAfter(':')
            model.startsWith("mimo:") -> MiMoSettings(mode = MiMoMode.valueOf(model.substringAfter(':'))).profile.scope
            else -> model
        }

    fun matches(cfg: Options) = !model.startsWith("custom:") || model == cfg.custom.scope

    private fun target(base: Options): Options =
        when {
            model == "moss" -> base.copy(provider = MossSpeech)
            model.startsWith("fish:") -> base.copy(provider = FishSpeech,
                fish = base.fish.copy(model = FishModel.valueOf(model.substringAfter(':'))))
            model.startsWith("mimo:") -> base.copy(provider = MiMoSpeech,
                mimo = base.mimo.copy(mode = MiMoMode.valueOf(model.substringAfter(':'))))
            model.startsWith("hub:") -> {
                val hub = base.hub.switchModel(model.substringAfter(':'))
                base.copy(provider = HubSpeech, hub = hub, hubSession = base.hubSession.takeIf { hub == base.hub })
            }
            else -> base.copy(provider = CustomSpeech)
        }

    // A saved null source means the model's native default, even if the global picker changes later.
    internal fun resolve(base: Options): Options {
        val reader = target(base)
        if (source != null) return reader.chooseSamples(source, fallback)
        return reader.copy(samples = base.samples.copy(
            primary = reader.recommendedSource,
            fallback = null,
            choices = base.samples.choices - reader.sampleReader,
        ))
    }

    companion object {
        internal fun initial(model: String, base: Options): RoleReader {
            val pin = RoleReader(model)
            val selected = base.selectReader(pin.target(base))
            return if (selected.explicitSamples)
                pin.copy(source = selected.samples.primary, fallback = selected.samples.fallback)
            else pin
        }

        private val knownModels by lazy {
            (HubModels.speech.map { "hub:" + it.id } + FishModel.entries.map { "fish:" + it.name } +
                MiMoMode.entries.map { "mimo:" + it.name }).toSet()
        }
    }
}

internal val Options.readerId: String get() = when {
    usesFish -> "fish:" + fish.model.name
    usesMimo -> "mimo:" + mimo.mode.name
    usesHub -> "hub:" + hub.modelId
    usesCustom -> custom.scope
    else -> "moss"
}

internal fun createRoleReaders(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS role_readers(
        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, role TEXT NOT NULL,
        model TEXT NOT NULL, source TEXT NOT NULL, fallback TEXT NOT NULL, PRIMARY KEY(book,role))""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS role_origins(
        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, role TEXT NOT NULL,
        scope TEXT NOT NULL, stamp TEXT NOT NULL, manual INTEGER NOT NULL, PRIMARY KEY(book,role,scope))""")
}

internal fun Library.roleReaders(book: Long): Map<String, RoleReader> =
    query("SELECT role,model,source,fallback FROM role_readers WHERE book=?", book) {
        fun source(i: Int) = getString(i).takeIf(String::isNotEmpty)?.let(SampleSource::valueOf)
        getString(0) to RoleReader(getString(1), source(2), source(3))
    }.toMap()

internal fun Library.setRoleReader(book: Long, role: String, reader: RoleReader?, base: Options) = write {
    val actor = cast(book).single { it.name == role }
    val old = roleReaders(book)[role]
    if (old == reader) return@write
    if (reader != null) {
        check(reader.matches(base)) { "自定义朗读接口已更改，请重新选择" }
        val cfg = reader.resolve(base)
        cfg.validateRoleReader(role)
        execSQL("INSERT OR REPLACE INTO role_readers VALUES(?,?,?,?,?)",
            arrayOf<Any>(book, role, reader.model, reader.source?.name.orEmpty(), reader.fallback?.name.orEmpty()))
    } else delete("role_readers", "book=? AND role=?", arrayOf(book.toString(), role))
    val models = query("SELECT DISTINCT hub_model FROM chapters WHERE book=?", book) { getString(0) }
    for (scope in models) {
        fun tag(pin: RoleReader?): String {
            val key = pin?.scope ?: scope
            return actor.binding(key.isNotBlank(), key).digest()
        }
        markRoleChange(book, role, scope, tag(old), tag(reader))
    }
}

internal fun Options.validateRoleReader(name: String) {
    check(speechReady) { "请先在「服务」配置 $engineName · $name" }
    if (usesHub) hub.validate()
    if (usesFish) fish.validate()
    if (usesCustom) tts.validate()
    if (importsSamples || autoHubReference || usesCustom && tts.requiresAudio) samples.validate(this)
    validateApiSecrets()
}

internal fun SQLiteDatabase.markRoleChange(book: Long, name: String, scope: String?, old: String, next: String) {
    if (old == next) return
    val args = arrayOf<Any?>(next, old, name, SILENT_CLIP, book, scope, scope)
    execSQL("""UPDATE lines SET prior_voice=CASE
        WHEN prior_voice=? THEN '' WHEN prior_voice='' THEN ? ELSE prior_voice END
        WHERE role=? AND clip!='' AND clip!=? AND ch IN
        (SELECT id FROM chapters WHERE book=? AND (? IS NULL OR hub_model=?)
        AND id NOT IN (SELECT ch FROM production_solo))""", args)
    execSQL("""UPDATE cue_history SET prior_voice=CASE
        WHEN prior_voice=? THEN '' WHEN prior_voice='' THEN ? ELSE prior_voice END
        WHERE role=? AND clip!=? AND solo='' AND ch IN (SELECT id FROM chapters WHERE book=?)
        AND (? IS NULL OR model=?)""", args)
}

internal class RoleRouting(val base: Options, val pins: Map<String, RoleReader>) {
    private val profiles = mutableMapOf<RoleReader, Options>()
    operator fun get(role: String): Options {
        val pin = pins[role] ?: return base
        check(pin.matches(base)) { "「$role」锁定的自定义接口已更改，请在角色与音色中重新选择" }
        return profiles.getOrPut(pin) { pin.resolve(base) }
    }

    // Keep consecutive utterances together for streaming and phrase merging. Never reorder dialogue.
    fun runs(lines: List<Cue>, unmarked: Set<Int> = emptySet()): List<Pair<Options, List<Cue>>> = buildList {
        fun reader(line: Cue) = if (line.id in unmarked) base else this@RoleRouting[line.role]
        var start = 0
        while (start < lines.size) {
            val cfg = reader(lines[start])
            var end = start + 1
            while (end < lines.size && reader(lines[end]) === cfg) end++
            add(cfg to lines.subList(start, end))
            start = end
        }
    }
}

internal fun Map<String, RoleReader>.readerSummary(base: Options): String =
    entries.groupBy({ it.value.resolve(base).readerLabel }, { it.key }).entries.joinToString(" · ") { (label, names) ->
        val who = if (names.size == 1) names.first() else names.first() + "等" + names.size + "人"
        "$who → $label"
    }

internal fun Options.checkRoleLanguages(mode: ListeningLanguage, pins: Map<String, RoleReader>) {
    val narrator = pins[NARRATOR]
    if (!mode.enabled || narrator == null) return checkLanguage(mode)
    checkSpokenLanguages(listOf(mode.dialogue), explicit = true)
    narrator.resolve(this).checkSpokenLanguages(listOf(mode.narrator), explicit = true)
}

internal fun Library.roleRouting(book: Long, cfg: Options) =
    RoleRouting(cfg, if (cfg.singleVoice.isBlank() && !cfg.textOnly) roleReaders(book) else emptyMap())

data class VoiceOrigin(val scope: String, val stamp: String, val manual: Boolean)
internal fun Library.roleOrigins(book: Long) =
    query("SELECT role,scope,stamp,manual FROM role_origins WHERE book=?", book) {
        getString(0) to VoiceOrigin(getString(1), getString(2), getInt(3) == 1)
    }.groupBy({ it.first }, { it.second })

internal fun SQLiteDatabase.recordOrigin(book: Long, role: String, scope: String, value: String, manual: Boolean) {
    if (value.isBlank()) delete("role_origins", "book=? AND role=? AND scope=?", arrayOf(book.toString(), role, scope))
    else execSQL("INSERT OR REPLACE INTO role_origins VALUES(?,?,?,?,?)",
        arrayOf<Any>(book, role, scope, value.digest(), if (manual) 1 else 0))
}

internal fun SQLiteDatabase.recordBindings(book: Long, old: Actor?, next: Actor, manual: Boolean?) {
    val before = hubBindings(old?.hubVoices.orEmpty()) + ("" to old?.voice.orEmpty())
    val after = hubBindings(next.hubVoices) + ("" to next.voice)
    for (scope in before.keys + after.keys) {
        val value = after[scope].orEmpty()
        if (before[scope].orEmpty() == value) continue
        if (manual != null || value.isBlank()) {
            recordOrigin(book, next.name, scope, value, manual ?: false)
            continue
        }
        // A series copy keeps the origin of this exact voice. Ambiguous older records stay unknown.
        val stamp = value.digest()
        val inherited = rawQuery("""SELECT DISTINCT x.manual FROM role_origins x
            JOIN series_books s ON s.book=x.book WHERE s.sid=(SELECT sid FROM series_books WHERE book=?)
            AND x.role=? AND x.scope=? AND x.stamp=? AND x.book<>?
            AND NOT EXISTS (SELECT 1 FROM series_local v WHERE v.book=x.book AND v.name=x.role)
            AND NOT EXISTS (SELECT 1 FROM role_readers r WHERE r.book=x.book AND r.role=x.role)""",
            arrayOf(book.toString(), next.name, scope, stamp, book.toString())
        ).use { if (it.count == 1 && it.moveToFirst()) it.getInt(0) == 1 else null }
        recordOrigin(book, next.name, scope, if (inherited == null) "" else value, inherited ?: false)
    }
}
