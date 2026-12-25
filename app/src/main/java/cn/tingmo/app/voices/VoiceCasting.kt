package cn.tingmo.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Owned by one Studio for the complete queue, including all selected chapters. */
class VoiceCasting(private val db: Library, private val api: Cloud, private val gate: RequestGate) {
    private var created = 0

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
                    it.clip.isNotEmpty() && it.size > 0 && db.file(it.clip).length() == it.size
                }
                .mapTo(mutableSetOf()) { it.role }
        val missing =
            cast
                .filter { it.name in spoken && it.voice.isBlank() }
                .sortedWith(compareBy<Actor> { it.rank }.thenByDescending { it.appearances })
        if (missing.isEmpty()) return cast.associateBy { it.name }
        missing.firstOrNull { it.designPending }?.let { error(uncertain(it.name)) }
        val manual = missing.filter { policy.mode(it) == VoiceMode.MANUAL }
        check(manual.isEmpty()) {
            val names = manual.take(4).joinToString("、") { it.name }
            val count = if (manual.size > 4) "等 ${manual.size} 人" else ""
            "请到「角色与音色」为${names}${count}手动选声，再继续合成"
        }
        val custom = missing.filter { policy.mode(it) == VoiceMode.CUSTOM }
        if (custom.isNotEmpty()) {
            val designer = checkNotNull(cfg.provider.designer) { "当前语音模型不支持专属音色，请在设置中关闭自动设计" }
            val limit = policy.limit.coerceIn(1, 50)
            val allowed = custom.take((limit - created).coerceAtLeast(0))
            for (batch in allowed.chunked(VoiceDirector.BATCH)) {
                currentCoroutineContext().ensureActive()
                val contexts = batch.map { VoiceDirector.context(it, lines) }
                val needsBrief = contexts.filter { it.actor.brief.isBlank() }
                val briefs =
                    if (needsBrief.isEmpty()) emptyMap()
                    else {
                        check(cfg.llmReady) { "请先配置 ${cfg.llmName}，或为角色填写声音描述" }
                        report("${cfg.llmName} 拟写音色 · ${needsBrief.size} 人")
                        api.describe(needsBrief, cast, cfg) { db.spend(ch.book, it) }
                            .also { db.storeBriefs(ch.book, it) }
                    }
                for (ctx in contexts) {
                    val a = ctx.actor
                    val brief = a.brief.ifBlank { briefs.getValue(a.name) }
                    val line = ctx.sample()
                    report("MOSS 设计音色 · ${a.name}（${created+1}/$limit）")
                    gate.await()
                    currentCoroutineContext().ensureActive()
                    val cost =
                        cfg.provider.charge(
                            line.trim().characters(),
                            design = true,
                            prices = cfg.prices,
                        )
                    cfg.allowance?.reserve(cost.high)
                    db.reserveVoice(ch.book, a.name, brief)
                    try {
                        val v = designer.create(api, cfg, brief, line)
                        db.bindDesigned(ch.book, a.name, cfg.moss, v, cost)
                        created++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (
                            e is ServiceError &&
                                e.code in setOf(400, 401, 402, 403, 404, 413, 422, 429)
                        ) {
                            db.releaseVoice(ch.book, a.name)
                            throw e
                        }
                        throw IllegalStateException(uncertain(a.name), e)
                    }
                }
                cast = db.cast(ch.book)
            }
            check(allowed.size == custom.size) { "已达到本次 $limit 个专属音色的上限。已有绑定已保存，确认后可继续合成" }
        }
        val public =
            missing.filter { policy.mode(it) == VoiceMode.PUBLIC }.mapTo(mutableSetOf()) { it.name }
        if (public.isNotEmpty()) {
            val pool =
                db.voices().ifEmpty {
                    report("同步公用音色")
                    cfg.provider.voices(api, cfg).also { db.saveVoices(it) }
                }
            cast = Casting.assign(cast, pool, public)
            db.actors(ch.book, cast.filter { it.name in public })
        }
        return cast.associateBy { it.name }
    }

    private fun uncertain(name: String) = "「$name」音色创建结果待核对。请到「角色与音色」同步私有音色，选用已有结果或确认允许重试"
}
