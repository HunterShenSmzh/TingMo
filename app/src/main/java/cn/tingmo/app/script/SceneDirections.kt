package cn.tingmo.app

import org.json.JSONObject

/** These fields are delivered only with a regular marking request, never as another model call. */
internal fun Options.trackDirections(input: JSONObject, ctx: Continuity): String {
    if (!sceneHints && !scoreHints) return ""
    return buildString {
        append("\n完成台本后，在同一 JSON 顶层追加以下数组。每项为[本批旁白编号,代码字符串]，按编号升序，每个数组每句最多一项。")
        append("只标当前现场的持续变化，省略即延续，未变化返回空数组。章首确认承接上章时重申一次。")
        append("标题、对白提及、回忆、假设、否定、比喻均不触发新音轨。不要给引语、术语或上下文编号加标记。")
        if (sceneHints) {
            input.put("previousScene", trackId(ctx.previousScene, sceneIds).ifEmpty { "none" })
            append(
                "\n环境声 scene，前态见 previousScene。rain 室外雨（含雨夜），window_rain 室内听雨，sea 海浪，wind 风声，forest 林间，night 夜虫。"
            )
            append("环境声消失时标 \"none\"。如雨夜进屋仍听见雨，随后雨停，用 \"scene\":[[1,\"rain\"],[5,\"window_rain\"],[9,\"none\"]]。")
        }
        if (scoreHints) {
            input.put("previousScore", trackId(ctx.previousScore, scoreIds).ifEmpty { "none" })
            append(
                "\n配乐 score，前态见 previousScore。calm 宁静，tense 紧张，tender 温情。配乐全章连续。开头选合适的主题，情节明显转折才换曲，平常选 calm。不要为配乐标 none。"
            )
            append("如剑拔弩张，随后危机解除，用 \"score\":[[3,\"tense\"],[8,\"calm\"]]。")
        }
    }
}

/** Only catalogue IDs reach playback, even if a response or an imported backup contains a URL. */
internal fun trackId(raw: Any?, allowed: Set<String>): String =
    (raw as? String)?.takeIf { it == "none" || it in allowed }.orEmpty()

/** An explicit empty list means keep the current track. Null permits local detection. */
internal fun JSONObject.trackChanges(
    key: String,
    allowed: Set<String>,
    units: Map<Int, Segment>,
    marks: Map<Int, Cue>,
): Map<Int, String>? {
    val rows = optJSONArray(key) ?: return null
    if (rows.length() == 0) return emptyMap()
    val changes = mutableMapOf<Int, String>()
    for (i in 0 until rows.length()) {
        val row = rows.optJSONArray(i) ?: continue
        if (row.length() != 2) continue
        val id = row.opt(0) as? Int ?: continue
        val unit = units[id] ?: continue
        if (unit.quoted || unit.term || (marks[id]?.role ?: NARRATOR) != NARRATOR) continue
        val track = trackId(row.opt(1), allowed)
        if (track.isNotEmpty()) changes.putIfAbsent(id, track)
    }
    return changes.takeIf { it.isNotEmpty() }
}

/** Only the immediate, fully scripted predecessor is relevant, including a series volume edge. */
internal fun Library.previousScene(chapterId: Long): SceneMix {
    val chapter = chapter(chapterId) ?: return SceneMix()
    val (book, number) =
        if (chapter.no == 1) {
            val last = volumeEdge(chapter.book, -1) ?: return SceneMix()
            last.book to last.no
        } else chapter.book to chapter.no - 1
    val sql =
        """
        SELECT m.hints FROM chapters c JOIN cue_meta m ON c.id=m.ch
        WHERE c.book=? AND c.num=? AND c.total>0 AND c.marked=c.total
        AND (instr(m.hints,'"scene"')>0 OR instr(m.hints,'"score"')>0)
        ORDER BY m.num DESC
    """
    var scene = ""
    var score = ""
    readableDatabase.rawQuery(sql, arrayOf(book.toString(), number.toString())).use { rows ->
        while ((scene.isEmpty() || score.isEmpty()) && rows.moveToNext()) {
            val hints = LineHints.read(rows.getString(0))
            if (scene.isEmpty()) scene = hints.scene
            if (score.isEmpty()) score = hints.score
        }
    }
    return SceneMix(scene, score)
}
