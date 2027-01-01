package cn.tingmo.app

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONObject

/** Only constructed, allowlisted paths enter the same staging journal as the library. */
internal object SoundArchive {
    fun owns(path: String) = path == PERSONAL_FOLDER || PlanSource.entries.any { it.folder == path }
    fun live(context: Context, path: String) =
        File(if (owns(path)) context.noBackupFilesDir else context.filesDir, path)

    private val key = Regex("[a-f0-9]{64}")

    fun collect(context: Context, db: Library, spec: ArchiveSpec): JSONObject {
        val index = JSONObject()
        val files = ChapterSoundPlans(context.noBackupFilesDir)
        val catalog = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, false)
        if (spec.plans) for (source in PlanSource.entries) {
            val ids = JSONArray()
            for (file in live(context, source.folder).listFiles().orEmpty()) {
                if (file.extension != "json") continue
                val id = file.nameWithoutExtension.toLongOrNull() ?: continue
                val chapter = db.chapter(id) ?: continue
                if (!chapter.scripted) continue
                val plan = read(file)
                val decoded = requireNotNull(DirectorPlan.decode(plan, plan.getString("key")))
                if (decoded.events.any { it.line !in 0 until chapter.total }) continue
                // Old files may be left behind after a reset. Only carry valid manual edits.
                if (source == PlanSource.MANUAL) {
                    val hash = files.key(chapter, db.lines(id), catalog, source)
                    if (hash != plan.getString("key")) continue
                }
                ids.put(id)
            }
            index.put(source.folder, ids)
        }
        if (spec.personal) index.put(PERSONAL_FOLDER, JSONArray(PersonalSounds(context).list().keys.toList()))
        return index
    }

    fun entries(index: JSONObject, spec: ArchiveSpec, add: (String, Int) -> Unit) {
        val seen = HashSet<String>()
        if (spec.plans) for (source in PlanSource.entries) {
            val ids = index.getJSONArray(source.folder)
            for (i in 0 until ids.length()) {
                val id = ids.getLong(i)
                val path = "${source.folder}/$id.json"
                require(id > 0 && seen.add(path))
                add(path, 524288)
            }
        }
        if (spec.personal) {
            val ids = index.getJSONArray(PERSONAL_FOLDER)
            for (i in 0 until ids.length()) {
                val id = ids.getString(i)
                require(personalKey.matches(id) && seen.add(id))
                add("$PERSONAL_FOLDER/$id.txt", 512)
                add("$PERSONAL_FOLDER/$id.wav", 44 + 96000 * if (id.personalMusic()) 600 else 60)
            }
        }
    }

    private fun read(file: File): JSONObject {
        require(file.length() in 1..524288)
        return JSONObject(file.readText())
    }

    fun verify(db: Library, file: File) {
        val id = file.nameWithoutExtension
        when (file.extension) {
            "txt" -> {
                val label = file.readText()
                require(label == personalTitle(label))
            }
            "wav" -> {
                require(id.endsWith(soundDigest(file)))
                val header = ByteArray(44)
                file.inputStream().buffered().use { java.io.DataInputStream(it).readFully(header) }
                val n = file.length() - 44
                require(n >= 4800 && n % 2 == 0L)
                val expected = Pcm(ArchiveAudio.RATE, ByteArray(0), 0).wav()
                ByteBuffer.wrap(expected).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(4, (n + 36).toInt()).putInt(40, n.toInt())
                require(header.contentEquals(expected)) { "个人素材格式异常" }
            }
            "json" -> {
                val ch = requireNotNull(db.chapter(id.toLong()))
                require(ch.scripted)
                val json = read(file)
                val digest = json.getString("key")
                require(key.matches(digest))
                val plan = requireNotNull(DirectorPlan.decode(json, digest))
                for (event in plan.events) {
                    val valid = when (event.kind) {
                        "music" -> event.id in scoreIds || extraScore.matches(event.id) || event.id.personalMusic()
                        "beds" -> event.id in sceneIds || effectId.matches(event.id)
                        "shots" -> event.id.personalShot() || effectId.matches(event.id)
                        "stings" -> effectId.matches(event.id)
                        else -> false
                    }
                    require(valid && event.line in 0 until ch.total && event.who in 0..ch.total &&
                        event.fraction in 0.0..1.0 &&
                        event.offset in -1500L..1500L && event.span in 0L..3600000L && event.depth in 1..4)
                }
                // Re-encode just the portable metadata, without extra fields from the ZIP.
                file.writeText(plan.encode(digest))
            }
            else -> error("备份中的音效格式有误")
        }
    }
}
