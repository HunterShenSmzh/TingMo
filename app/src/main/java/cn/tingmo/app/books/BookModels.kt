package cn.tingmo.app

data class Book(
    val id: Long,
    val name: String,
    val author: String,
    val format: String,
    val count: Int,
    val chars: Int,
    val ready: Int,
    val chapter: Long,
    val line: Int,
    val offset: Long,
    val last: String,
    val used: Long,
    val reading: Long = 0,
    val anchor: Int = 0,
    val readingTitle: String = "",
    val opened: Long = 0,
)

// A read updates opened, but only audio playback updates used on a book with a saved cue.
internal fun List<Book>.lastListened(): Book? =
    filter { it.chapter > 0 }.maxByOrNull { it.used }

data class Passage(
    val chapter: Long,
    val title: String,
    val offset: Int,
    val quote: String,
    val note: String = "",
    val id: Long = 0,
)

data class Chapter(
    val id: Long,
    val book: Long,
    val no: Int,
    val title: String,
    val chars: Int,
    val total: Int,
    val marked: Int,
    val ready: Int,
    val duration: Long,
    val queue: Int,
    val error: String,
    val usesHub: Boolean = false,
    val hubModel: String = if (usesHub) BREEZE_MODEL else "",
    val listeningLanguage: ListeningLanguage = ListeningLanguage(),
    val recordedLanguage: ListeningLanguage = ListeningLanguage(),
    val extraReason: String = "",
) {
    val makingAudio
        get() = queue == 2 || queue == REVIEWED_AUDIO || queue == DIRECT_TEXT

    val scripted
        get() = total > 0 && marked == total

    val done
        get() = ready == total && total > 0

    val audioState
        get() =
            when {
                chars == 0 -> "仅阅读"
                queue > 0 -> "排队中"
                done -> "可播放"
                error.isNotBlank() -> if (ready > 0) "已暂停 $ready/$total" else "已暂停"
                ready > 0 -> "已配音 $ready/$total"
                marked == 0 -> "待生成台本"
                marked < total -> "台本 $marked/$total"
                else -> "待配音"
            }

    fun displayStatus(work: Progress?, inPlayer: Boolean = false): String =
        when {
            work?.ch == id && queue > 0 ->
                when {
                    marked < total || total == 0 -> "生成台本中"
                    queue == 1 -> "生成译稿中"
                    else -> "配音中 $ready/$total"
                }
            inPlayer && marked == 0 && queue == 0 && error.isBlank() && chars > 0 -> "未配音"
            done -> "可播放 · ${duration.clock()}"
            chars > 0 && marked == 0 && error.isBlank() && queue == 0 -> "$chars 字 · $audioState"
            else -> audioState
        }
}

fun Long.clock(): String {
    val s = (coerceAtLeast(0) / 1000)
    fun two(n: Long) = n.toString().padStart(2, '0')
    return (if (s >= 3600) "${s/3600}:" else "") + two(s / 60 % 60) + ":" + two(s % 60)
}

data class Bill(
    val hit: Long = 0,
    val miss: Long = 0,
    val out: Long = 0,
    val chars: Long = 0,
    val low: Double = 0.0,
    val high: Double = 0.0,
    val bytes: Long = 0,
    val incomplete: Boolean = false,
) {
    val range
        get() =
            when {
                !incomplete -> priceRange(low, high)
                high > 0 -> priceRange(low, high) + "（部分）"
                else -> "待核对"
            }
}
