package cn.tingmo.app

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * A portable theme contains presentation values only. No book text, URLs, permissions, or font
 * binaries.
 */
internal data class ReaderThemeProfile(
    val name: String,
    val paper: Int,
    val ink: Int,
    val values: Map<String, Any>,
) {
    fun int(key: String) = values.getValue(key) as Int

    fun flag(key: String) = values.getValue(key) as Boolean

    fun change(key: String, value: Any) = copy(values = values + (key to value))

    val target
        get() = int("theme")
}

internal object ThemeFile {
    const val STORE = "reader-themes"
    const val KEY = "profiles"
    const val MAX = 40
    private const val LIMIT = 192 * 1024
    private const val FORMAT = "tingmo-reader/1"
    private val rgb = Regex("#[a-fA-F0-9]{6}")
    private val defaults =
        buildMap<String, Any> {
            val t = Typesetting()
            put("size", t.size)
            put("weight", t.weight)
            put("font", t.font)
            put("letter", t.letter)
            put("line", t.line)
            put("paragraph", t.paragraph)
            put("indent", t.indent)
            put("justify", t.justify)
            put("bottomAlign", t.bottomAlign)
            put("underline", t.underline)
            put("title", t.title)
            put("titleSize", t.titleSize)
            put("aboveTitle", t.aboveTitle)
            put("belowTitle", t.belowTitle)
            put("left", t.left)
            put("right", t.right)
            put("top", t.top)
            put("bottom", t.bottom)
            put("turn", Turn.Cover.ordinal)
            put("split", t.split)
            put("transform", t.transform)
            put("theme", 0)
            put("image", false)
            put("opacity", 22)
            for (label in listOf("top", "bottom")) {
                put("show$label", true)
                put("line$label", false)
                put("margin$label", 22)
                put("space$label", 8)
                val values = if (label == "top") listOf(2, 0, 3) else listOf(6, 5, 4)
                for (i in 0..2) put("$label$i", values[i])
            }
        }

    private fun storageKey(key: String, theme: Int, shared: Boolean) =
        when {
            key == "image" -> "image.$theme"
            !shared && (key in ArchiveSettings.layout || key in ArchiveSettings.flags) ->
                "style.$theme.$key"
            else -> key
        }

    fun capture(settings: ReadingSettings, name: String = papers[settings.theme].name) =
        ReaderThemeProfile(
            name,
            settings.color(false),
            settings.color(true),
            defaults.mapValues { (key, default) ->
                val local = storageKey(key, settings.theme, settings.flag("shared", true))
                if (key == "theme") settings.theme
                else if (default is Boolean) settings.flag(local, default)
                else settings.int(local, default as Int)
            },
        )

    private fun color(raw: String): Int {
        require(rgb.matches(raw)) { "颜色需使用 #RRGGBB 格式" }
        return raw.drop(1).toInt(16) or 0xff000000.toInt()
    }

    fun hex(n: Int) = String.format(Locale.ROOT, "#%06X", n and 0xffffff)

    fun validName(s: String) =
        s.isNotBlank() && s.length <= 36 && s.none { it.isISOControl() || it in "\\/:*?\"<>|" }

    private fun checked(t: ReaderThemeProfile): ReaderThemeProfile {
        require(validName(t.name) && t.name == t.name.trim()) { "请使用 1 至 36 个字符的主题名，避开文件名特殊符号" }
        require(t.values.keys == defaults.keys) { "主题字段不完整" }
        for ((key, v) in t.values) {
            if (defaults[key] is Boolean) require(v is Boolean) { "主题开关无效" }
            else
                require(v is Int && v in checkNotNull(ArchiveSettings.readingRange(key))) {
                    "排版参数 $key 超出范围"
                }
        }
        require(t.paper != t.ink) { "正文与纸张颜色相同，无法阅读" }
        return t
    }

    fun encode(list: List<ReaderThemeProfile>): String {
        require(list.size <= MAX && list.distinctBy { it.name }.size == list.size) { "主题数量超限或名称重复" }
        val array = JSONArray()
        for (t in list) {
            checked(t)
            val display = JSONObject()
            for ((k, v) in t.values) display.put(k, v)
            array.put(
                JSONObject()
                    .put("name", t.name)
                    .put("paper", hex(t.paper))
                    .put("ink", hex(t.ink))
                    .put("display", display)
            )
        }
        return JSONObject().put("format", FORMAT).put("themes", array).toString(2)
    }

    fun decode(raw: String): List<ReaderThemeProfile> {
        require(raw.toByteArray().size <= LIMIT) { "请选择小于 192 KB 的主题文件" }
        val root = JSONObject(raw)
        require(root.length() == 2 && root.getString("format") == FORMAT) { "请选择听墨阅读主题 JSON" }
        val array = root.getJSONArray("themes")
        require(array.length() <= MAX) { "主题数量超过 $MAX 套" }
        return List(array.length()) { i ->
                val item = array.getJSONObject(i)
                require(item.length() == 4 && item.get("name") is String) { "主题信息不完整" }
                val display = item.getJSONObject("display")
                require(display.length() == defaults.size) { "排版字段不匹配" }
                checked(
                    ReaderThemeProfile(
                        item.getString("name"),
                        color(item.getString("paper")),
                        color(item.getString("ink")),
                        defaults.mapValues { display.get(it.key) },
                    )
                )
            }
            .also { list -> require(list.distinctBy { it.name }.size == list.size) { "文件中有重名主题" } }
    }

    fun read(input: InputStream): List<ReaderThemeProfile> =
        try {
            decode(
                    input
                        .readLimited(LIMIT)
                        .decodeToString(throwOnInvalidSequence = true)
                        .removePrefix("\uFEFF")
                )
                .also {
                    require(it.isNotEmpty()) { "文件中没有主题" }
                }
        } catch (e: org.json.JSONException) {
            throw IllegalArgumentException("主题文件格式错误，请检查 JSON", e)
        }

    fun all(context: Context): List<ReaderThemeProfile> {
        val saved =
            context.getSharedPreferences(STORE, 0).getString(KEY, null) ?: return emptyList()
        return decode(saved)
    }

    fun save(context: Context, list: List<ReaderThemeProfile>) {
        val encoded = encode(list)
        check(context.getSharedPreferences(STORE, 0).edit().putString(KEY, encoded).commit()) {
            "无法保存主题"
        }
    }

    fun merge(
        current: List<ReaderThemeProfile>,
        more: List<ReaderThemeProfile>,
    ): List<ReaderThemeProfile> {
        val result = current.toMutableList()
        for (t in more) {
            if (t in result) continue
            require(result.size < MAX) { "最多保存 $MAX 套主题，请先删除部分主题" }
            var name = t.name
            var n = 1
            while (result.any { it.name == name }) {
                val suffix = " (${++n})"
                name = t.name.take(36 - suffix.length).trimEnd() + suffix
            }
            result.add(checked(t.copy(name = name)))
        }
        return result
    }

    fun apply(context: Context, t: ReaderThemeProfile) {
        checked(t)
        val settings = context.getSharedPreferences("reading-v1", 0)
        val editor = settings.edit()
        val slot = t.target
        if ((slot >= 5) != ReadingSettings(context).isNight)
            editor.putInt("appearanceMode", if (slot >= 5) 2 else 1)
        val shared = settings.getBoolean("shared", true)
        editor.putInt(if (slot < 5) "day" else "night", slot)
        editor.putInt("ink.$slot", t.ink).putInt("paper.$slot", t.paper)
        for ((k, v) in t.values) {
            val key = storageKey(k, slot, shared)
            when {
                k == "font" && v == 4 && !File(context.filesDir, "reading-font").isFile ->
                    editor.putInt(key, 0)
                k == "image" && !File(context.filesDir, "reading-background").isFile ->
                    editor.putBoolean(key, false)
                v is Boolean -> editor.putBoolean(key, v)
                v is Int -> editor.putInt(key, v)
            }
        }
        check(editor.commit()) { "无法应用主题" }
    }
}
