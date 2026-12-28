package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction

/** Empty targets leave the corresponding part in the original language. */
data class ListeningLanguage(val narrator: String = "", val dialogue: String = "") {
    init {
        require(listOf(narrator, dialogue).all { it.isEmpty() || it in languages })
    }

    val enabled
        get() = narrator.isNotEmpty() || dialogue.isNotEmpty()

    val split
        get() = dialogue != narrator

    fun target(role: String) = if (role == NARRATOR) narrator else dialogue

    val title
        get() =
            when {
                !enabled -> "原文"
                !split -> "全文" + narrator.zh()
                else ->
                    "旁白" + narrator.zh().ifEmpty { "原文" } + " · 对白" + dialogue.zh().ifEmpty { "原文" }
            }

    fun encode() = if (enabled) "$narrator|$dialogue" else ""

    companion object {
        fun read(s: String): ListeningLanguage {
            if (s.isEmpty()) return ListeningLanguage()
            require('|' in s)
            return ListeningLanguage(s.substringBefore('|'), s.substringAfter('|'))
        }
    }
}

data class Dub(val target: String, val words: String, val fingerprint: String)

val Cue.transcript
    get() = speech.ifBlank { dub?.words ?: text }
internal val Chapter.languageConflict
    get() = ready > 0 && recordedLanguage != listeningLanguage

internal fun Cue.spokenLanguage(mode: ListeningLanguage): String =
    if (speech.isNotBlank()) lang else mode.target(role).ifBlank { lang }

// Plain solo scripts bypass the director. For those new rows only, use script
// clues instead of labelling Japanese, Korean and Latin text as Chinese.
internal fun Segment.soloCue(): Cue {
    val language = when {
        text.any { it in '\u3041'..'\u309f' || it in '\u30a1'..'\u30fa' } -> "Japanese"
        text.any { it in '\uac00'..'\ud7a3' } -> "Korean"
        text.any { it in '\u3400'..'\u9fff' } -> "Chinese"
        text.any { it in '\u0400'..'\u04ff' } -> "Russian"
        text.any { it in 'A'..'Z' || it in 'a'..'z' } -> "English"
        else -> "Chinese"
    }
    return Cue(id, text, start = start, lang = language)
}

internal fun ListeningLanguage.notice(cfg: Options) =
    "$title · 手工稿优先\n待译句与相邻原文发给 ${cfg.llmTarget}，翻译另计。"

internal fun Options.checkLanguage(mode: ListeningLanguage) {
    if (mode.enabled) checkSpokenLanguages(listOf(mode.dialogue, mode.narrator), explicit = true)
}

/** Check the language actually read, including untranslated roles and manual overrides. */
internal fun Options.checkSpokenLanguages(spoken: Collection<String>, explicit: Boolean = false) {
    if (!usesHub) return
    val model = hub.model
    val choices =
        if (model.id == "index_tts2_5") listOf("auto", "zh", "en", "ja", "es", "ar")
        else model.languages
    if (choices.isEmpty()) return
    val extra = model.options(hub.extra)
    val override = extra.optString(if (model.id == "index_tts2_5") "lang" else "language")
    val fallback = if (!explicit && choices.any { it.equals("auto", true) }) "auto" else ""
    for (lang in spoken.filter { it.isNotEmpty() }.distinct()) {
        val code = HubRequests.languageCode(lang, choices, fallback)
        check(code.isNotBlank()) { "${model.label} 的语言选项不含${lang.zh()}，请设置翻译语种或切换模型" }
        check(override.isBlank() || override.equals("auto", true) || code.equals(override, true)) {
            "请先移除 ${model.label} 合成参数中固定的语言"
        }
    }
}

internal val languageTables = listOf("dub_books", "dub_chapters", "dub_lines")

internal fun createLanguageTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS dub_books(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE, mode TEXT NOT NULL)"
    )
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS dub_chapters(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE, mode TEXT NOT NULL)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS dub_lines(ch INTEGER, num INTEGER, target TEXT NOT NULL, words TEXT NOT NULL,
        fingerprint TEXT NOT NULL, PRIMARY KEY(ch,num),FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
}

internal fun Library.setListeningLanguage(book: Long, language: ListeningLanguage) {
    writableDatabase.transaction {
        rawQuery(
                "SELECT 1 FROM chapters WHERE book=? AND queue!=0 LIMIT 1",
                arrayOf(book.toString()),
            )
            .use {
                check(!it.moveToFirst()) { "请先暂停本书的制作任务" }
            }
        execSQL(
            "INSERT OR REPLACE INTO dub_books(book,mode) VALUES(?,?)",
            arrayOf<Any>(book, language.encode()),
        )
    }
    changed()
}

internal fun Library.startLanguage(ch: Chapter) {
    val language = ch.listeningLanguage
    check(!ch.languageConflict) { "本章已有${ch.recordedLanguage.title}音频，请沿用原设置或先在台本页清除本章音频" }
    if (ch.recordedLanguage == language) return
    writableDatabase.transaction {
        execSQL(
            "INSERT OR REPLACE INTO dub_chapters(ch,mode) VALUES(?,?)",
            arrayOf<Any>(ch.id, language.encode()),
        )
        // Only discard automatic drafts whose target no longer applies. Manual speech lives on
        // lines.
        execSQL(
            """DELETE FROM dub_lines WHERE ch=? AND target!=(SELECT CASE WHEN role=? THEN ? ELSE ? END
            FROM lines WHERE lines.ch=dub_lines.ch AND lines.num=dub_lines.num)""",
            arrayOf<Any>(ch.id, NARRATOR, language.narrator, language.dialogue),
        )
    }
    changed()
}

internal fun Library.saveDubs(ch: Long, batch: Map<Int, Dub>) {
    writableDatabase.transaction {
        for ((id, dub) in batch) execSQL(
            "INSERT OR REPLACE INTO dub_lines(ch,num,target,words,fingerprint) VALUES(?,?,?,?,?)",
            arrayOf<Any>(ch, id, dub.target, dub.words, dub.fingerprint),
        )
    }
    changed()
}
