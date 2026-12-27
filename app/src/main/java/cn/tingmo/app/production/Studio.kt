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
    private var session: Pair<HubSettings, HubSession>? = null

    private fun settingsFor(book: Long, base: Options): Options {
        val cfg = db.forVolume(book, base)
        if (!cfg.usesHub) return cfg
        cfg.hub.validate()
        val hub =
            cfg.hubSession
                ?: session?.takeIf { it.first == cfg.hub }?.second
                ?: db.hubSession(cfg.hub).also { session = cfg.hub to it }
        hub.onDesign = { db.spend(book, it) }
        return cfg.copy(hubSession = hub)
    }

    internal suspend fun retake(plan: RetakePlan, cfg: Options, report: (Progress) -> Unit) {
        check(db.planRetakes(plan.book, plan.chosen, cfg) == plan) { "台本、录音或费用已变化，请重新确认" }
        val source = RetakeSource(db, plan.book, cfg)
        val settings = settingsFor(plan.book, cfg)
        val byChapter = plan.chosen.groupBy { it.chapter }
        var done = 0
        for (ch in source.chapters) {
            val selected = byChapter[ch.id] ?: continue
            currentCoroutineContext().ensureActive()
            val old = source.selected(ch, selected.mapTo(hashSetOf()) { it.line })
            val before = old.associate { it.id to it.clip }
            val silent = mutableListOf<Cue>()
            val reads = old.mapNotNull {
                source.prepare(it)
                    ?: run {
                        silent.add(it)
                        null
                    }
            }
            if (silent.isNotEmpty()) audio.silence(ch, silent, replacing = before)
            done += silent.size
            audio.run(ch, reads, source.roles, settings, replacing = before) { label, n ->
                report(plan.progress(ch.id, "第 ${ch.no} 章 · $label", done + n))
            }
            done += reads.size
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
        val settings = settingsFor(book, cfg.copy(singleVoice = ""))
        var complete = 0
        for (id in plan.chapters) {
            currentCoroutineContext().ensureActive()
            val ch = db.chapter(id) ?: error("章节已移除")
            val voice = db.boundVoice(book, role, cfg.externalVoice, cfg.voiceScope)
            check(
                ch.book == book &&
                    ch.sameEngine(cfg) &&
                    db.soloInfo(id) == null &&
                    voice.digest() == plan.voiceTag
            ) {
                "章节或音色已变更，请重新确认"
            }
            val (silent, lines) = db.revoiceLines(id, role, plan.voiceTag, rules)
            if (silent.isNotEmpty()) audio.silence(ch, silent)
            complete += silent.size
            audio.run(ch, lines, mapOf(role to Actor(role, voice = voice)), settings) { label, n ->
                report(plan.progress(id, "第 ${ch.no} 章 · $label", complete + n))
            }
            complete += lines.size
        }
        check(complete == plan.count) { "台本已变化，请重新检查剩余句数" }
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
        if (ch.queue != 1) cfg.checkLanguage(ch.listeningLanguage)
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
        if (ch.queue == REVIEWED_AUDIO) db.ensureVoice(ch, cfg, false)
        else ChapterMarking(db, api, ch, cfg, rules, units, lines, ::reportStep).finish(complete)
        if (ch.queue == 1 && !ch.listeningLanguage.enabled) return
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
        val (silent, reads) = selected.partition { !db.hasClip(it) && rules.silences(it) }
        if (ch.queue == 1) {
            Translation.prepare(db, api, ch, cfg, lines, reads, rules) { reportStep(it, 0) }
            return
        }
        if (silent.isNotEmpty()) audio.silence(ch, silent, retake)
        if (reads.isEmpty()) return
        val forCast = reads.map {
            it.copy(
                text = rules.clean(it.text, ANALYSIS),
                lang =
                    if (it.speech.isNotBlank()) it.lang
                    else ch.listeningLanguage.target(it.role).ifBlank { it.lang },
            )
        }
        val settings = settingsFor(ch.book, cfg)
        val roles =
            when {
                cfg.singleVoice.isNotBlank() -> {
                    val voice = cfg.soloBinding()
                    reads.associate { it.role to Actor(it.role, voice = voice) }
                }
                cfg.usesCustom -> customCast(db, api, ch, forCast, cfg) { reportStep(it, ch.ready) }
                cfg.usesHub -> hubCast(db, api, ch, forCast, cfg) { reportStep(it, ch.ready) }
                else -> casting.resolve(
                    if (automatic) ch.copy(queue = REVIEWED_AUDIO) else ch,
                    forCast,
                    cfg,
                ) { reportStep(it, ch.ready) }
            }
        var completed = 0
        // The first page can start playing before the rest of the translated chapter arrives.
        val chunks = ch.speechChunks(reads, fromCue)
        for (part in chunks) {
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
                if (ch.queue == REVIEWED_AUDIO) part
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
            audio.run(
                ch,
                spoken.map { rules.forSpeech(it) },
                roles,
                settings,
                revision = retake?.copy(after = spoken.single()),
                report = ::progress,
            )
            completed += part.size
        }
    }
}
