package cn.tingmo.app

import android.content.Intent
import kotlinx.coroutines.flow.first

internal data class PageListenPlan(
    val chapter: Chapter,
    val first: Int,
    val total: Int,
    val missing: Int,
    val characters: Int,
    val cachedStart: Boolean,
) {
    val reuse
        get() = total - first + 1 - missing

    val needsScript
        get() = chapter.total == 0 || chapter.marked < chapter.total

    fun confirmation(cfg: Options, production: Production) = buildString {
        append(chapter.title.take(48)).append('\n')
        append("从第 $first 句听到本章末尾，补配 $missing 句")
        if (reuse > 0) append("，复用 $reuse 句")
        append("。\n\n")
        append("${cfg.engineName} · $characters 字")
        if (cfg.usesHub) append(" · ${cfg.hub.address}")
        else if (cfg.usesCustom)
            append(" · ${cfg.custom.costLabel(characters)}\n朗读稿与模板参数将发送至 ${cfg.custom.access.url}")
        else append(" · 预计 ${cfg.speechCharge(characters).high.yuan()}")
        if (production.cap > 0) append("\n本批预算 ${production.cap.yuan()}")
        if (chapter.listeningLanguage.enabled) append("\n" + chapter.listeningLanguage.notice(cfg))
        if (!production.solo && needsScript) append("\n${cfg.llmTarget} 将分析本章台本，按用量另计。")
        if (cfg.usesHub) {
            append("\n朗读稿、指令及所用参考音将发给该 Hub，服务器可能保留历史。")
            if (!production.solo && cfg.hub.describe) append("自动拟写音色描述会使用 ${cfg.llmTarget}。")
        } else if (cfg.usesCustom) {
            if (!production.solo && cfg.custom.describe) append("\n自动拟写会使用 ${cfg.llmTarget}。")
        } else if (!production.solo && cfg.casting.enabled)
            append(cfg.casting.notice(cfg.prices, cfg.llmTarget))
        else if (production.solo) append("\n单音色 · ${production.voice}")
        if (!cfg.externalVoice) append("\n$MOSS_RETRY_NOTICE")
        append("\n\n仅处理有权使用的内容。")
    }
}

internal fun Library.hasClip(c: Cue) =
    c.clip.isNotBlank() && c.size > 0 && file(c.clip).length() == c.size

/** A later worker may finish first. Only the requested line can release the player. */
internal suspend fun Library.awaitPlayable(id: Long, line: Int) {
    changes.first {
        val ch = chapter(id) ?: error("章节不存在")
        val ready = playableCue(id, line)
        if (!ready && ch.queue != 2) error(ch.error.ifBlank { "尚未生成第 ${line} 句" })
        ready
    }
}

internal fun Library.contiguous(cues: List<Cue>, after: Int): List<Cue> =
    cues.drop(after).takeWhile(::hasClip)

/** Use exactly the same IDs for the preview, analysis, synthesis and the player's first item. */
internal fun Library.scriptUnits(ch: Chapter, lines: List<Cue>): List<Segment> {
    if (ch.total > 0 && lines.size == ch.total)
        return lines.map { Segment(it.id, it.text, false, it.start) }
    return Script.segments(withoutNotes(ch.id, body(ch.id)))
}

internal fun Library.pageListenPlan(id: Long, anchor: Int): PageListenPlan {
    val ch = chapter(id) ?: error("章节不存在")
    val lines = lines(id)
    val units = scriptUnits(ch, lines)
    require(units.isNotEmpty()) { "本章没有可朗读文本" }
    check(lines.size <= units.size && lines.indices.all { lines[it].text == units[it].text }) {
        "分段规则已改变，请先核对旧台本，再重置本章"
    }
    val fallback =
        if (units.any { it.start < 0 }) cuePositions(withoutNotes(id, body(id)), lines) else null
    // An anchor in a paragraph break or a masked footnote belongs to the next readable line.
    val index =
        units.indices.firstOrNull { i ->
            val start = fallback?.get(i) ?: units[i].start
            start + units[i].text.length > anchor.coerceAtLeast(0)
        } ?: units.lastIndex
    var missing = 0
    var characters = 0
    var cachedStart = false
    for (i in index..units.lastIndex) {
        val cue = lines.getOrNull(i)
        if (cue != null && hasClip(cue)) {
            if (i == index) cachedStart = true
        } else {
            missing++
            characters += (cue?.transcript?.takeIf { it.isNotBlank() } ?: units[i].text).length
        }
    }
    return PageListenPlan(ch, units[index].id, units.size, missing, characters, cachedStart)
}

internal fun Reader.playPage(plan: PageListenPlan, wait: Boolean) {
    speech.pause()
    app.deck?.pause()
    session.apply {
        follow = true
        auto = false
        menu = false
        panel = ""
        deckShown = false
    }
    app.startService(
        Intent(app, ListenService::class.java)
            .setAction(if (wait) "follow" else "listen")
            .putExtra("ch", plan.chapter.id)
            .putExtra("line", plan.first)
    )
}

internal fun Reader.listenHere(ch: Chapter, make: Boolean) {
    val reader = session
    val anchor = reader.anchor
    run("定位本页台词") {
        val plan = io { db.pageListenPlan(ch.id, anchor) }
        if (route.page != Screen.Read || session !== reader || session.chapter != ch.id) return@run
        val active = app.active.value
        if (active?.revoiceBook == ch.book) {
            say("请先暂停本书的重配")
            return@run
        }
        when {
            !make && !plan.cachedStart -> say("本页还没有配音，请选择从本页边配边听")
            !make || plan.missing == 0 -> playPage(plan, false)
            plan.chapter.queue == 2 &&
                active != null &&
                (active.pageFirst == 0 || plan.first >= active.pageFirst) -> playPage(plan, true)
            active != null -> say("请先暂停当前制作任务")
            else -> {
                busy = ""
                prepare(listOf(plan.chapter), listen = true, expand = false, page = plan)
            }
        }
    }
}
