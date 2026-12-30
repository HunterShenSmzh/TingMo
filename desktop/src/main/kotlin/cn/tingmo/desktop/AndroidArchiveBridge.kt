package cn.tingmo.desktop

import java.io.DataInputStream
import java.io.File
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.sql.DriverManager
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile
import org.json.JSONObject

internal const val MOBILE_MB = 1024 * 1024

/**
 * Read only our own ordered archive entries. A ZIP filename never becomes a disk path. Public
 * preferences and service hints require separate choices. The credential entry is skipped by
 * default.
 */
internal class MobileArchive(
    private val zip: ZipFile,
    val includeSettings: Boolean = false,
    private val includeServices: Boolean = false,
    val includeStats: Boolean = false,
) {
    private val entries = zip.entries()
    private var files = 0
    private var total = 0L

    private fun next(name: String, max: Long, mp3: Boolean = false) =
        entries.nextElement().also {
            require(it.name == name || (mp3 && it.name == name.removeSuffix(".wav") + ".mp3"))
            require(!it.isDirectory && it.size in 1..max && it.crc >= 0)
            total += it.size
            require(total <= 73L * 1024 * MOBILE_MB)
        }

    private fun <T> read(
        name: String,
        max: Long,
        mp3: Boolean = false,
        block: (DataInputStream, Long, String) -> T,
    ): T {
        val entry = next(name, max, mp3)
        val checked = CheckedInputStream(zip.getInputStream(entry).buffered(65536), CRC32())
        return DataInputStream(checked).use {
            val result = block(it, entry.size, entry.name)
            require(it.read() == -1 && checked.checksum.value == entry.crc)
            result
        }
    }

    private fun json(name: String, limit: Long = 8192L) =
        read(name, limit) { input, n, _ ->
            val raw = ByteArray(n.toInt())
            input.readFully(raw)
            try {
                JSONObject(raw.decodeToString(throwOnInvalidSequence = true))
            } finally {
                raw.fill(0)
            }
        }

    val header = json("manifest.json")
    val schema = header.getInt("schema")
    val books = header.getInt("books")
    val library = header.getBoolean("library")
    val audio = header.getBoolean("audio")
    val preferences: JSONObject
    val readerAssets = AndroidReaderAssets()
    private val serviceOptions: JSONObject

    init {
        require(header.getString("format") == "tingmo/1" && schema in 12..23)
        val hasSettings = header.getBoolean("settings")
        require(library || (hasSettings && (includeSettings || includeServices)))
        require(books in 0..100000 && (library || (books == 0 && !audio)))
        require(
            hasSettings ||
                !(header.optBoolean("keys") ||
                    header.optBoolean("font") ||
                    header.optBoolean("paper"))
        )
        require(header.getString("id") == UUID.fromString(header.getString("id")).toString())
        val settings =
            if (library || (includeSettings || includeServices) && hasSettings)
                json("preferences.json", 4L * MOBILE_MB)
            else {
                next("preferences.json", 4L * MOBILE_MB)
                JSONObject()
            }
        preferences =
            mobileLibraryPreferences(
                settings,
                library,
                includeSettings && hasSettings,
                includeStats,
            )
        serviceOptions =
            if (includeServices && hasSettings) settings.optJSONObject("options") ?: JSONObject()
            else JSONObject()
    }

    fun rows(target: File, block: (DataInputStream, Long) -> Unit) {
        if (library)
            read("tables.bin", 8L * 1024 * MOBILE_MB) { input, size, _ -> block(input, size) }
        for ((kind, name) in listOf("font" to "reading-font", "paper" to "reading-background")) {
            if (!header.getBoolean(kind)) continue
            if (includeSettings && header.optBoolean("settings")) {
                val bytes =
                    read(name, 32L * MOBILE_MB) { input, length, _ ->
                        ByteArray(length.toInt()).also { input.readFully(it) }
                    }
                readerAssets.add(target, kind, bytes)
            } else next(name, 32L * MOBILE_MB)
            files++
        }
    }

    fun asset(name: String, expected: Long = 0, keep: Boolean = true): Pair<String, ByteArray> {
        val sound = expected > 0
        val max = (if (sound) 64L else 12L) * MOBILE_MB
        files++
        if (!keep) {
            val entry = next(name, max, sound)
            require(sound && entry.size == expected)
            return "" to ByteArray(0)
        }
        return read(name, max, sound) { input, size, path ->
            require(!sound || size == expected)
            val raw = ByteArray(size.toInt())
            input.readFully(raw)
            path to raw
        }
    }

    fun finish(): JSONObject? {
        val services =
            if (header.optBoolean("keys") && includeServices) json("services.json", 4L * MOBILE_MB)
            else {
                if (header.optBoolean("keys")) next("services.json", 4L * MOBILE_MB)
                JSONObject()
            }
        val end = json("complete.json")
        require(end.getString("id") == header.getString("id") && end.getInt("files") == files)
        require(!entries.hasMoreElements())
        return if (includeServices) mobileServiceHints(serviceOptions, services) else null
    }
}

/** A dedicated process isolates large mobile archives from the active library and playback. */
internal object AndroidArchiveBridge {
    @JvmStatic
    fun main(args: Array<String>) {
        var failure = "无法读取手机备份。请选择听墨 Android 导出的书库或设置 ZIP（版本 12–23）。仅设置备份请勾选迁入偏好。"
        val result =
            try {
                val params = JSONObject(System.`in`.bufferedReader(Charsets.UTF_8).readLine())
                val source = File(params.getString("source"))
                val target = File(params.getString("target"))
                require(source.isAbsolute && Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS))
                require(source.length() in 1..73L * 1024 * MOBILE_MB)
                require(target.isAbsolute && Files.isDirectory(target.toPath(), NOFOLLOW_LINKS))
                require(target.list()?.isEmpty() == true)
                ZipFile(source).use { zip ->
                    val archive =
                        MobileArchive(
                            zip,
                            params.optBoolean("settings"),
                            params.opt("services") == true,
                            params.opt("stats") == true,
                        )
                    val audio = params.optBoolean("audio") && archive.audio
                    failure = "无法创建独立书库，请检查新目录与磁盘空间。"
                    val dbFile = File(target, "books.sqlite")
                    emptyBackupDatabase(dbFile)
                    val summary =
                        JSONObject()
                            .put("books", archive.books)
                            .put("audio", audio)
                            .put("settingsOnly", !archive.library)
                    DriverManager.getConnection("jdbc:sqlite:" + dbFile.absolutePath).use { db ->
                        db.createStatement().use {
                            it.execute("PRAGMA trusted_schema=OFF")
                            it.execute("PRAGMA foreign_keys=ON")
                            it.execute("PRAGMA temp_store=FILE")
                        }
                        val art = ChapterArt(db)
                        db.transaction {
                            failure = "书库表格损坏或不是此版本支持的听墨手机备份。"
                            if (!archive.library) db.createMobileTables()
                            archive.rows(target) { input, size ->
                                db.mobileRows(input, size, archive.schema, archive.includeStats)
                            }
                            summary
                                .put("mobileReaderAssets", archive.readerAssets.ids)
                                .put("skippedReaderAssets", archive.readerAssets.skipped)
                            failure = "手机书库的章节、书签或进度不完整。"
                            db.mobileBooks(archive.books)
                            failure = "手机备份的封面或插图校验失败。"
                            db.mobileArt(archive, summary)
                            failure = "台本与书籍关联异常，未发布迁移书库。"
                            db.mobileCues(art, summary)
                            failure = "手机备份的录音文件不完整或空间不足。可取消勾选录音后重试。"
                            db.mobileAudio(archive, audio, target, summary)
                            failure = "角色、词典或净化规则格式无效。"
                            db.mobileProfiles(archive, summary)
                            failure = "手机阅读资源或统计格式无效。"
                            db.mobileState(archive, target, archive.includeStats, summary)
                            failure = "手机备份未写完或存在多余文件。请重新从手机导出。"
                            archive.finish()?.let { summary.put("mobileServiceHints", it) }
                        }
                    }
                    failure = "迁移书库未通过完整性检查。"
                    val snapshot = verifySnapshot(dbFile)
                    require(snapshot.books == archive.books.toLong())
                    require(snapshot.versions.size == summary.getInt("recordings"))
                    summary
                }
            } catch (_: Exception) {
                // Never echo file contents, database values or exception details to the renderer.
                JSONObject().put("error", failure)
            }
        // Windows can use a legacy stdout code page even with -Dfile.encoding=UTF-8.
        PrintWriter(System.out, true, Charsets.UTF_8).println(result)
    }
}
