package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Resumes one chapter. Only persisted cues count as completed progress for the next batch. */
internal class ChapterMarking(
    private val db: Library,
    private val api: Cloud,
    private val ch: Chapter,
    private val cfg: Options,
    private val rules: List<TextRule>,
    private val units: List<Segment>,
    private val lines: MutableList<Cue>,
    private val reportStep: (String, Int) -> Unit,
    private val immersion: () -> ImmersionSettings = { db.sampleContext.immersion.settings.value },
) {
    private var actors = db.analysisCast(ch.book)
    private val needsBatches = units.size > Script.WHOLE_UNITS || ch.chars > 8500
    private var memory = db.continuity(ch).let { it.copy(title = rules.clean(it.title, TITLE)) }
    private val prior = if (lines.size < 8) db.previous(ch) else emptyList()

    // A scene can outlive the eight lines retained for speaker context, including across restarts.
    private var background: SceneMix? = null
    private var batchLimit = Int.MAX_VALUE

    private fun SceneMix.after(cues: List<Cue>) =
        SceneMix(
            cues.lastOrNull { it.scene.isNotEmpty() }?.scene ?: scene,
            cues.lastOrNull { it.score.isNotEmpty() }?.score ?: score,
        )

    private fun analysis(u: Segment): Segment {
        val text = rules.clean(u.text, ANALYSIS)
        return if (text.isBlank()) u.copy(text = "（略）", quoted = false, term = true)
        else u.copy(text = text)
    }

    private fun context() =
        (if (lines.size >= 8) lines.takeLast(8) else (prior + lines).takeLast(8)).map {
            it.copy(text = rules.clean(it.text, ANALYSIS))
        }

    suspend fun finish(complete: Boolean) {
        if (ch.queue != 1) {
            check(cfg.singleVoice.isBlank() || complete || lines.isEmpty()) {
                "本章已有部分多角色台本，请先完成拆分或重置该章"
            }
            db.ensureVoice(ch, cfg, lines.isEmpty())
        }
        if (cfg.singleVoice.isNotBlank() && ch.queue != 1 && !complete) {
            val plain = units.map { it.soloCue() }
            db.append(ch, Page(emptyList(), plain), units.size)
            lines += plain
        }
        if (cfg.textOnly) {
            check(lines.size == units.size) { "原文分句未完成，已停止制作" }
            return
        }
        if (needsBatches && lines.size < units.size && memory.plan.isBlank()) {
            reportStep("通读全章与匹配角色", lines.size)
            val review =
                api.survey(units.map(::analysis), actors, context(), cfg, memory) {
                    db.spend(ch.book, it)
                }
            db.survey(ch, review)
            actors = review.actors
            memory = memory.copy(plan = review.synopsis)
        }

        while (lines.size < units.size) {
            currentCoroutineContext().ensureActive()
            reportStep(if (needsBatches) "分段标记" else "通读全章与标记", lines.size)
            val rest = units.subList(lines.size, units.size)
            val group = if (needsBatches) Script.batch(rest) else rest
            append(markWithRetry(if (group.size > batchLimit) group.take(batchLimit) else group))
        }
    }

    private suspend fun markWithRetry(group: List<Segment>): Page {
        var block = group
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return ask(block)
            } catch (e: MarkError) {
                // Keep subsequent batches small after a real truncation. Persist each
                // validated page in finish(), so a failed retry never advances the cursor.
                if (retries > 0 && (e !is IncompleteBatch || retries >= 3 || block.size <= 8)) throw e
                reportStep("复核标记", lines.size)
                block = block.take(maxOf(1, block.size / 2))
                if (e is IncompleteBatch) batchLimit = block.size
                retries++
            }
        }
    }

    private suspend fun ask(block: List<Segment>): Page {
        val end = lines.size + block.size
        val settings = immersion()
        if ((settings.sceneHints || settings.scoreHints) && background == null)
            background = db.previousScene(ch.id).after(lines)
        val window =
            memory.copy(
                following = units.subList(end, minOf(units.size, end + 4)).map(::analysis),
                previousScene = background?.scene.orEmpty(),
                previousScore = background?.score.orEmpty(),
            )
        val marked =
            api.mark(
                block.map(::analysis),
                actors,
                context(),
                cfg.copy(sceneHints = settings.sceneHints, scoreHints = settings.scoreHints),
                window,
                onReview = { reportStep("复核对话说话人", lines.size) },
                onRepair = { reportStep("补标 ${it} 处引语", lines.size) },
            ) {
                db.spend(ch.book, it)
            }
        return marked.copy(
            lines =
                marked.lines.mapIndexed { i, line ->
                    if (line.text == block[i].text) line
                    else
                        line.copy(
                            text = block[i].text,
                            hints =
                                line.hints.copy(
                                    pauses = emptyList(),
                                    readings = emptyList(),
                                    rate = 100,
                                ),
                        )
                }
        )
    }

    private fun append(page: Page) {
        memory = memory.copy(summary = page.summary)
        val frequency = page.lines.groupingBy { it.role }.eachCount()
        val profiles =
            page.cast.map { it.copy(appearances = it.appearances + (frequency[it.name] ?: 0)) }
        actors = profiles
        db.append(ch, page.copy(cast = actors), units.size)
        background = background?.after(page.lines)
        lines += page.lines
    }
}
