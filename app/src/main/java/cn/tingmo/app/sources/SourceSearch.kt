package cn.tingmo.app

import androidx.compose.runtime.*
import java.text.Normalizer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class SourceChoice(val rule: SourceRule, val hit: SourceHit)

internal data class SourceGroup(val key: String, val choices: List<SourceChoice>) {
    val hit
        get() = choices.first().hit
}

internal data class SourceProgress(
    val rule: SourceRule,
    val state: String = "等待中",
    val count: Int = 0,
    val page: Int = 0,
    val more: Boolean = false,
    val error: String = "",
)

private val spaces = Regex("\\s+")

private fun String.searchText() =
    Normalizer.normalize(this, Normalizer.Form.NFKC).filterNot {
        it.isWhitespace() || it in "《》〈〉\u200B\uFEFF"
    }

private fun SourceHit.groupKey(): String {
    // Never infer identity from a title alone. Keep translations, volumes and editions separate.
    if (author.isBlank()) return url
    fun normalize(s: String) = s.trim().replace(spaces, " ").lowercase()
    return normalize(title) + '\u0000' + normalize(author)
}

internal const val SEARCH_PARALLEL = 4

/** Only the owning UI scope publishes snapshots. Old batches cannot write into a newer query. */
internal class SourceSearch(
    private val scope: CoroutineScope,
    private val fetch: suspend (SourceRule, String, Int) -> List<SourceHit> = { rule, word, page ->
        withContext(Dispatchers.IO) { SourceClient(rule).search(word, page) }
    },
) {
    private val slots = Semaphore(SEARCH_PARALLEL)
    private val tasks = mutableMapOf<String, Job>()
    private val seen = mutableSetOf<String>()
    private val positions = mutableMapOf<String, Int>()
    var matched by mutableIntStateOf(0)
        private set

    val atLimit
        get() = seen.size >= 10000

    val isCategory
        get() = section != null

    val groups = mutableStateListOf<SourceGroup>()
    val progress = mutableStateMapOf<String, SourceProgress>()
    var keyword by mutableStateOf("")
        private set

    var running by mutableIntStateOf(0)
        private set

    private var section by mutableStateOf<SourceSection?>(null)

    fun clear() {
        section = null
        stop()
        groups.clear()
        matched = 0
        positions.clear()
        seen.clear()
        progress.clear()
        keyword = ""
    }

    fun matches(hit: SourceHit): Boolean {
        val words = keyword.split(spaces).map { it.searchText() }.filter { it.isNotEmpty() }
        val title = hit.title.searchText()
        val author = hit.author.searchText()
        return words.isNotEmpty() &&
            words.all { title.contains(it, true) || author.contains(it, true) }
    }

    fun search(word: String, sources: List<SourceRule>) {
        if (word.isBlank() || sources.isEmpty()) return
        clear()
        keyword = word.trim()
        sources.distinctBy { it.origin }.forEach { load(SourceProgress(it)) }
    }

    fun explore(rule: SourceRule, item: SourceSection) {
        clear()
        section = item
        keyword = item.name + " · " + rule.name
        load(SourceProgress(rule))
    }

    fun stop() {
        for ((host, job) in tasks.toMap()) {
            tasks.remove(host)
            job.cancel()
            progress[host]?.let { progress[host] = it.copy(state = "已停止") }
        }
        running = 0
    }

    fun keepResponding(): Set<String> {
        if (running > 0 || progress.values.none { it.count > 0 }) return emptySet()
        progress.values.filter { it.count == 0 }.forEach { progress.remove(it.rule.origin) }
        return progress.keys.toSet()
    }

    fun retry(host: String) {
        val p = progress[host] ?: return
        if (p.error.isNotEmpty() || p.state == "已停止" || p.more) load(p)
    }

    private fun load(previous: SourceProgress) {
        val rule = previous.rule
        val host = rule.origin
        if (host in tasks) return
        val page = previous.page + 1
        val word = keyword
        val category = section
        val waiting = previous.copy(state = "等待中", error = "")
        progress[host] = waiting
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    slots.withPermit {
                        ensureActive()
                        progress[host] = waiting.copy(state = "搜索中")
                        val hits =
                            if (category == null) fetch(rule, word, page)
                            else
                                withContext(Dispatchers.IO) {
                                    SourceClient(rule).explore(category, page)
                                }
                        ensureActive()
                        var added = 0
                        for (hit in hits) {
                            if (seen.size >= 10000) break
                            if (!seen.add(hit.resultKey(host))) continue
                            val key = hit.groupKey()
                            val choice = SourceChoice(rule, hit)
                            val i = positions[key]
                            if (i == null) {
                                if (category == null && matches(hit)) matched++
                                positions[key] = groups.size
                                groups.add(SourceGroup(key, listOf(choice)))
                            } else {
                                val group = groups[i]
                                groups[i] = group.copy(choices = group.choices + choice)
                            }
                            added++
                        }
                        val count = previous.count + added
                        progress[host] =
                            SourceProgress(
                                rule,
                                if (count == 0) "无结果" else "已返回",
                                count,
                                page,
                                seen.size < 10000 &&
                                    added > 0 &&
                                    page < 1000 &&
                                    (if (category != null) "{{page}}" in category.path
                                    else rule.paged),
                            )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    progress[host] =
                        previous.copy(
                            state = "失败",
                            error = e.sourceMessage(),
                        )
                } finally {
                    if (tasks[host] === coroutineContext.job) {
                        tasks.remove(host)
                        running = tasks.size
                    }
                }
            }
        tasks[host] = job
        running = tasks.size
        job.start()
    }
}
