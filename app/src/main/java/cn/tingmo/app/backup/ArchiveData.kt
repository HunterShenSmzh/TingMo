package cn.tingmo.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

internal data class ArchiveSpec(
    val settings: Boolean = true,
    val library: Boolean = true,
    val audio: Boolean = true,
    val keys: Boolean = settings,
    val plans: Boolean = library,
    val personal: Boolean = false,
) {
    init {
        require((settings || library) && (library || !audio && !plans && !personal) && (settings || !keys)) { "请选择备份内容" }
    }

    val paths
        get() = buildList {
            if (library) {
                add("art")
                add("audio")
                if (plans) addAll(PlanSource.entries.map { it.folder })
                if (personal) add(PERSONAL_FOLDER)
            }
            if (settings) {
                add("reading-font")
                add("reading-background")
            }
        }
}

internal data class ArchiveHeader(
    val spec: ArchiveSpec,
    val schema: Int,
    val books: Int,
    val font: Boolean,
    val paper: Boolean,
    val stamp: Long = System.currentTimeMillis(),
    val id: String = UUID.randomUUID().toString(),
) {
    fun encode() =
        JSONObject()
            .put("format", "tingmo/1")
            .put("id", id)
            .put("schema", schema)
            .put("created", stamp)
            .put("books", books)
            .put("settings", spec.settings)
            .put("keys", spec.keys)
            .put("library", spec.library)
            .put("audio", spec.audio)
            .put("plans", spec.plans)
            .put("personal", spec.personal)
            .put("font", font)
            .put("paper", paper)

    companion object {
        fun parse(data: JSONObject): ArchiveHeader {
            require(data.getString("format") == "tingmo/1") { "请选择听墨生成的本地备份" }
            val spec =
                ArchiveSpec(
                    data.getBoolean("settings"),
                    data.getBoolean("library"),
                    data.getBoolean("audio"),
                    data.has("keys") && data.getBoolean("keys"),
                    data.optBoolean("plans"),
                    data.optBoolean("personal"),
                )
            return ArchiveHeader(
                    spec,
                    data.getInt("schema"),
                    data.getInt("books"),
                    data.getBoolean("font"),
                    data.getBoolean("paper"),
                    data.getLong("created"),
                    data.getString("id"),
                )
                .also {
                    require(
                        it.books >= 0 &&
                            (spec.library || it.books == 0) &&
                            (spec.settings || !it.font && !it.paper)
                    )
                    require(it.id == UUID.fromString(it.id).toString())
                }
        }
    }
}

/**
 * The ZIP contains rows, never SQLite files or SQL. Entries are consumed in order, using only
 * locally constructed paths. Reading each entry to EOF also verifies ZIP CRCs. A final receipt
 * makes interrupted streams distinguishable from successful backups with no optional assets.
 */
internal object LocalArchive {
    private const val MB = 1024 * 1024
    private const val MAX_PREFS = 4 * MB
    private const val STAGE = "archive-stage"
    private const val JOURNAL = "restore.json"

    private fun ZipInputStream.json(name: String, limit: Int = 8192): JSONObject {
        require(nextEntry?.name == name) { "备份缺少 $name 或文件格式不符" }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val len = read(buffer)
            if (len < 0) break
            require(out.size() + len <= limit) { "备份配置过大" }
            out.write(buffer, 0, len)
        }
        return JSONObject(out.toString("UTF-8"))
    }

    private fun ZipOutputStream.json(name: String, value: JSONObject) {
        putNextEntry(ZipEntry(name))
        val bytes = value.toString().toByteArray()
        require(bytes.size <= MAX_PREFS) { "备份配置过大" }
        write(bytes)
        closeEntry()
    }

    fun inspect(input: InputStream) =
        ZipInputStream(input.buffered()).use { ArchiveHeader.parse(it.json("manifest.json")) }

    private inline fun transaction(db: SQLiteDatabase, block: () -> Unit) {
        db.beginTransactionNonExclusive()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun write(
        context: Context,
        library: Library,
        spec: ArchiveSpec,
        output: OutputStream,
        secrets: List<String> = emptyList(),
        services: ArchiveServices = ArchiveServices(context),
        report: (String) -> Unit = {},
    ) {
        val db = library.writableDatabase
        val dir = context.filesDir
        val keys =
            if (spec.keys) {
                try {
                    services.collect()
                } catch (_: Exception) {
                    error("无法读取已保存的服务密钥。可关闭密钥选项，先备份其他数据。")
                }
            } else null
        ZipOutputStream(output.buffered(64 * 1024)).use { zip ->
            transaction(db) {
                val count =
                    if (spec.library)
                        db.compileStatement("SELECT count(*) FROM books").use {
                            it.simpleQueryForLong().toInt()
                        }
                    else 0
                val header =
                    ArchiveHeader(
                        spec.copy(keys = keys != null),
                        db.version,
                        count,
                        spec.settings && File(dir, "reading-font").isFile,
                        spec.settings && File(dir, "reading-background").isFile,
                    )
                zip.json("manifest.json", header.encode())
                zip.json("preferences.json", ArchiveSettings.collect(context, spec, secrets))
                if (spec.library) {
                    report("正在备份 $count 本书及台本")
                    zip.putNextEntry(ZipEntry("tables.bin"))
                    ArchiveRows.write(db, zip, spec.audio)
                    zip.closeEntry()
                }
                var files = 0
                val buffer = ByteArray(64 * 1024)
                fun asset(name: String, source: File, max: Int, expected: Long = source.length()) {
                    require(
                        source.isFile && source.length() == expected && expected in 1L..max.toLong()
                    ) {
                        "资源缺失或大小异常，请检查 $name"
                    }
                    zip.putNextEntry(ZipEntry(name))
                    source.inputStream().use { input ->
                        var copied = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            zip.write(buffer, 0, n)
                            copied += n
                        }
                        require(copied == expected) { "备份期间资源发生变化" }
                    }
                    zip.closeEntry()
                    if (++files % 20 == 0) report("已备份 $files 个资源")
                }
                zip.setLevel(0)
                if (header.font) asset("reading-font", File(dir, "reading-font"), 32 * MB)
                if (header.paper)
                    asset("reading-background", File(dir, "reading-background"), 32 * MB)
                if (spec.library)
                    ArchiveRows.assets(db, spec.audio) { key, size ->
                        if (size == 0L) asset("art/$key", File(dir, "art/$key"), 12 * MB)
                        else {
                            val source = library.recording(key)
                            if (!source.packed) asset("audio/${source.file.name}", source.file, 64 * MB, size)
                            else {
                                check(size == source.size && size in 1L..64L * MB) { "压缩录音不完整" }
                                zip.putNextEntry(ZipEntry("audio/$key.mp3"))
                                source.copyTo(zip)
                                zip.closeEntry()
                                if (++files % 20 == 0) report("已备份 $files 个资源")
                            }
                        }
                    }
                if (spec.plans || spec.personal) {
                    report("正在备份章节编排与所选素材")
                    val sounds = SoundArchive.collect(context, library, spec)
                    zip.json("sound-index.json", sounds)
                    SoundArchive.entries(sounds, spec) { path, max ->
                        asset(path, File(context.noBackupFilesDir, path), max)
                    }
                }
                if (keys != null) {
                    report("正在备份服务配置和密钥")
                    zip.json("services.json", keys)
                }
                zip.json("complete.json", JSONObject().put("id", header.id).put("files", files))
            }
        }
    }

    @Synchronized
    fun restore(
        context: Context,
        library: Library,
        input: InputStream,
        expected: ArchiveHeader? = null,
        services: ArchiveServices = ArchiveServices(context),
        report: (String) -> Unit = {},
    ) {
        recover(context, library)
        val root = context.filesDir
        val stage = File(root, STAGE)
        val next = File(stage, "new")
        val old = File(stage, "old")
        val db = library.writableDatabase
        try {
            ZipInputStream(input.buffered(64 * 1024)).use { zip ->
                val header = ArchiveHeader.parse(zip.json("manifest.json"))
                require(expected == null || expected == header) { "备份文件已变化，请重新选择" }
                val spec = header.spec
                require(
                    !spec.library ||
                        header.schema == db.version ||
                        (header.schema in 12 until Library.VERSION && db.version == Library.VERSION)
                ) {
                    "备份与本机书库版本不匹配"
                }
                val prefs = zip.json("preferences.json", MAX_PREFS)
                ArchiveSettings.apply(context, spec, prefs, dryRun = true)
                check(next.mkdirs() && old.mkdir()) { "无法建立恢复临时目录" }
                val buffer = ByteArray(64 * 1024)
                var files = 0
                var left = minOf(64L * 1024 * MB, (root.usableSpace - 8L * MB).coerceAtLeast(0))
                fun asset(name: String, max: Int, expected: Long = 0, mp3OrWav: Boolean = false) {
                    val entry = zip.nextEntry?.name ?: error("备份缺少资源")
                    require(
                        if (mp3OrWav) entry == "$name.wav" || entry == "$name.mp3"
                        else entry == name
                    ) {
                        "备份包含非预期资源"
                    }
                    val file = File(next, entry)
                    require(!file.exists())
                    val digest =
                        if (name.startsWith("art/")) MessageDigest.getInstance("SHA-256") else null
                    var size = 0L
                    file.outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            size += n
                            left -= n
                            require(left >= 0 && size <= max) { "资源过大或手机空间不足" }
                            digest?.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                        }
                    }
                    require(size > 0 && (expected == 0L || expected == size)) { "备份资源不完整" }
                    if (digest != null)
                        require(
                            file.name ==
                                digest.digest().joinToString("") {
                                    (it.toInt() and 255).toString(16).padStart(2, '0')
                                }
                        ) {
                            "插图校验失败"
                        }
                    if (++files % 20 == 0) report("已校验 $files 个资源")
                }
                transaction(db) {
                    if (spec.library) {
                        report("正在验证 ${header.books} 本书及台本")
                        require(zip.nextEntry?.name == "tables.bin") { "备份缺少书库" }
                        ArchiveRows.read(db, zip, header)
                        check(File(next, "art").mkdir() && File(next, "audio").mkdir())
                    }
                    if (header.font) asset("reading-font", 32 * MB)
                    if (header.paper) asset("reading-background", 32 * MB)
                    if (spec.library)
                        ArchiveRows.assets(db, spec.audio) { key, size ->
                            if (size == 0L) asset("art/$key", 12 * MB)
                            else asset("audio/$key", 64 * MB, size, true)
                        }
                    if (spec.plans || spec.personal) {
                        report("正在验证章节编排与所选素材")
                        val sounds = zip.json("sound-index.json", MAX_PREFS)
                        for (folder in spec.paths.filter(SoundArchive::owns)) check(File(next, folder).mkdir())
                        SoundArchive.entries(sounds, spec) { path, max ->
                            asset(path, max)
                            SoundArchive.verify(library, File(next, path))
                        }
                    }
                    val credentials =
                        if (spec.keys) services.prepare(zip.json("services.json", MAX_PREFS))
                        else emptyList()
                    val end = zip.json("complete.json")
                    require(
                        end.getString("id") == header.id &&
                            end.getInt("files") == files &&
                            zip.nextEntry == null
                    ) {
                        "备份未完成或有多余文件"
                    }
                    report("正在应用已验证的备份")
                    // Use a local, fresh token even when restoring the exact same archive twice.
                    val token = UUID.randomUUID().toString()
                    db.execSQL("CREATE TABLE IF NOT EXISTS archive_commit(token TEXT PRIMARY KEY)")
                    db.delete("archive_commit", null, null)
                    db.execSQL("INSERT INTO archive_commit VALUES(?)", arrayOf(token))
                    val before = JSONObject()
                    for (path in spec.paths) before.put(path, SoundArchive.live(context, path).exists())
                    val state =
                        JSONObject()
                            .put("token", token)
                            .put("header", header.encode())
                            .put("prefs", ArchiveSettings.collect(context, spec, journal = true))
                            .put("before", before)
                    val temp = File(stage, "journal.tmp")
                    temp.outputStream().use {
                        it.write(state.toString().toByteArray())
                        it.fd.sync()
                    }
                    check(temp.renameTo(File(stage, JOURNAL)))
                    for (path in spec.paths) {
                        val live = SoundArchive.live(context, path)
                        if (live.exists()) check(live.renameTo(File(old, path))) { "无法暂存原有资源" }
                        val pending = File(next, path)
                        if (pending.exists()) check(pending.renameTo(live)) { "无法应用资源" }
                    }
                    ArchiveSettings.apply(context, spec, prefs)
                    for (editor in credentials) check(editor.commit()) { "无法恢复服务密钥" }
                }
            }
        } finally {
            recover(context, library)
        }
        (context.applicationContext as? TingMo)?.immersion?.reload()
        library.changed()
    }

    /** Called before ordinary cache maintenance on cold start and after any interrupted import. */
    @Synchronized
    fun recover(context: Context, library: Library) {
        val root = context.filesDir
        val stage = File(root, STAGE)
        if (!stage.isDirectory) return
        val journal = File(stage, JOURNAL)
        if (journal.isFile) {
            val state = JSONObject(journal.readText())
            val db = library.readableDatabase
            val exists =
                db.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='archive_commit'",
                        null,
                    )
                    .use { it.moveToFirst() }
            val committed =
                exists &&
                    db.rawQuery(
                            "SELECT 1 FROM archive_commit WHERE token=?",
                            arrayOf(state.getString("token")),
                        )
                        .use { it.moveToFirst() }
            if (!committed) {
                val spec = ArchiveHeader.parse(state.getJSONObject("header")).spec
                for (path in spec.paths) {
                    val saved = File(stage, "old/$path")
                    val live = SoundArchive.live(context, path)
                    if (saved.exists() || !state.getJSONObject("before").getBoolean(path)) {
                        if (live.exists()) check(live.deleteRecursively())
                        if (saved.exists()) check(saved.renameTo(live))
                    }
                }
                ArchiveSettings.apply(context, spec, state.getJSONObject("prefs"), trusted = true)
            }
            check(journal.delete())
        }
        check(stage.deleteRecursively()) { "无法清理上次恢复的临时文件" }
    }
}
