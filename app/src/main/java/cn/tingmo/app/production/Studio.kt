package cn.tingmo.app

import android.media.MediaMetadataRetriever
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class Progress(
    val ch: Long,
    val name: String,
    val step: String,
    val done: Int = 0,
    val total: Int = 0,
    val revoiceBook: Long = 0,
    val pageFirst: Int = 0,
    val queueMode: Int = 0,
    val onlyCue: Int = 0,
    val sampleEnd: Int = 0,
    val automatic: Boolean = false,
) {
    val label
        get() = if (total == 0) step else "$step · $done/$total"
}

internal fun duration(file: File): Long {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.path)
        return retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
    } finally {
        retriever.release()
    }
}

internal class ChapterInputError(message: String) : IllegalArgumentException(message)

class Studio(
    private val db: Library,
    private val api: Cloud,
    private val metadata: (File) -> Long = ::duration,
    private val interval: Long = 1600L,
    retryDelays: List<Long> = MOSS_RETRY_DELAYS,
) {
    private val gate = RequestGate(interval, retryDelays)
    private val audio = AudioQueue(db, api, metadata, gate)
    private val casting = VoiceCasting(db, api, gate)
    private val fishDesigns = FishCasting()
    private var session: Pair<HubSettings, HubSession>? = null

    private fun settingsFor(book: Long, base: Options): Options {
        val cfg = db.forVolume(book, base).copy(sampleReceipt = { db.spend(book, it) })
        if (cfg.usesCustom || cfg.usesFish) return cfg.copy(sampleStore = CustomReferences(db.sampleContext))
        if (!cfg.usesHub) return cfg
        cfg.hub.validate()
        val hub =
            cfg.hubSession
                ?: session?.takeIf { it.first == cfg.hub }?.second
                ?: db.hubSession(cfg.hub).also { session = cfg.hub to it }
        hub.onDesign = { db.spend(book, it) }
        hub.configureSources(api, cfg)
        return cfg.copy(hubSession = hub)
    }

    private fun checkCustomSamples(book: Long, cfg: Options, roles: Set<String>? = null) {
        if (!cfg.usesCustom || !cfg.tts.requiresAudio || cfg.referenceSources.isNotEmpty())
            return
        // A previously generated sample remains usable after the free source is
        // disabled. Do not order analysis or voice descriptions when none can work.
        val available = if (cfg.singleVoice.isNotBlank()) db.savedCustomSolo(book, cfg) != null
        else {
            val store = cfg.sampleStore ?: CustomReferences(db.sampleContext)
            fun has(actor: Actor) = actor.hubBinding(cfg.voiceScope).takeIf { it.isNotBlank() }?.let {
                store.available(cfg.voiceScope, CustomVoice.decode(it).ref)
            } == true
            if (roles == null) db.analysisCast(book).any(::has)
            else db.cast(book).associateBy { it.name }.let { people ->
                roles.all { people[it]?.let(::has) == true }
            }
        }
        check(available) { "自定义朗读需要参考音，请先选择角色样音来源" }
    }

    // Retakes skip normal casting, but an automatically selected local sample
    // may have disappeared since the original recording or a backup restore.
    private suspend fun checkReferences(
        ch: Chapter,
        reads: List<Cue>,
        roles: Map<String, Actor>,
        cfg: Options,
        report: (String) -> Unit,
    ) {
        if (reads.isEmpty() || !(cfg.autoHubReference || cfg.usesCustom && cfg.tts.requiresAudio)) return
        cfg.checkSpokenLanguages(reads.map { it.lang })
        val work = Takes.plan(reads, roles.mapValues { it.value.voice }, cfg)
            .filterNot { take -> take.hashes.all { db.cachedClip(0, it) != null } }
            .flatMap { it.cues }
        if (work.isEmpty()) return
        val resolved = if (cfg.usesHub) hubCast(db, api, ch, work, cfg, report)
            else customCast(db, api, ch, work, cfg, report)
        check(work.all { roles.getValue(it.role).voice == resolved.getValue(it.role).voice }) {
            "已补齐遗失的角色样音，音色或用量有变化，请重新核对重配范围"
        }
    }

    internal suspend fun retake(plan: RetakePlan, cfg: Options, report: (Progress) -> Unit) {
        check(db.planRetakes(plan.book, plan.chosen, cfg) == plan) { "台本、录音或费用已变化，请重新确认" }
        val source = RetakeSource(db, plan.book, cfg)
        val byChapter = plan.chosen.groupBy { it.chapter }
        var done = 0
        for (ch in source.chapters) {
            val selected = byChapter[ch.id] ?: continue
            currentCoroutineContext().ensureActive()
            db.autoMp3.editing(ch.id).use {
                val (cast, old) = source.selected(ch, selected.mapTo(hashSetOf()) { it.line })
                val before = old.associate { it.id to it.clip }
                val silent = mutableListOf<Cue>()
                val reads = old.mapNotNull {
                    source.prepare(it, cast)
                        ?: run {
                            silent.add(it)
                            null
                        }
                }
                if (silent.isNotEmpty()) audio.silence(ch, silent, replacing = before)
                done += silent.size
                for ((reader, group) in source.runs(reads, cast)) {
                    val settings = settingsFor(plan.book, reader)
                    if (!cast.solo) checkReferences(ch, group, cast.roles, settings) {
                        report(plan.progress(ch.id, it, done))
                    }
                    audio.run(ch, group, cast.roles, settings, replacing = before) { label, n ->
                        report(plan.progress(ch.id, "第 ${ch.no} 章 · $label", done + n))
                    }
                    done += group.size
                }
            }
        }
    }

    internal suspend fun revoice(
        book: Long,
        role: String,
        signature: String,
        cfg: Options,
        report: (Progress) -> Unit,
    ) {
        val plan = db.revoicePlan(book, role, cfg)
        check(plan.signature == signature) { "待重配的台词或音色已变化，请重新确认" }
        val rules = db.filters(book)
        val routing = db.roleRouting(book, cfg.copy(singleVoice = ""))
        val settings = settingsFor(book, routing[role])
        var expected = plan.voiceTag
        var complete = 0
        for (id in plan.chapters) {
            currentCoroutineContext().ensureActive()
            db.autoMp3.editing(id).use {
                val ch = db.chapter(id) ?: error("章节已移除")
                val voice = db.boundVoice(book, role, settings.externalVoice, settings.voiceScope)
                check(
                    ch.book == book &&
                        (role in routing.pins || ch.sameEngine(cfg)) &&
                        db.soloInfo(id) == null &&
                        voice.digest() == expected
                ) {
                    "章节或音色已变更，请重新确认"
                }
                val (silent, lines) = db.revoiceLines(id, role, plan.voiceTag, rules, settings)
                val roles = if (voice.isBlank() && lines.isNotEmpty()) {
                    castRoles(ch, lines, settings, automatic = true) { report(plan.progress(id, it, complete)) }
                        .also { expected = it.getValue(role).voice.digest() }
                } else mapOf(role to Actor(role, voice = voice))
                checkReferences(ch, lines, roles, settings) { report(plan.progress(id, it, complete)) }
                if (silent.isNotEmpty()) audio.silence(ch, silent)
                complete += silent.size
                audio.run(ch, lines, roles, settings) { label, n ->
                    report(plan.progress(id, "第 ${ch.no} 章 · $label", complete + n))
                }
                complete += lines.size
            }
        }
        check(complete == plan.count) { "台本已变化，请重新检查剩余句数" }
    }

    private suspend fun castRoles(
        ch: Chapter, lines: List<Cue>, settings: Options, automatic: Boolean, report: (String) -> Unit,
    ): Map<String, Actor> = when {
        settings.usesFish -> fishCast(db, api, ch, lines, settings, fishDesigns, report)
        settings.usesCustom -> customCast(db, api, ch, lines, settings, report)
        settings.usesHub -> hubCast(db, api, ch, lines, settings, report)
        else -> casting.resolve(if (automatic) ch.copy(queue = REVIEWED_AUDIO) else ch, lines, settings, report)
    }

    suspend fun produce(
        ch: Chapter,
        cfg: Options,
        only: Int = 0,
        fromCue: Int = 0,
        revision: CueRevision? = null,
        throughCue: Int = 0,
        automatic: Boolean = false,
        report: (Progress) -> Unit,
    ) {
        check(ch.queue != DIRECT_TEXT || cfg.textOnly) { "请从原文直读队列继续制作" }
        if (cfg.textOnly) {
            require(ch.queue != 1 && cfg.singleVoice.isNotBlank() && !ch.listeningLanguage.enabled &&
                only == 0 && revision == null) { "原文直读仅支持原文和单一旁白，请重新确认制作设置" }
        }
        val routing = db.roleRouting(ch.book, cfg)
        if (ch.queue != 1) {
            check(cfg.externalVoice || cfg.singleVoice != "@hub") { "请先为 MOSS 选择单音色" }
            cfg.checkRoleLanguages(ch.listeningLanguage, routing.pins)
        }
        check(!ch.languageConflict) { "请在台本页清除旧语言音频或沿用原设置" }
        if (
            ch.listeningLanguage.split &&
                (cfg.singleVoice.isNotBlank() || db.soloInfo(ch.id)?.second == true)
        )
            error("旁白和对白分语种需要多角色台本，请切换多角色模式，已有单音色台本请先重置")
        if (revision != null) {
            check(
                only == revision.before.id &&
                    ch.queue != 1 &&
                    db.lines(ch.id).singleOrNull { it.id == only } == revision.before
            ) {
                "台本已变化，请重新确认"
            }
        }
        if (ch.queue == REVIEWED_AUDIO) {
            check(only == 0 && fromCue == 0 && ch.scripted) { "第 ${ch.no} 章缺少完整校对稿" }
            db.checkReviewed(ch, cfg)
        }
        db.startLanguage(ch)
        val lines = db.lines(ch.id).toMutableList()
        if (cfg.textOnly) check(lines.none { it.speech.isNotBlank() || it.dub != null }) {
            "本章有修订读稿或译稿，请沿用原台本制作，或选择未修改的章节直读"
        }
        val complete = ch.total > 0 && lines.size == ch.total
        val rules = db.filters(ch.book)
        val units = db.scriptUnits(ch, lines)
        require(fromCue == 0 || only == 0 && fromCue in 1..units.size && ch.queue != 1) {
            "本页起点已变化，请重新选择"
        }
        require(throughCue == 0 || fromCue > 0 && throughCue in fromCue..units.size) {
            "试听范围已变化，请重新选择"
        }
        require(only == 0 || complete && lines.any { it.id == only }) { "请先拆完本章台本" }
        if (units.isEmpty()) throw ChapterInputError("本章没有可朗读文本")
        if (lines.size > units.size || lines.indices.any { lines[it].text != units[it].text })
            throw ChapterInputError("分段规则已改变，请先核对旧台本，再重置本章")

        fun reportStep(label: String, n: Int) =
            report(Progress(ch.id, ch.title, label, n, units.size))
        if (!complete && ch.queue != 1) {
            if (cfg.singleVoice.isBlank()) checkCustomSamples(ch.book, cfg)
            else {
                val languages = units.asSequence()
                    .filter { it.id >= fromCue && (throughCue <= 0 || it.id <= throughCue) }
                    .map { it.soloCue() }.filterNot { rules.silences(it, cfg) }
                    .map { it.spokenLanguage(ch.listeningLanguage) }.toSet()
                cfg.checkSpokenLanguages(languages)
                if (languages.isNotEmpty()) checkCustomSamples(ch.book, cfg)
            }
        }
        if (ch.queue == REVIEWED_AUDIO) db.ensureVoice(ch, cfg, false)
        else ChapterMarking(db, api, ch, cfg, rules, units, lines, ::reportStep).finish(complete)
        if (ch.queue == 1 && !ch.listeningLanguage.enabled) return
        // A capped queue must reserve narration before spending any budget on an optional mix.
        fun arrange() {
            if (only == 0 && throughCue == 0 && ch.queue != 1 &&
                !cfg.textOnly && cfg.singleVoice.isBlank()) {
                (db.sampleContext as? TingMo)?.immersion?.director?.arrange(ch, cfg)
            }
        }
        val capped = (cfg.allowance?.cap ?: 0.0) > 0.0
        if (!capped) arrange()
        val retake =
            if (only == 0) null
            else {
                val original = lines.single { it.id == only }
                val next = revision?.after ?: original
                val target = ch.listeningLanguage.target(next.role)
                CueRevision(
                    original,
                    next.copy(
                        clip = "",
                        size = 0,
                        duration = 0,
                        dub =
                            original.dub?.takeIf {
                                it.target == target &&
                                    original.role == next.role &&
                                    original.speech == next.speech
                            },
                    ),
                )
            }
        val selected =
            when {
                retake != null -> listOf(retake.after)
                fromCue > 0 ->
                    lines.subList(fromCue - 1, throughCue.takeIf { it > 0 } ?: lines.size)
                else -> lines
            }
        val (silent, reads) = selected.partition { !db.hasClip(it) && rules.silences(it, routing[it.role]) }
        if (ch.queue == 1) {
            Translation.prepare(db, api, ch, cfg, lines, reads, rules) { reportStep(it, 0) }
            return
        }
        val forCast = reads.map {
            it.copy(
                text = rules.clean(it.text, ANALYSIS),
                lang = it.spokenLanguage(ch.listeningLanguage),
            )
        }
        val missing = forCast.filterNot(db::hasClip)
        if (missing.isNotEmpty()) {
            for ((reader, group) in missing.groupBy { routing[it.role] }) {
                if (reader !== cfg) reader.validateRoleReader(group.first().role)
                reader.checkSpokenLanguages(group.map { it.lang })
                checkCustomSamples(ch.book, reader, group.mapTo(hashSetOf()) { it.role })
                if ((reader.allowance?.cap ?: 0.0) > 0 && (reader.usesCustom || reader.usesFish)) {
                    check(!reader.speechCharge(1).incomplete) { "使用预算时，请先填写语音单价，免费填 0" }
                }
            }
            if (!cfg.llmReady) {
                check(reads.none { !db.hasClip(it) && Translation.pending(it, ch.listeningLanguage, rules) != null }) {
                    "翻译需要先配置 ${cfg.llmName}"
                }
            }
        }
        if (silent.isNotEmpty()) audio.silence(ch, silent, retake)
        if (missing.isEmpty()) {
            if (capped) arrange()
            return
        }
        val byReader = forCast.groupBy { routing[it.role] }
        val prepared = mutableMapOf<Options, Pair<Options, Map<String, Actor>>>()
        suspend fun resolveCast(cfg: Options, settings: Options, forCast: List<Cue>): Map<String, Actor> =
            when {
                cfg.singleVoice.isNotBlank() -> {
                    val voice = if (settings.usesCustom && settings.tts.requiresAudio || settings.autoFishSolo) {
                        db.customSoloSample(api, ch, settings, missing.first().lang) {
                            reportStep(it, ch.ready)
                        }
                    } else if (settings.usesHub && settings.autoHubReference &&
                        settings.hub.reference.isBlank()) {
                        val original = if (settings.hub.model.needsRef) null else
                            lines.firstOrNull { it.clip.isNotBlank() && it.clip != SILENT_CLIP && db.hasClip(it) }
                        // Don't mix an existing default solo recording with an automatic
                        // narrator selected later in another book or during a preview.
                        val previous = original?.let { old ->
                            val stamp = db.query(
                                "SELECT stamp FROM render_keys WHERE ch=? AND num=? AND clip=?",
                                ch.id, old.id, old.clip,
                            ) { getString(0) }.singleOrNull()
                            val line = rules.forSpeech(old)
                            listOf(settings.soloBinding(line.lang), settings.soloBinding())
                                .distinct().firstOrNull { binding ->
                                    HubSpeech.render(line, binding, settings).cacheKey.digest() == stamp
                                }
                        }
                        previous ?: checkNotNull(settings.hubSession).auto
                            .solo(ch.ready > 0, missing.first().lang) { reportStep(it, ch.ready) }.encode()
                    } else settings.soloBinding(missing.first().lang)
                    reads.associate { it.role to Actor(it.role, voice = voice) }
                }
                else -> castRoles(ch, forCast, settings, automatic) { reportStep(it, ch.ready) }
            }
        var completed = 0
        // The first page can start playing before the rest of the translated chapter arrives.
        val chunks = ch.speechChunks(reads, fromCue)
        for (part in chunks) {
            if (part.all(db::hasClip)) {
                completed += part.size
                continue
            }
            fun progress(label: String, n: Int) {
                if (fromCue == 0) reportStep(label, completed + n + silent.size)
                else
                    report(
                        Progress(
                            ch.id,
                            ch.title,
                            label,
                            completed + n + silent.size,
                            selected.size,
                            pageFirst = fromCue,
                        )
                    )
            }
            val spoken =
                if (cfg.textOnly || ch.queue == REVIEWED_AUDIO) part
                else
                    Translation.prepare(
                        db,
                        api,
                        ch,
                        cfg,
                        lines,
                        part,
                        rules,
                        persist = retake == null,
                    ) {
                        progress(it, 0)
                    }
            // Do not buy designs or provision references before successfully
            // preparing the first outstanding translation batch.
            var offset = 0
            for ((reader, run) in routing.runs(spoken)) {
                if (!run.all(db::hasClip)) {
                    val (settings, roles) = prepared[reader] ?: run {
                        val options = settingsFor(ch.book, reader)
                        val cast = resolveCast(reader, options, byReader.getValue(reader))
                        (options to cast).also { prepared[reader] = it }
                    }
                    audio.run(ch, run.map { rules.forSpeech(it) }, roles, settings,
                        revision = retake?.copy(after = spoken.single())) { label, n -> progress(label, offset + n) }
                }
                offset += run.size
            }
            completed += part.size
        }
        if (capped) arrange()
    }
}
