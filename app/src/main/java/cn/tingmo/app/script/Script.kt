package cn.tingmo.app

import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

const val NARRATOR = "旁白"
const val MODEL = "moss-tts-2.0-pro-preview"
const val FLASH = "deepseek-flash"
val moods = listOf("平静", "喜悦", "愤怒", "悲伤", "恐惧", "惊讶", "低语", "紧张", "温柔", "疑问")
val languages =
    listOf("Chinese", "English", "Japanese", "Korean", "French", "German", "Spanish", "Russian")
val ages = listOf("unknown", "child", "juvenile", "adult", "middle", "elder")
val genders = listOf("neutral", "male", "female")
val localized =
    (ages zip listOf("年龄不限", "儿童", "少年", "青年", "中年", "老年")).toMap() +
        (genders zip listOf("中性", "男", "女")).toMap() +
        (languages zip listOf("中文", "英语", "日语", "韩语", "法语", "德语", "西班牙语", "俄语")).toMap()

fun String.zh() = localized[this] ?: this

fun String.digest() =
    MessageDigest.getInstance("SHA-256").digest(toByteArray()).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

fun Double.yuan() =
    when {
        this > 0 && this < .00000001 -> "<¥0.00000001"
        this > 0 && this < .0001 -> "¥" + String.format(Locale.ROOT, "%.8f", this).trimEnd('0')
        else -> "¥" + String.format(Locale.ROOT, "%.4f", this)
    }

fun JSONArray.items() = (0 until length()).map { getJSONArray(it) }

data class Voice(
    val id: String,
    val name: String,
    val gender: String = "neutral",
    val age: String = "unknown",
    val tags: String = "",
    val accent: String = "",
    val sample: String = "",
    val personal: Boolean = false,
    val status: String = "ACTIVE",
    val hidden: Boolean = false,
    val uses: List<String> = emptyList(),
    val alternateSamples: List<String> = emptyList(),
) {
    val available
        get() = status == "ACTIVE"

    val detail
        get() =
            if (personal) privateDetail()
            else
                listOf(
                        if (!available) status else "",
                        gender.zh(),
                        age.zh(),
                        tags
                            .split(' ')
                            .filter { it.any { c -> c.code > 127 } }
                            .take(3)
                            .joinToString(" · "),
                    )
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
}

data class Actor(
    val name: String,
    val gender: String = "neutral",
    val age: String = "unknown",
    val style: String = "",
    val aliases: List<String> = emptyList(),
    val voice: String = "",
    val locked: Boolean = false,
    val priority: Int = 0,
    val appearances: Int = 0,
    val lead: Boolean = false,
    val brief: String = "",
    val designPending: Boolean = false,
    val hubVoices: String = "",
    val profile: String = "",
) {
    val rank
        get() =
            when {
                name == NARRATOR -> 0
                priority in 1..3 -> priority
                lead || appearances >= 5 -> 1
                appearances >= 2 -> 2
                else -> 3
            }
}

data class Segment(
    val id: Int,
    val text: String,
    val quoted: Boolean,
    val start: Int = -1,
    val gap: Int = 0,
    val term: Boolean = false,
)

data class Cue(
    val id: Int,
    val text: String,
    val role: String = NARRATOR,
    val mood: Int = 0,
    val pause: Int = 0,
    val lang: String = "Chinese",
    val clip: String = "",
    val duration: Long = 0,
    val size: Long = 0,
    val speech: String = "",
    val hints: LineHints = LineHints(),
    val start: Int = -1,
    val dub: Dub? = null,
) {
    /** Empty means continue the current track. "none" explicitly ends it. */
    val scene get() = hints.scene
    val score get() = hints.score
}

data class Page(val cast: List<Actor>, val lines: List<Cue>, val summary: String = "")

internal val Options.supportsLineRate
    get() =
        (usesCustom && "{{speed}}" in tts.template) ||
            (usesHub && hub.modelId in setOf("index_tts2_5", "omnivoice"))

data class Options(
    val model: String = FLASH,
    val direction: String = "",
    val rhythm: Boolean = true,
    val language: Boolean = true,
    val dict: String = "",
    val llm: String = "",
    val moss: String = "",
    val template: String = "",
    val pronunciation: Boolean = true,
    val freeDialogue: Boolean = false,
    val provider: SpeechProvider = MossSpeech,
    val merge: Boolean = true,
    val streaming: Boolean = false,
    val parallelism: Int = 1,
    val casting: VoicePolicy = VoicePolicy(),
    val singleVoice: String = "",
    val allowance: Allowance? = null,
    val prices: PriceBook = PriceBook.defaults,
    val hub: HubSettings = HubSettings(),
    val hubSession: HubSession? = null,
    val textApi: TextApi = TextApi.DEEPSEEK,
    val openAi: ChatEndpoint = ChatEndpoint(),
    val anthropic: ChatEndpoint = ChatEndpoint(ApiAccess(auth = "x-api-key")),
    val custom: CustomTts = CustomTts(),
    val bookPronunciations: List<Pair<String, String>> = emptyList(),
    val fish: FishSettings = FishSettings(),
    val samples: SampleSettings = SampleSettings(),
    val sampleStore: CustomReferences? = null,
    val sampleReceipt: ((Charge) -> Unit)? = null,
    val mimo: MiMoSettings = MiMoSettings(),
    val textOnly: Boolean = false,
    val autoMp3: Boolean = false,
    val sceneHints: Boolean = false,
    val scoreHints: Boolean = false,
    val llmTimeoutSeconds: Int = 0,
    val ttsTimeoutSeconds: Int = 0,
) {
    internal fun pronunciations() =
        (bookPronunciations + Script.dictionary(dict))
            .distinctBy { it.first }
            .sortedByDescending { it.first.length }

    val usesMimo get() = provider === MiMoSpeech
    val usesCustom get() = usesMimo || provider === CustomSpeech
    // Both HTTP providers use the same casting and reference storage, with independent profiles.
    val tts get() = if (usesMimo) mimo.profile else custom

    val usesFish
        get() = provider === FishSpeech

    val externalVoice
        get() = usesHub || usesCustom || usesFish

    val voiceScope
        get() =
            when {
                usesFish -> fishScope
                usesCustom -> tts.scope
                usesHub -> hub.modelId
                else -> ""
            }

    val usesHub
        get() = provider === HubSpeech

    val engineName
        get() =
            if (usesFish) "Fish Audio · " + fish.model.label
            else if (usesMimo) "小米 MiMo · " + mimo.mode.label
            else if (usesCustom) "自定义 TTS · " + custom.label
            else if (usesHub) "AudioCppHub · " + hub.model.label else "MOSS"

    val speechReady
        get() =
            if (usesFish) fish.ready || (fish.key.isNotBlank() && (narratorRef.isNotEmpty() || importsSamples))
            else if (usesMimo) runCatching { mimo.validate(true) }.isSuccess
            else if (usesCustom) runCatching { custom.validate() }.isSuccess
            else if (usesHub) hub.address.isNotBlank() else moss.isNotBlank()

    val identifyLeads
        get() =
            if (usesFish) fish.auto || fish.design
            else if (usesCustom) tts.describe
            else if (usesHub) hub.model.canPin && hub.pin || hub.model.allowsPrompt && hub.describe
            else casting.enabled
}

open class MarkError(val hint: String) : IllegalArgumentException(hint)

object Script {

    private val pairs =
        mapOf('“' to '”', '「' to '」', '『' to '』', '‘' to '’', '"' to '"', '＂' to '＂')
    private const val stops = "。？！!?…；;，,、：: "
    private val naming =
        Regex(
            """(?:称之?为|名为|命名为|叫作|叫做|所谓的?|名叫|代号是?|指的是|被誉为|题为|绰号是?|[这那](?:就是|就?叫)|(?:像是|仿佛|好似|好像)在问)$"""
        )
    private val publication =
        Regex("""^的(?:动画化|影视化|电影版|动画版|漫画版|续集|单行本|中文译本|原作者|作者|出版|封面|插画|改编|连载|第.{1,6}卷)""")
    private val suffix =
        Regex(
            """^(?:标签|开头的|字样|的(?:观点|说法|主张|称号|称谓|称呼|字样|技能|招式|标记|意思|定义|按钮|菜单|名字|名称|制度|想法|含义|词语|单词|标题|标识))"""
        )
    private val reference = Regex("""^[这那](?:一个|个|一)(?:词|单词|名词|术语|字眼|说法|名字|名称|称呼|称号|称谓)""")

    fun segments(body: String): List<Segment> {
        val result = mutableListOf<Segment>()
        val stack = ArrayDeque<Char>()
        fun push(from: Int, to: Int, quoted: Boolean, tail: Int = to) {
            var p = from
            var limit = to
            while (p < limit && body[p].isWhitespace()) p++
            while (limit > p && body[limit - 1].isWhitespace()) limit--
            while (p < limit) {
                var end = limit
                if (end - p > 190) {
                    end =
                        (p + 179 downTo p + 90).firstOrNull { body[it] in stops }?.plus(1)
                            ?: (p + 180)
                    if (body[end - 1].isHighSurrogate()) end--
                    while (
                        end < limit &&
                            end - p < 190 &&
                            (body[end] in punctuationTail || body[end] in closingMarks)
                    ) end++
                }
                val text = body.substring(p, end)
                if (text.any { it.isLetterOrDigit() || it.isSurrogate() }) {
                    val after = body.substring(end, minOf(end + 12, body.length)).trimStart()
                    val term =
                        quoted &&
                            p == from &&
                            text.length <= 60 &&
                            text.lastOrNull() in pairs.values &&
                            (publication.containsMatchIn(after) ||
                                text.none { it in "！？。?!…" } &&
                                    (naming.containsMatchIn(
                                        body.substring(maxOf(0, p - 12), p).trimEnd()
                                    ) ||
                                        suffix.containsMatchIn(after) ||
                                        reference.containsMatchIn(
                                            body
                                                .substring(end, minOf(end + 12, body.length))
                                                .trimStart(' ', '　', '\t')
                                        ) ||
                                        result.lastOrNull()?.let {
                                            val between = it.start + it.text.length
                                            it.term &&
                                                between == p &&
                                                (it.text.last() in pairs.values ||
                                                    it.text.last() == '、')
                                        } == true))
                    val source = if (end == limit && tail > to) body.substring(p, tail) else text
                    result += Segment(result.size + 1, source, quoted && !term, p, term = term)
                } else if (result.isNotEmpty() && (quoted || '…' in text)) {
                    // A silent reaction gets a separate pause. Never attach its quotation marks
                    // to the preceding action, which would change who reads the narration.
                    val prev = result.last()
                    result[result.lastIndex] = prev.copy(gap = 4)
                }
                p = end
            }
        }
        var start = 0
        while (start < body.length) {
            val end = body.indexOf('\n', start).let { if (it < 0) body.length else it }
            val line = body.substring(start, end).trim()
            if (stack.isNotEmpty() && (line.firstOrNull() in pairs.keys || stack.last() !in line)) {
                // Keep a multi-paragraph utterance only with a matching closer before the next
                // opener.
                val next = body.indexOfAny((pairs.keys + stack.last()).toCharArray(), start)
                if (next < 0 || body[next] != stack.last() || line.firstOrNull() in pairs.keys)
                    stack.clear()
            }
            var begin = start
            for (i in start until end) {
                val c = body[i]
                if (stack.lastOrNull() == c) {
                    stack.removeLast()
                    if (stack.isEmpty()) {
                        // Keep punctuation after the closing quote with the speaker. Classify
                        // the original quote first so a term followed by a full stop stays a term.
                        var tail = i + 1
                        while (tail < end && body[tail].isWhitespace()) tail++
                        val first = tail
                        while (
                            tail < end &&
                                (body[tail] in punctuationTail ||
                                    body[tail] == '.' &&
                                        body.getOrNull(tail + 1)?.isDigit() != true)
                        ) tail++
                        if (tail == first) tail = i + 1
                        push(begin, i + 1, true, tail)
                        begin = tail
                    }
                } else if (c in pairs) {
                    if (stack.isEmpty()) {
                        push(begin, i, false)
                        begin = i
                    }
                    stack.addLast(pairs.getValue(c))
                }
            }
            push(begin, end, stack.isNotEmpty())
            start = end + 1
        }
        return result
    }

    const val WHOLE_UNITS = 108

    fun batch(rest: List<Segment>): List<Segment> {
        var chars = 0
        return rest.take(64).takeWhile {
            chars += it.text.length
            chars <= 2800
        }
    }

    fun request(
        batch: List<Segment>,
        all: List<Actor>,
        before: List<Cue>,
        options: Options,
        context: Continuity = Continuity(),
    ): JSONObject = ChapterDirector.request(batch, all, before, options, context)

    fun decode(content: String, batch: List<Segment>, cast: List<Actor>, options: Options): Page =
        ChapterDirector.decode(content, batch, cast, options)

    fun assign(actors: List<Actor>, voices: List<Voice>) = Casting.assign(actors, voices)

    fun dictionary(text: String): List<Pair<String, String>> {
        val rules =
            text
                .lineSequence()
                .filter { it.isNotBlank() }
                .map {
                    val word = it.substringBefore('=').trim()
                    val pinyin = it.substringAfter('=', "").trim()
                    require(
                        word.length in 1..24 &&
                            Regex("[a-zv]+[1-4]?( [a-zv]+[1-4]?){0,23}").matches(pinyin)
                    ) {
                        "读音请按「银行=yin2 hang2」填写，每行一条"
                    }
                    word to pinyin
                }
                .toList()
        require(rules.size <= 200) { "读音词典最多 200 条" }
        return rules.sortedByDescending { it.first.length }
    }

    fun speech(cue: Cue, voice: String, options: Options) =
        options.provider.render(cue, voice, options).body
}
