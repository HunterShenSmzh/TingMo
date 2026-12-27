package cn.tingmo.app

/** Reasons to review, not automatic edits. Each flag is reproducible from the current script. */
object CueReview {
    fun reasons(lines: List<Cue>, cast: List<Actor> = emptyList()): Map<Int, String> {
        val flags = mutableMapOf<Int, String>()
        val people = cast.associateBy { it.name }
        var start = 0
        while (start < lines.size) {
            val first = lines[start]
            var end = start + 1
            while (end < lines.size && lines[end].role == first.role) end++
            if (first.role != NARRATOR && end - start >= 3) {
                val count =
                    (start until end).count {
                        lines[it].text.firstOrNull() in setOf('“', '「', '『', '‘', '"', '＂')
                    }
                if (count >= 3) for (i in start until end) flags[lines[i].id] = "连续多句同一人，核对是否有对答"
            }
            start = end
        }
        for ((i, line) in lines.withIndex()) {
            val actor = people[line.role]
            when {
                line.role.startsWith("未具名·") && line.role == line.hints.checkSpeaker ->
                    flags[line.id] = "身份不确定，请核对说话人"
                line.role == line.hints.checkSpeaker && line.role.isNotBlank() ->
                    flags[line.id] = "自动补建角色，请核对说话人"
                line.role != NARRATOR &&
                    actor != null &&
                    SpeakerReview.addresses(line.text, actor) ->
                    flags[line.id] = "台词里似乎在称呼说话人自己，核对是谁在说"
                line.role != NARRATOR &&
                    lines.getOrNull(i + 1)?.role == line.role &&
                    SpeakerReview.promptedQuestion(lines.getOrNull(i - 1), line) ->
                    flags[line.id] = "提问和下一句标为同一人，核对是否为自问自答"
                line.role.startsWith("未具名·") -> flags[line.id] = "仅有代词，核对人物身份"
                line.duration >= 3500 &&
                    line.text.count { it.isLetterOrDigit() } <= 3 &&
                    line.pause == 0 -> flags[line.id] = "短句时长偏长，建议试听停顿"
                line.hints.readings.isNotEmpty() && line.speech.isEmpty() ->
                    flags.putIfAbsent(line.id, "核对特殊读音")
            }
        }
        return flags
    }
}
