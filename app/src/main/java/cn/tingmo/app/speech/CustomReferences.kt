package cn.tingmo.app

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Generated references are private to a single destination. Only opaque IDs go into role rows. */
class CustomReferences internal constructor(internal val context: Context) {
    private val folder = File(context.noBackupFilesDir, "custom-references")
    private val solo = context.getSharedPreferences("custom-reference-solo", 0)
    private fun file(scope: String, ref: String): File {
        require(customScopePattern.matches(scope) && ref.matches(Regex("[a-f0-9]{64}"))) {
            "请先为这个角色生成参考音"
        }
        return File(File(folder, scope.substringAfter(':')), "$ref.wav")
    }

    internal val shelf = VoiceShelf(context)
    internal fun available(scope: String, ref: String) =
        ref.isNotEmpty() && (shelf.selected(scope, ref) || runCatching { read(scope, ref) }.isSuccess)

    private fun id(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal fun read(scope: String, ref: String): ByteArray {
        val source = file(scope, ref)
        require(source.length() in 96044L..960044L) { "角色样音缺失，请先补配样音" }
        return source.readBytes().also {
            check(id(it) == ref) { "样音损坏，请重新生成" }
        }
    }

    internal fun save(scope: String, voice: CustomVoice, sample: GeneratedSample): CustomVoice {
        val bytes = sample.pcm.wav()
        val ref = id(bytes)
        val target = file(scope, ref)
        target.parentFile!!.mkdirs()
        val dest = AtomicFile(target)
        val out = dest.startWrite()
        try {
            out.write(bytes)
            dest.finishWrite(out)
        } catch (e: Exception) {
            dest.failWrite(out)
            throw e
        }
        shelf.remember(ShelfVoice("本机角色", ref, "角色样音 · " + ref.take(6), sample.text, scope))
        return voice.copy(ref = ref, transcript = sample.text, sourceId = sample.sourceId)
    }

    internal fun narrator(key: String): CustomVoice? =
        solo.getString(key, null)?.let(CustomVoice::decode)

    internal fun remember(key: String, v: CustomVoice) {
        check(solo.edit().putString(key, v.encode()).commit()) { "保存旁白样音失败" }
    }
}

internal suspend fun CustomReferences.make(
    api: Cloud, cfg: Options, actor: Actor, language: String, voice: CustomVoice,
    others: Collection<CustomVoice>, report: (String) -> Unit,
): CustomVoice {
    val used = others.mapTo(hashSetOf()) { it.sourceId }
    val refs = others.mapTo(hashSetOf()) { it.ref }
    val sources = cfg.referenceSources
    check(sources.isNotEmpty()) { "朗读模型需要参考音，请指定角色样音来源" }
    var last: Exception? = null
    for (source in sources) {
        currentCoroutineContext().ensureActive()
        report("${source.label} 制作样音 · ${actor.name}")
        try {
            val sample = api.externalSample(cfg, source, actor, language, used, context)
            currentCoroutineContext().ensureActive()
            val result = save(cfg.voiceScope, voice, sample)
            check(result.ref !in refs) { "返回了重复样音" }
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            last = e
        }
    }
    throw IllegalStateException("「${actor.name}」没有可用的独立样音，请核对样音模型、音色 ID 和备用来源", last)
}

private fun Library.customSoloKey(book: Long, cfg: Options) =
    (cfg.voiceScope + "|" + cfg.singleVoice + "|" + (seriesId(book)?.let { "series:$it" }
        ?: "book:$book")).digest()

internal fun Library.savedCustomSolo(book: Long, cfg: Options): CustomVoice? {
    val store = cfg.sampleStore ?: CustomReferences(sampleContext)
    cfg.shelfNarrator(store.shelf)?.let { return it }
    return store.narrator(customSoloKey(book, cfg))?.takeIf { store.available(cfg.voiceScope, it.ref) }
}

internal suspend fun Library.customSoloSample(
    api: Cloud, ch: Chapter, cfg: Options, language: String, report: (String) -> Unit,
): String {
    val store = cfg.sampleStore ?: CustomReferences(sampleContext)
    savedCustomSolo(ch.book, cfg)?.let { return it.encode() }
    val made = if (cfg.autoFishSolo) store.shelf.fishSample(this, api, cfg, ch.book, Actor(NARRATOR), language, report)
        else store.make(api, cfg, Actor(NARRATOR), language, cfg.tts.solo(), emptyList(), report)
    store.remember(customSoloKey(ch.book, cfg), made)
    return made.encode()
}
