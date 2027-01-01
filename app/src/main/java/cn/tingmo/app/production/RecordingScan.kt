package cn.tingmo.app

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class TakeIssue(
    val chapter: Chapter,
    val line: Int,
    val role: String,
    val text: String,
    val clip: String,
    val stamp: String,
    val evidence: List<AudioEvidence>,
) {
    val key get() = "${chapter.book}.${chapter.id}.$line"
}

internal data class ScanProgress(
    val processed: Int,
    val total: Int,
    val chapter: Int,
    val volume: Int,
)

internal data class RecordingReport(
    val issues: List<TakeIssue>,
    val inspected: Int,
    val unreadable: Int,
    val skipped: Int,
    val reused: Int,
)

// Cache numerical features per chapter, never audio or text. Replacement takes get new keys.
// A discarded or unreadable cache costs a rescan, never a change to the library.
private class TakeCache(root: File, chapter: Long) {
    private val file = AtomicFile(File(root, "$chapter.json"))
    private val old = try {
        if (file.baseFile.length() in 1L..4_194_304L) JSONObject(String(file.readFully(), Charsets.UTF_8))
        else JSONObject()
    } catch (_: Exception) { JSONObject() }
    private val fresh = JSONObject()
    private var changed = false

    fun find(key: String): TakeStats? {
        val a = fresh.optJSONArray(key) ?: old.optJSONArray(key) ?: return null
        return try {
            TakeStats(a.getInt(0), a.getInt(1), a.getInt(2), a.getInt(3), a.getInt(4),
                a.getInt(5), a.getDouble(6), a.getBoolean(7), a.getInt(8), a.getInt(9))
                .also { fresh.put(key, a) }
        } catch (_: Exception) { null }
    }

    fun add(key: String, s: TakeStats) {
        fresh.put(key, JSONArray().put(s.duration).put(s.head).put(s.tail).put(s.gapStart).put(s.gap)
            .put(s.voiced).put(s.level).put(s.abrupt).put(s.stepAt).put(s.stepDb))
        changed = true
    }

    fun save() {
        if (!changed && old.length() == fresh.length()) return
        runCatching {
            val out = file.startWrite()
            try {
                out.write(fresh.toString().toByteArray())
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }
}

private val scanLock = Mutex()
private data class ScanLine(val clip: String, val key: String, val measured: MeasuredLine?)

private fun Library.mutedRows(chapter: Long): Set<Int> =
    query("""SELECT l.num FROM lines l
        LEFT JOIN render_keys k ON k.ch=l.ch AND k.num=l.num AND k.clip=l.clip
        LEFT JOIN mp3_parts p ON p.part=l.clip
        WHERE l.ch=? AND (l.clip=? OR k.stamp=? OR p.original=?)""",
        chapter, SILENT_CLIP, SILENT_CLIP, SILENT_CLIP) { getInt(0) }.toSet()

private fun Recording.identity(clip: String) =
    "$clip/${if (packed) file.name else file.extension}/$start/$size/${file.lastModified()}"

private fun TakeIssue.isCurrent(cue: Cue, source: Recording): Boolean =
    cue.id == line && clip == cue.clip && stamp == cue.auditStamp(source.identity(clip))

private fun Cue.auditStamp(key: String) =
    "audit1/$key/$role/$mood/$lang/$transcript/$pause/$hints".digest()

/** The context preview is independent of the listener's queue and resume position. */
internal fun Library.auditContext(issue: TakeIssue): List<Recording> {
    val lines = lines(issue.chapter.id)
    val index = lines.indexOfFirst { it.id == issue.line }
    val cue = lines.getOrNull(index) ?: error("台词已变化，请重新检测")
    val source = recording(issue.clip)
    check(issue.isCurrent(cue, source) && source.size > 0 && source.size == cue.size) {
        "录音已变化或不完整，请重新检测"
    }
    return (index - 1..index + 1).mapNotNull { i ->
        val part = lines.getOrNull(i) ?: return@mapNotNull null
        if (i == index) source
        else if (part.clip.isBlank() || part.clip == SILENT_CLIP) null
        else recording(part.clip).takeIf { it.size > 0 && it.size == part.size }
    }
}

/** One decoder at a time, processing one book at a time. Compute baselines across chapter boundaries. */
internal suspend fun Library.scanRecordings(
    books: List<Long>,
    only: Long = 0,
    beforeTake: suspend () -> Unit = {},
    progress: (ScanProgress) -> Unit = {},
): RecordingReport = scanLock.withLock {
    val context = currentCoroutineContext()
    val root = File(sampleContext.cacheDir, "recording-check-v1").also { it.mkdirs() }
    val volumes = books.distinct().map { book ->
        chapters(book).filter { it.ready > 0 && (only == 0L || it.id == only) }
    }
    val total = volumes.sumOf { chapters -> chapters.sumOf { it.ready } }
    val issues = mutableListOf<TakeIssue>()
    var inspected = 0
    var skipped = 0
    var unreadable = 0
    var reused = 0
    var processed = 0
    for ((volume, chapters) in volumes.withIndex()) {
        val takes = mutableMapOf<ScriptPlace, ScanLine>()
        for (ch in chapters) {
            context.ensureActive()
            val cache = TakeCache(root, ch.id)
            val muted = mutedRows(ch.id)
            for (cue in lines(ch.id)) {
                context.ensureActive()
                if (cue.clip.isBlank()) continue
                beforeTake()
                if (processed % 8 == 0) progress(ScanProgress(processed, total, ch.no, volume + 1))
                processed++
                val units = cue.transcript.spokenText().text.count { it.isLetterOrDigit() }
                if (cue.id in muted || units == 0) {
                    skipped++
                    continue
                }
                val source = recording(cue.clip)
                if (source.size <= 0 || source.size > cue.size) {
                    unreadable++
                    continue
                }
                val key = source.identity(cue.clip)
                val place = ScriptPlace(ch.id, cue.id)
                if (source.size < cue.size) {
                    takes[place] = ScanLine(cue.clip, key, null)
                    inspected++
                    continue
                }
                val stats = cache.find(key)?.also { reused++ } ?: try {
                    val meter = TakeMeter()
                    ArchiveAudio.inspect(source) {
                        context.ensureActive()
                        meter.accept(it)
                    }
                    check(source.identity(cue.clip) == key && recording(cue.clip).size == cue.size)
                    meter.finish().also { cache.add(key, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    unreadable++
                    continue
                }
                val voice = VoiceGroup(cue.role, cue.spokenLanguage(ch.recordedLanguage))
                takes[place] = ScanLine(cue.clip, key, MeasuredLine(voice, units, stats, cue.hints.rate))
                inspected++
            }
            cache.save()
            progress(ScanProgress(processed, total, ch.no, volume + 1))
        }
        beforeTake()
        val references = referenceVoices(takes.values.mapNotNull { it.measured })
        for (ch in chapters) {
            context.ensureActive()
            beforeTake()
            val lines = lines(ch.id)
            for ((i, cue) in lines.withIndex()) {
                val entry = takes[ScriptPlace(ch.id, cue.id)] ?: continue
                check(entry.clip == cue.clip) { "录音已变化，请重新检测" }
                val m = entry.measured
                val evidence = if (m == null)
                    listOf(AudioEvidence(AudioConcern.END, "文件短于保存时的大小，请核对录音"))
                else recordingConcerns(cue, lines.getOrNull(i + 1), m, references[m.group])
                if (evidence.isNotEmpty()) issues += TakeIssue(ch, cue.id, cue.role, cue.transcript.take(150),
                    cue.clip, cue.auditStamp(entry.key), evidence)
            }
        }
    }
    RecordingReport(issues, inspected, unreadable, skipped, reused)
}
