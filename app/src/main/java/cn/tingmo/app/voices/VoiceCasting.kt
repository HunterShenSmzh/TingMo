package cn.tingmo.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Owned by one Studio for the complete queue, including all selected chapters. */
class VoiceCasting(private val db: Library, private val api: Cloud, private val gate: RequestGate) {
    private var created = 0
    // A failed brief still consumed its forecast request. Don't transfer it to another role.
    private var skippedDesigns = 0

    suspend fun resolve(
        ch: Chapter,
        lines: List<Cue>,
        cfg: Options,
        report: (String) -> Unit,
    ): Map<String, Actor> {
        var cast = db.cast(ch.book)
        val policy = cfg.casting
        val spoken =
            lines
                .filterNot {
                    db.hasClip(it)
                }
                .mapTo(mutableSetOf()) { it.role }
        val missing = cast.filter { it.name in spoken && it.voice.isBlank() }.sortedWith(voiceOrder)
        if (missing.isEmpty()) return cast.associateBy { it.name }
        missing.firstOrNull { it.designPending }?.let { error(uncertain(it.name)) }
        checkSeriesPending(ch.book, missing)
        val manual = missing.filter { ch.queue != REVIEWED_AUDIO && policy.mode(it) == VoiceMode.MANUAL }
        check(manual.isEmpty()) {
            val names = manual.take(4).joinToString("、") { it.name }
            val count = if (manual.size > 4) "等 ${manual.size} 人" else ""
            "请到「角色与音色」为${names}${count}手动选声，再继续合成"
        }
        if (cfg.provider === MossSpeech && cfg.importsSamples) {
            require(cfg.moss.isNotBlank()) { "请先填写 MOSS 密钥" }
            val shelf = VoiceShelf(db.sampleContext)
            for (a in missing) {
                val language = lines.first { it.role == a.name }.lang
                val item = shelf.prepareRole(db, api, cfg, ch.book, a, language, report)
                val key = shelf.choose(item, cfg.referenceDestination)
                val wav = shelf.resolve(key, cfg, api)
                gate.await()
                currentCoroutineContext()[ProductionNetwork]?.awaitReady()
                currentCoroutineContext().ensureActive()
                db.write {
                    checkSeriesPending(ch.book, listOf(a))
                    db.reserveVoice(ch.book, a.name, a.brief)
                }
                try {
                    val voice = api.register(cfg.moss, a.name,
                        VoiceSample(wav, "wav", (wav.size - 44L) / 48), cfg.ttsTimeoutSeconds)
                    // Sample synthesis was already charged by its source.
                    db.bindDesigned(ch.book, a.name, cfg.moss, voice, null)
                } catch (e: Exception) {
                    if (e.notSubmitted()) {
                        db.releaseVoice(ch.book, a.name)
                        throw e
                    }
                    if (e is CancellationException) throw e
                    throw IllegalStateException(uncertain(a.name), e)
                }
            }
            return db.cast(ch.book).associateBy { it.name }
        }
        // Use the same plan for reviewed, direct and continuous production. The cap
        // limits paid designs, not the number of speakers in the story.
        val plan = ReviewedVoices().apply { include(missing, cfg, created + skippedDesigns) }
        val public = plan.publicVoices
        val custom = missing.filter { it.name in plan.designs }
        if (plan.overLimit > 0) report("已达本次设计上限，其余角色自动匹配公用音色")
        if (custom.isNotEmpty()) {
            val designer = checkNotNull(cfg.provider.designer) { "当前语音模型不支持专属音色，请在设置中关闭自动设计" }
            val limit = policy.limit.coerceIn(1, 50)
            for (batch in custom.chunked(VoiceDirector.BATCH)) {
                currentCoroutineContext().ensureActive()
                val contexts = batch.map { VoiceDirector.context(it, lines) }
                val needsBrief = contexts.filter { it.actor.brief.isBlank() }
                val briefs =
                    if (needsBrief.isEmpty()) emptyMap()
                    else {
                        check(cfg.llmReady) { "请先配置 ${cfg.llmName}，或为角色填写声音描述" }
                        report("${cfg.llmName} 拟写音色 · ${needsBrief.size} 人")
                        try {
                            api.describe(needsBrief, cast, cfg) { db.spend(ch.book, it) }
                                .also { db.storeBriefs(ch.book, it) }
                        } catch (_: MarkError) {
                            report("声音描述不完整，改用公用音色")
                            skippedDesigns += needsBrief.size
                            public.addAll(needsBrief.map { it.actor.name })
                            emptyMap()
                        }
                    }
                for (ctx in contexts) {
                    val a = ctx.actor
                    if (a.name in public) continue
                    val brief = a.brief.ifBlank { briefs.getValue(a.name) }
                    val line = ctx.sample()
                    if (cfg.provider === MossSpeech) {
                        require(cfg.moss.isNotBlank()) { "请先在设置中填写 MOSS 密钥" }
                        require(brief.trim().length in 1..800 && line.trim().length in 1..300) {
                            "请检查「${a.name}」的声音描述和试听文本"
                        }
                    }
                    report("MOSS 设计音色 · ${a.name}（${created+1}/$limit）")
                    gate.await()
                    currentCoroutineContext().ensureActive()
                    val cost =
                        cfg.provider.charge(
                            line.trim().characters(),
                            design = true,
                            prices = cfg.prices,
                        )
                    currentCoroutineContext()[ProductionNetwork]?.awaitReady()
                    val hold = cfg.allowance?.reserve(cost.high)
                    try {
                        db.write {
                            checkSeriesPending(ch.book, listOf(a))
                            db.reserveVoice(ch.book, a.name, brief)
                        }
                    } catch (e: Exception) {
                        if (hold != null) cfg.allowance?.settle(hold, 0.0)
                        throw e
                    }
                    try {
                        val v = designer.create(api, cfg, brief, line)
                        db.bindDesigned(ch.book, a.name, cfg.moss, v, cost)
                        created++
                    } catch (e: Exception) {
                        if (e.notSubmitted()) {
                            if (hold != null) cfg.allowance?.settle(hold, 0.0)
                            db.releaseVoice(ch.book, a.name)
                            throw e
                        }
                        if (e is CancellationException) throw e
                        throw IllegalStateException(uncertain(a.name), e)
                    }
                }
                cast = db.cast(ch.book)
            }
        }
        if (public.isNotEmpty()) {
            report("自动匹配公用音色 · ${public.size} 人")
            val reserved = reservedVoices(ch.book)
            val used = reserved + cast.map { it.voice }
            val cached = db.voices().filter { it.available && !it.personal && !it.hidden }
            val strict = cfg.provider === MossSpeech
            val pool = if (cached.isEmpty() || strict && cached.count { it.id !in used } < public.size) {
                report("同步公用音色")
                cfg.provider.voices(api, cfg).also { db.saveVoices(it) }
            } else cached
            db.write {
                cast = Casting.assign(db.cast(ch.book), pool, public, reservedVoices(ch.book), distinct = strict)
                db.actors(ch.book, cast.filter { it.name in public })
            }
        }
        return cast.associateBy { it.name }
    }

    private fun reservedVoices(book: Long): Set<String> {
        val sid = db.seriesId(book) ?: return emptySet()
        return db.seriesPeople(sid).mapNotNullTo(hashSetOf()) { it.actor.voice.takeIf(String::isNotBlank) }
    }

    private fun checkSeriesPending(book: Long, roles: List<Actor>) {
        val sid = db.seriesId(book) ?: return
        val pending = db.query(
            """SELECT r.book,r.name FROM roles r JOIN series_books s ON s.book=r.book
            WHERE s.sid=? AND r.book<>? AND r.designPending=1""",
            sid, book,
        ) { getLong(0) to getString(1) }
        if (pending.isEmpty()) return
        val people = db.seriesPeople(sid)
        val local = db.localVoices(book)
        val wanted = roles.filterNot { it.name in local }.map { people.match(it)?.actor?.name ?: it.name }
        for ((other, name) in pending) {
            if (name in db.localVoices(other)) continue
            val previous = db.cast(other).firstOrNull { it.name == name && it.designPending } ?: continue
            if ((people.match(previous)?.actor?.name ?: name) in wanted) {
                error("同系列其他卷的" + uncertain(name))
            }
        }
    }

    private fun uncertain(name: String) = "「$name」音色创建结果待核对。请到「角色与音色」同步私有音色，选用已有结果或确认允许重试"
}
