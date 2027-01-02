package cn.tingmo.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import org.sqlite.SQLiteConfig

internal data class LibrarySnapshot(val versions: List<String>, val books: Long)

/** Private bridge operations. Paths are native selections, never untrusted archive entries. */
internal fun Connection.snapshot(target: File, audio: Boolean): LibrarySnapshot {
    val path = target.toPath()
    require(path.isAbsolute && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
        "请为备份选择新的书库文件"
    }
    // Start with a clean schema. A raw database copy followed by DELETE could expose
    // live permissions or private paths in free pages, journals or interrupted copies.
    emptyBackupDatabase(target)
    try {
        prepareStatement("ATTACH DATABASE ? AS portable").use {
            it.setString(1, target.absolutePath)
            it.execute()
        }
        try {
            transaction {
                createStatement().use { s ->
                    val tables = s.verifySchema()
                    for ((name, columns) in coreTables + extensionTables) {
                        if (name !in tables || name in privateTables) continue
                        if (!audio && name in audioTables) continue
                        val insert =
                            if (name == "recording_scripts") "$columns,routing" else columns
                        val select =
                            if (!audio && name in setOf("listening", "listen_history"))
                                columns.split(',').joinToString(",") {
                                    when (it) {
                                        "ms" -> "0"
                                        "version" -> "NULL"
                                        else -> it
                                    }
                                }
                            else if (!audio && name == "cue_delivery") "book,chapter,cue,spec,0"
                            else insert
                        s.executeUpdate(
                            "INSERT INTO portable.$name($insert) SELECT $select FROM main.$name"
                        )
                    }
                    // Never copy the raw source tables. Preserve only complete public associations.
                    if ("source_books" in tables && "source_entries" in tables)
                        copySourceLinks(mobile = false)
                }
                copyBookState()
            }
        } finally {
            createStatement().use { it.execute("DETACH DATABASE portable") }
        }
        return verifySnapshot(target)
    } catch (e: Exception) {
        Files.deleteIfExists(path)
        throw e
    }
}

private val privateTables =
    setOf("settings", "desktop_state", "source_books", "source_entries", "shelf_original")
private val audioTables = setOf("cue_recordings", "recording_scripts", "recording_lengths", "cue_audio_drafts")

private val coreTables =
    mapOf(
        "books" to "id,title,format,fingerprint",
        "chapters" to "book,num,title,body",
        "workspace" to "id,book",
        "reading" to "book,chapter,visited",
        "positions" to "book,chapter,offset,units",
        "settings" to "id,data",
        "bookmarks" to "book,chapter,offset,label",
        "cues" to "book,chapter,id,start,end,role,mood,pause,checked,speech",
    )

private val extensionTables =
    mapOf(
        "book_images" to "book,slot,image",
        "desktop_state" to "name,data",
        "text_sources" to "book,part,raw",
        "shelf_original" to "book,path,stamp,hash,fingerprint,ambiguous",
        "chapter_types" to "book,chapter,kind",
        "source_books" to "book,host,link,title,author",
        "source_entries" to "book,chapter,link",
        "chapter_art" to "book,chapter,seq,anchor,width,kind,target,label,plate",
        "inline_images" to "book,id,image,w,h",
        "inline_notes" to "book,id,note",
        "cue_recordings" to "book,chapter,cue,current,previous",
        "cue_audio_drafts" to "book,chapter,cue,source,rendered",
        "cue_reviews" to "book,chapter,cue,signature",
        "sound_plans" to "book,chapter,data,summary",
        "cue_delivery" to "book,chapter,cue,spec,pending",
        "recording_scripts" to "book,chapter,cue,version,role,mood,pause,checked,speech",
        "book_details" to "book,author,group_name,series,volume,pinned,hidden",
        "shelf_groups" to "id,name",
        "shelf_members" to "book,grp",
        "shelf_descriptions" to "book,description",
        "studio_positions" to "seq,book,chapter,cue",
        "listening" to "book,chapter,cue,ms,offset,version,updated",
        "listen_history" to "seq,book,chapter,cue,ms,offset,version,updated",
        "cue_flags" to "book,chapter,cue,note,updated",
        "bookmark_notes" to "book,chapter,offset,note",
        "recording_lengths" to "version,ms",
    )

/**
 * Validation must not migrate a backup, create sidecars, load extensions or run foreign triggers.
 */
internal fun verifySnapshot(file: File): LibrarySnapshot {
    val path = file.toPath()
    require(
        path.isAbsolute && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && file.length() > 0
    ) {
        "找不到有效的备份书库"
    }
    val config =
        SQLiteConfig().apply {
            setReadOnly(true)
            enableLoadExtension(false)
        }
    try {
        val url = "jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro&immutable=1"
        return config.createConnection(url).use { db ->
            db.createStatement().use { s ->
                s.execute("PRAGMA query_only=ON")
                s.execute("PRAGMA trusted_schema=OFF")
                require(
                    s.executeQuery("PRAGMA user_version").use { it.next() && it.getInt(1) == 2 }
                ) {
                    "不兼容的桌面书库版本"
                }
                val tables = s.verifySchema()
                if ("shelf_original" in tables)
                    require(
                        s.executeQuery("SELECT 1 FROM shelf_original LIMIT 1").use { !it.next() }
                    ) {
                        "备份不能携带原文件操作权限"
                    }
                if ("desktop_state" in tables) {
                    require(
                        s.executeQuery(
                                "SELECT 1 FROM desktop_state WHERE name IN ('production','continuous') LIMIT 1"
                            )
                            .use { !it.next() }
                    ) {
                        "备份含有不可迁移的自动任务或授权"
                    }
                }
                require(
                    s.executeQuery("PRAGMA quick_check(1)").use {
                        it.next() && it.getString(1) == "ok"
                    }
                ) {
                    "备份书库损坏"
                }
                require(s.executeQuery("PRAGMA foreign_key_check").use { !it.next() }) {
                    "备份书库存在无效关联"
                }
                val count =
                    s.executeQuery("SELECT count(*) FROM books").use {
                        it.next()
                        it.getLong(1)
                    }
                val versions = mutableListOf<String>()
                if ("cue_recordings" in tables) {
                    s.executeQuery(
                            """SELECT current FROM cue_recordings UNION
                           SELECT previous FROM cue_recordings WHERE previous IS NOT NULL"""
                        )
                        .use { r ->
                            while (r.next()) {
                                val value = r.getString(1)
                                require(value != null && recordingVersion.matches(value)) {
                                    "备份包含无效的录音版本"
                                }
                                versions += value
                            }
                        }
                }
                if ("cue_audio_drafts" in tables) {
                    // Old schema-2 backups need not contain the optional draft table.
                    versions += db.draftVersions(null)
                }
                LibrarySnapshot(versions.distinct().sorted(), count)
            }
        }
    } catch (_: SQLException) {
        throw IllegalArgumentException("备份书库不完整或格式不兼容")
    }
}

private fun Statement.verifySchema(): Set<String> {
    require(
        executeQuery("SELECT 1 FROM sqlite_schema WHERE type IN ('trigger','view') LIMIT 1").use {
            !it.next()
        }
    ) {
        "备份书库包含不支持的对象"
    }
    val tables = mutableSetOf<String>()
    executeQuery("PRAGMA main.table_list").use {
        while (it.next()) {
            require(it.getString("type") == "table") { "备份书库包含不支持的表" }
            tables += it.getString("name")
        }
    }
    require(tables.containsAll(coreTables.keys)) { "备份书库缺少必要的数据表" }
    for ((name, columns) in coreTables + extensionTables) {
        if (name in tables) executeQuery("SELECT $columns FROM $name LIMIT 0").close()
    }
    return tables
}
