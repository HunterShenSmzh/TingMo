package cn.tingmo.app

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val FISH_DESIGN_MODEL = "voice-design-1"
internal const val FISH_CLONE_BYTES = 32 * 1024 * 1024
private const val DESIGN_PENDING = "fish-design-pending-v1"
internal val fishRanks = listOf("主角", "主角和配角", "全部具名角色")
internal fun fishLanguage(lang: String) =
    listOf("zh", "en", "ja", "ko", "fr", "de", "es", "ru").getOrNull(languages.indexOf(lang)) ?: "zh"

internal fun FishSettings.shouldDesign(a: Actor) =
    design && a.rank in 1..designRank && a.name.isNotBlank() &&
        !a.name.startsWith("未具名·") && a.name != "第一人称说话人" && a.fishVoice() == null

internal fun FishSettings.designCharge(): Charge {
    val rate = rateValue(exchange)
    return Charge(
        Meter(ServiceKind.TTS, "Fish Audio", FISH_DESIGN_MODEL, "次"), 1,
        designUsd * (rate ?: 0.0),
        origin = if (designUsd != 0.0 && rate == null) UsageOrigin.UNPRICED else UsageOrigin.LOCAL,
    )
}

internal fun FishSettings.designCost(n: Int): String =
    java.math.BigDecimal.valueOf(designUsd).multiply(n.toBigDecimal()).stripTrailingZeros().toPlainString() + " 美元" +
        (rateValue(exchange)?.let { "（约 " + (n * it * designUsd).yuan() + "）" } ?: "")

private fun Options.checkFishDesignBudget() {
    check((allowance?.cap ?: 0.0) == 0.0 || !fish.designCharge().incomplete) {
        "使用人民币预算时，请先在 Fish Audio 设置中填写美元折算汇率"
    }
}

internal fun Options.checkFishText(vararg values: String) {
    require(secrets.none { key -> key.length >= 6 && values.any { key in it } }) {
        "请勿在音色名称、描述或试听文本中填写密钥"
    }
}

// A successful design is billable even if the separate private-model upload fails.
internal suspend fun Cloud.fishSamples(
    db: Library, book: Long, cfg: Options, brief: String, sample: String, language: String, count: Int,
    pending: AtomicFile? = null,
): List<VoiceSample> {
    cfg.checkFishText(brief, sample)
    cfg.checkFishDesignBudget()
    cfg.fish.validate()
    require(cfg.fish.key.isNotBlank()) { "请填写 Fish Audio API Key" }
    validateFishDesign(brief, sample, count)
    currentCoroutineContext()[ProductionNetwork]?.awaitReady()
    currentCoroutineContext().ensureActive()
    val cost = cfg.fish.designCharge()
    val budget = cfg.allowance
    val hold = budget?.reserve(cost.high)
    try {
        pending?.saveDraft { writeUTF(DESIGN_PENDING) }
    } catch (e: Exception) {
        if (hold != null) budget.settle(hold, 0.0)
        throw e
    }
    val result = try {
        fish.design(cfg.fish.key, brief, sample, language, count, cfg.ttsTimeoutSeconds)
    } catch (e: Exception) {
        if (e.notSubmitted()) {
            pending?.delete()
            if (hold != null) budget.settle(hold, 0.0)
        }
        throw e
    }
    pending?.let { FishDraft(result).write(it) }
    db.spend(book, cost)
    return result
}

private fun AtomicFile.saveDraft(write: DataOutputStream.() -> Unit) {
    val stream = startWrite()
    try {
        DataOutputStream(stream).apply { write(); flush() }
        finishWrite(stream)
    } catch (e: Exception) {
        failWrite(stream)
        throw e
    }
}

// Keep the paid WAV until the chosen voice has been bound. A lost POST is reconciled
// against the owner's library by receipt, never by a role name alone.
internal class FishDraft(
    private val clips: List<VoiceSample>,
    val receipt: String = "听墨 · " + UUID.randomUUID().toString(),
    private var submitted: Boolean = false,
    private var modelId: String = "",
) {
    constructor(wav: ByteArray) : this(listOf(VoiceSample(wav, "wav", 0)))
    val pending get() = submitted

    fun write(file: AtomicFile) {
        // Only automated design candidates are persisted. User recordings stay in memory.
        val sample = clips.single()
        require(sample.ext == "wav")
        file.saveDraft {
            writeUTF("fish-draft-v2")
            writeUTF(sample.signature)
            writeUTF(receipt)
            writeBoolean(submitted)
            writeUTF(modelId)
            write(sample.bytes)
        }
    }

    companion object {
        fun read(file: AtomicFile): FishDraft? {
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
            return DataInputStream(file.openRead()).use {
                val header = it.readUTF()
                check(header != DESIGN_PENDING) {
                    "上次 Fish Audio 设计结果待核对。为避免重复扣费，请手动选声，或关闭自动设计后继续匹配公用音色"
                }
                val current = header == "fish-draft-v2"
                val signature = if (current) it.readUTF() else ""
                val receipt = if (current) it.readUTF() else header
                val submitted = it.readBoolean()
                val modelId = it.readUTF()
                val sample = VoiceSample(it.readLimited(10_000_000), "wav", 0, signature)
                FishDraft(listOf(sample), receipt, submitted, modelId)
            }
        }
    }

    suspend fun save(api: FishApi, cfg: Options, name: String, persist: () -> Unit = {}): CustomVoice {
        cfg.checkFishText(name)
        if (modelId.isEmpty()) {
            if (submitted) {
                modelId = api.recoverPrivate(cfg.fish.key, receipt)
                    ?: error("「$name」上次保存结果待确认，请到 Fish Audio 的「我的音色」核对，避免重复创建")
            } else {
                currentCoroutineContext().ensureActive()
                submitted = true
                persist()
                try {
                    modelId = api.createPrivate(cfg.fish.key, name, clips, receipt, cfg.ttsTimeoutSeconds)
                } catch (e: Exception) {
                    if (e.notSubmitted()) {
                        submitted = false
                        persist()
                    }
                    throw e
                }
            }
            persist()
        }
        return api.readyPrivate(cfg.fish.key, modelId)
    }
}

internal fun Library.bindFishVoices(book: Long, voices: Map<String, CustomVoice>) = write {
    // Re-read after network I/O so a concurrent hand selection, or another engine,
    // cannot be overwritten by the stale actor that was used for the description.
    val updates = cast(book).mapNotNull { actor ->
        val voice = voices[actor.name] ?: return@mapNotNull null
        if (actor.fishVoice() != null) return@mapNotNull null
        actor.withHubBinding(fishScope, voice.encode())
    }
    if (updates.isNotEmpty()) actors(book, updates)
}

internal class FishCasting {
    private var created = 0
    private var verifiedKey: String? = null
    companion object {
        private val creation = Mutex()
    }

    suspend fun assign(
        db: Library, api: Cloud, ch: Chapter, lines: List<Cue>, needed: Set<String>, cfg: Options,
        report: (String) -> Unit,
    ) = creation.withLock {
        val settings = cfg.fish
        val cast = db.cast(ch.book)
        val missing = cast.filter { it.name in needed && settings.shouldDesign(it) }.sortedWith(voiceOrder)
        if (missing.isEmpty()) return@withLock
        val identity = db.query("SELECT identity FROM books WHERE id=?", ch.book) { getString(0) }.single()
        val account = settings.key.digest()
        fun fileFor(owner: String, role: String): AtomicFile {
            val key = listOf(account, owner, role).joinToString("|").digest()
            return AtomicFile(File(db.fishDrafts, key))
        }
        // A different volume may be first in the queue after a restart. Reuse its unfinished
        // draft only for the same unambiguous series character, respecting local overrides.
        val pending = mutableMapOf<String, AtomicFile>()
        val files = db.fishDrafts.list().orEmpty().mapTo(hashSetOf()) { it.removeSuffix(".bak") }
        val sid = db.seriesId(ch.book)
        val people = if (sid != null && files.isNotEmpty()) db.seriesPeople(sid) else emptyList()
        val local = db.localVoices(ch.book)
        if (people.isNotEmpty()) {
            val volumes = db.query(
                "SELECT b.id,b.identity FROM books b JOIN series_books v ON b.id=v.book WHERE v.sid=?", sid!!
            ) { getLong(0) to getString(1) }
            for ((book, owner) in volumes) {
                val exceptions = db.localVoices(book)
                for (actor in db.cast(book)) {
                    if (actor.name in exceptions || actor.fishVoice() != null) continue
                    val file = fileFor(owner, actor.name)
                    if (file.baseFile.name !in files) continue
                    val name = people.match(actor)?.actor?.name ?: continue
                    check(pending.put(name, file) == null) { "「$name」存在多份 Fish Audio 样音，请先核对并指定音色" }
                }
            }
        }
        val candidates = missing.map { a ->
            val person = if (a.name in local) null else people.match(a)
            a to (person?.let { pending[it.actor.name] } ?: fileFor(identity, a.name))
        }
        for ((actor, file) in candidates) {
            val draft = FishDraft.read(file) ?: continue
            report("继续保存 Fish Audio 音色 · " + actor.name)
            bind(db, ch.book, api.fish, cfg, actor.name, draft, file)
        }
        val active = db.cast(ch.book).filter { it.fishVoice() == null }.map { it.name }.toSet()
        val planned = candidates.filter { it.first.name in active }
            .take((settings.designLimit - created).coerceAtLeast(0))
        if (planned.isNotEmpty()) {
            cfg.checkFishDesignBudget()
            // Settings can come from a backup, or the key may have changed since
            // the last connection. Check write access before buying a candidate.
            val key = settings.key.digest()
            if (verifiedKey != key) {
                api.fish.connect(settings)
                verifiedKey = key
            }
        }
        for (batch in planned.chunked(VoiceDirector.BATCH)) {
            val contexts = batch.map { VoiceDirector.context(it.first, lines) }
            val needs = contexts.filter { it.actor.brief.isBlank() }
            val briefs = if (needs.isEmpty() || !cfg.llmReady) emptyMap() else {
                report(cfg.llmName + " 拟写音色 · " + needs.size + " 人")
                try {
                    api.describe(needs, cast, cfg) { db.spend(ch.book, it) }
                } catch (_: MarkError) {
                    report("改用角色资料补全声音描述")
                    emptyMap()
                }
            }
            for ((index, ctx) in contexts.withIndex()) {
                currentCoroutineContext().ensureActive()
                val a = ctx.actor
                if (db.cast(ch.book).none { it.name == a.name && it.fishVoice() == null }) continue
                val brief = a.brief.ifBlank { briefs[a.name] ?: a.designPrompt() }
                cfg.checkFishText(a.name, brief)
                report("Fish Audio 设计 · " + a.name + "（" + (created + 1) + "/" + settings.designLimit + "）")
                val file = batch[index].second
                api.fishSamples(db, ch.book, cfg, brief, ctx.sample(), fishLanguage(ctx.language), 1, file)
                created++
                val draft = checkNotNull(FishDraft.read(file)) { "未能保存 Fish Audio 样音" }
                report("保存私有音色 · " + a.name)
                bind(db, ch.book, api.fish, cfg, a.name, draft, file)
            }
        }
    }

    private suspend fun bind(
        db: Library, book: Long, api: FishApi, cfg: Options, name: String, draft: FishDraft, file: AtomicFile,
    ) {
        val voice = draft.save(api, cfg, name) { draft.write(file) }
        db.bindFishVoices(book, mapOf(name to voice))
        file.delete()
    }
}
