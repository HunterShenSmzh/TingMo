package cn.tingmo.desktop

import cn.tingmo.app.SourceClient
import cn.tingmo.app.SourceEntry
import cn.tingmo.app.SourceHit
import cn.tingmo.app.SourceRule
import cn.tingmo.app.parseSourceProfiles
import cn.tingmo.app.readLimited
import java.io.PrintWriter
import kotlin.system.exitProcess
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** One request per process. Slow network pages never block the library's private SQLite pipe. */
object SourceBridge {
    @JvmStatic
    fun main(args: Array<String>) {
        val output = JSONObject()
        val writer = PrintWriter(System.out, true, Charsets.UTF_8)
        try {
            val input = System.`in`.readLimited(16 * 1024 * 1024).toString(Charsets.UTF_8)
            val request = JSONObject(input)
            val progress: ((Int, String) -> Unit)? =
                if (request.optBoolean("incremental"))
                    { index, body ->
                        writer.println(JSONObject().put("index", index).put("body", body))
                        check(!writer.checkError()) { "读取连接已关闭" }
                    }
                else null
            output.put(
                "result",
                runBlocking { withTimeout(145_000L) { execute(request, progress = progress) } },
            )
        } catch (_: TimeoutCancellationException) {
            output.put("error", "读取超时，请减少所选章节后重试。")
        } catch (error: Exception) {
            val message =
                if (error is IllegalArgumentException || error is IllegalStateException)
                    error.message?.take(200)
                else null
            output.put("error", message ?: "书源数据无效，请检查规则。")
        }
        writer.println(output)
        // OkHttp dispatcher threads may remain idle after a completed one-shot operation.
        exitProcess(0)
    }

    internal suspend fun execute(
        request: JSONObject,
        localClient: SourceClient? = null,
        progress: ((Int, String) -> Unit)? = null,
    ): JSONObject {
        val action = request.getString("action")
        if (action == "parse") {
            val result = parseSourceProfiles(request.getString("raw"))
            val accepted = JSONArray()
            for (rule in result.accepted) {
                accepted.put(JSONObject().put("origin", rule.origin).put("fields", rule.json()))
            }
            return JSONObject().put("rules", accepted).put("errors", JSONArray(result.errors))
        }
        fun rule(): SourceRule {
            val fields = request.getJSONObject("rule")
            return SourceRule(fields.keys().asSequence().associateWith { fields.getString(it) })
        }
        if (action == "address") {
            val url =
                rule().validate().search(request.getString("query"), request.optInt("page", 1))
            return JSONObject().put("url", url.toString())
        }
        val client = localClient ?: SourceClient(rule())
        return when (action) {
            "search" -> {
                val hits = client.search(request.getString("query"), request.optInt("page", 1))
                JSONObject().put("hits", JSONArray(hits.map { it.json() }))
            }
            "details" -> {
                val hit = request.getJSONObject("hit")
                val book =
                    client.details(
                        SourceHit(
                            hit.getString("url"),
                            hit.getString("title"),
                            hit.optString("author"),
                        )
                    )
                require(book.chapters.sumOf { it.title.length + it.url.length } <= 3_000_000) {
                    "目录数据过大，请换用更精简的书源。"
                }
                book.info
                    .json()
                    .put(
                        "chapters",
                        JSONArray(
                            book.chapters.map {
                                JSONObject().put("title", it.title).put("url", it.url)
                            }
                        ),
                    )
            }
            "content" -> {
                val chapters = request.getJSONArray("chapters")
                val selected = request.getJSONArray("selected")
                require(chapters.length() in 1..30000 && selected.length() in 1..100) {
                    "每次请选择 1 至 100 章。"
                }
                val urls =
                    (0 until chapters.length()).mapTo(mutableSetOf()) {
                        chapters.getJSONObject(it).getString("url")
                    }
                val indices = List(selected.length()) { selected.getInt(it) }
                require(
                    indices == indices.distinct().sorted() &&
                        indices.all { it in 0 until chapters.length() }
                ) {
                    "章节序号无效。"
                }
                var length = 0
                val bodies = JSONArray()
                for (index in indices) {
                    val entry = chapters.getJSONObject(index)
                    val body =
                        client.content(
                            SourceEntry(entry.getString("url"), entry.getString("title")),
                            urls,
                        )
                    length += body.length
                    require(length <= 2_000_000) { "正文超过 200 万字符，请分批导入。" }
                    if (progress == null) bodies.put(body) else progress(index, body)
                }
                JSONObject().put("bodies", bodies)
            }
            else -> throw IllegalArgumentException("不支持的书源操作。")
        }
    }

    private fun SourceHit.json() =
        JSONObject().put("url", url).put("title", title).put("author", author).put("intro", intro)
}
