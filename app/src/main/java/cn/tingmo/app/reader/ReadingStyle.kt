package cn.tingmo.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.edit
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class Turn(val label: String) {
    Cover("覆盖"),
    Slide("平移"),
    Curl("仿真"),
    Scroll("滚动"),
    Instant("无动画"),
}

enum class ReadAction(val label: String) {
    Previous("上一页"),
    Menu("菜单"),
    Next("下一页"),
    BackChapter("上一章"),
    ForwardChapter("下一章"),
    Bookmark("书签"),
    Catalog("目录"),
    Dark("昼夜"),
    Auto("自动"),
    Audio("朗读"),
    None("无"),
}

data class Palette(val name: String, val page: Int, val ink: Int)

val papers =
    listOf(
        Palette("米白", 0xfff7f2e6.toInt(), 0xff342f29.toInt()),
        Palette("松绿", 0xffdce9d8.toInt(), 0xff233b30.toInt()),
        Palette("晴蓝", 0xffe0ecf6.toInt(), 0xff293744.toInt()),
        Palette("淡粉", 0xfff4e5e1.toInt(), 0xff452e31.toInt()),
        Palette("墨水屏", -1, 0xff101010.toInt()),
        Palette("夜读", 0xff151918.toInt(), 0xffb4bcb7.toInt()),
        Palette("纯黑", 0xff000000.toInt(), 0xff979797.toInt()),
    )
val readerFonts = listOf("系统", "宋体", "无衬线", "等宽", "本地字体")
val tipOptions = listOf("空白", "书名", "章节", "时间", "电量", "页码", "全书进度", "本章字数")
val hardwareActions =
    listOf(
        ReadAction.Previous,
        ReadAction.Next,
        ReadAction.BackChapter,
        ReadAction.ForwardChapter,
        ReadAction.Menu,
        ReadAction.None,
    )

data class Typesetting(
    val font: Int = 0,
    val version: Int = 0,
    val size: Int = 21,
    val weight: Int = 0,
    val letter: Int = 1,
    val line: Int = 9,
    val paragraph: Int = 9,
    val indent: Int = 2,
    val justify: Boolean = true,
    val bottomAlign: Boolean = false,
    val underline: Boolean = false,
    val title: Int = 0,
    val titleSize: Int = 5,
    val aboveTitle: Int = 12,
    val belowTitle: Int = 20,
    val left: Int = 22,
    val right: Int = 22,
    val top: Int = 10,
    val bottom: Int = 10,
    val transform: Int = 0,
    val rules: String = "",
    val select: Boolean = true,
    val split: Boolean = false,
)

data class Appearance(
    val type: Typesetting,
    val page: Int,
    val ink: Int,
    val turn: Turn,
    val pic: Int,
    val opacity: Int,
)

class ReadingSettings(private val context: Context) {
    private val store = context.getSharedPreferences("reading-v1", Context.MODE_PRIVATE)
    private val state = mutableStateMapOf<String, Any>()

    init {
        store.all.forEach { (k, v) -> if (v != null) state[k] = v }
    }

    fun int(k: String, d: Int = 0) = (state[k] as? Int) ?: d

    fun flag(k: String, d: Boolean = false) = (state[k] as? Boolean) ?: d

    fun str(k: String, d: String = "") = (state[k] as? String) ?: d

    fun put(k: String, v: Any) {
        state[k] = v
        store.edit {
            when (v) {
                is Boolean -> putBoolean(k, v)
                is Int -> putInt(k, v)
                is String -> putString(k, v)
            }
        }
    }

    private val previousMode = context.getSharedPreferences("listen", 0).getInt("playerTheme", 0)
    val mode
        get() = int("appearanceMode", previousMode).coerceIn(0, 2)

    fun choose(value: Int) {
        require(value in 0..2)
        put("appearanceMode", value)
    }

    val isNight
        get() =
            when (mode) {
                1 -> false
                2 -> true
                else ->
                    context.resources.configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
            }

    val theme
        get() =
            if (isNight) int("night", 5).coerceIn(5, papers.lastIndex)
            else int("day").coerceIn(0, 4)

    fun theme(index: Int) {
        require(index in papers.indices)
        if ((index >= 5) != isNight) choose(if (index >= 5) 2 else 1)
        put("theme", index)
        put(if (index >= 5) "night" else "day", index)
    }

    fun toggleNight() = choose(if (isNight) 1 else 2)

    fun key(k: String) = if (flag("shared", true)) k else "style.$theme.$k"

    fun color(foreground: Boolean): Int {
        val base = papers[theme]
        return int(
            if (foreground) "ink.$theme" else "paper.$theme",
            if (foreground) base.ink else base.page,
        )
    }

    val turn
        get() = Turn.entries.getOrElse(int("turn")) { Turn.Cover }

    fun appearance(book: Long): Appearance {
        fun n(k: String, d: Int) = int(key(k), d)
        fun on(k: String, d: Boolean = false) = flag(key(k), d)
        return Appearance(
            Typesetting(
                font = n("font", 0),
                version = int("fontVersion"),
                size = n("size", 21),
                weight = n("weight", 0),
                letter = n("letter", 1),
                line = n("line", 9),
                paragraph = n("paragraph", 9),
                indent = n("indent", 2),
                justify = on("justify", true),
                bottomAlign = on("bottomAlign"),
                underline = on("underline"),
                title = n("title", 0),
                titleSize = n("titleSize", 5),
                aboveTitle = n("aboveTitle", 12),
                belowTitle = n("belowTitle", 20),
                left = n("left", 22),
                right = n("right", 22),
                top = n("top", 10),
                bottom = n("bottom", 10),
                transform = int("transform"),
                rules = if (flag("purify.$book", true)) str("rules.$book") else "",
                select = flag("select", true),
                split = flag("split"),
            ),
            color(false),
            color(true),
            turn,
            if (flag("image.$theme")) int("imageVersion") else 0,
            int("opacity", 22),
        )
    }

    fun zone(i: Int) =
        ReadAction.entries.getOrElse(int("zone$i", if (i == 4) 1 else if (i % 3 == 0) 0 else 2)) {
            ReadAction.Menu
        }

    fun boundKeys() =
        state.keys
            .asSequence()
            .filter { it.startsWith("key") }
            .mapNotNull { it.removePrefix("key").toIntOrNull() }
            .sorted()
            .toList()

    fun forgetBook(id: Long) {
        val keys = listOf("rules.$id", "purify.$id", "seconds.$id")
        store.edit { keys.forEach { remove(it) } }
        keys.forEach { state.remove(it) }
    }

    fun hardware(code: Int): ReadAction? {
        if (!flag("volume") && code in 24..25) return null
        val default =
            when (code) {
                24,
                21,
                19,
                92 -> 0
                25,
                22,
                20,
                93,
                62 -> 1
                else -> -1
            }
        return hardwareActions.getOrNull(int("key$code", default))?.takeUnless {
            it == ReadAction.None
        }
    }

    fun clear() {
        val remove =
            state.keys.filterNot {
                it == "appearanceMode" ||
                    it.startsWith("rules.") ||
                    it.startsWith("purify.") ||
                    it.startsWith("seconds.")
            }
        store.edit { remove.forEach { key -> remove(key) } }
        remove.forEach { state.remove(it) }
    }

    private val fontFile
        get() = File(context.filesDir, "reading-font")

    private val imageFile
        get() = File(context.filesDir, "reading-background")

    fun import(uri: Uri, font: Boolean) {
        val target = if (font) fontFile else imageFile
        val tmp = File.createTempFile("paper-", ".tmp", context.cacheDir)
        try {
            val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取文件")
            stream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(16384)
                    var count = 0
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        count += size
                        require(count <= 32 * 1024 * 1024) { "请选择小于 32 MB 的文件" }
                        output.write(buffer, 0, size)
                    }
                }
            }
            if (font) require(Typeface.Builder(tmp).build() != null) { "无法加载字体，请选择 TTF、OTF 或 TTC" }
            else require(decode(tmp)?.also { it.recycle() } != null) { "该图片无法显示" }
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            tmp.delete()
        }
    }

    private fun decode(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options()
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 2048) options
            .inSampleSize *= 2
        return BitmapFactory.decodeFile(file.path, options)
    }

    fun background() = decode(imageFile)

    fun typeface(style: Typesetting): Typeface {
        val family =
            when (style.font) {
                1 -> Typeface.SERIF
                2 -> Typeface.SANS_SERIF
                3 -> Typeface.MONOSPACE
                4 ->
                    runCatching { Typeface.Builder(fontFile).build() }.getOrNull()
                        ?: Typeface.DEFAULT
                else -> Typeface.DEFAULT
            }
        return when (style.weight) {
            1 -> Typeface.create(family, Typeface.BOLD)
            2 ->
                if (Build.VERSION.SDK_INT >= 28) Typeface.create(family, 300, false)
                else Typeface.create("sans-serif-light", Typeface.NORMAL)
            else -> family
        }
    }
}
