package cn.tingmo.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal const val PERSONAL_FOLDER = "personal-sounds"
internal val personalKey = Regex("usr_[ms]_[a-f0-9]{64}")
internal fun String.personalMusic() = startsWith("usr_m_") && personalKey.matches(this)
internal fun String.personalShot() = startsWith("usr_s_") && personalKey.matches(this)

internal data class PersonalSound(val id: String, val name: String, val file: File) {
    val music get() = id.personalMusic()
    val kind get() = if (music) "music" else "shots"
    val pack get() = if (music) SoundPack.MUSIC else SoundPack.EFFECTS
}

internal fun personalTitle(name: String) = name.substringAfterLast('/').substringAfterLast('\\')
    .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.trim().take(64).ifEmpty { "本地声音" }

internal fun soundDigest(file: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val bytes = ByteArray(65536)
        while (true) {
            val n = input.read(bytes)
            if (n < 0) break
            hash.update(bytes, 0, n)
        }
    }
    return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

/** User assets are never merged into provider prompts or official pack fingerprints. */
internal class PersonalSounds(private val context: Context) {
    val root = File(context.noBackupFilesDir, PERSONAL_FOLDER)
    fun list(): Map<String, PersonalSound> = buildMap {
        for (file in root.listFiles().orEmpty().sortedBy { it.name }) {
            val key = file.nameWithoutExtension
            if (file.extension != "wav" || !personalKey.matches(key) || !file.isFile) continue
            val label = File(root, "$key.txt")
            if (label.length() !in 1..512) continue
            val name = runCatching { personalTitle(label.readText()) }.getOrNull() ?: continue
            put(key, PersonalSound(key, name, file))
        }
    }

    fun import(uri: Uri, music: Boolean): PersonalSound {
        require(uri.scheme == "content")
        val resolver = context.contentResolver
        val column = OpenableColumns.DISPLAY_NAME
        val name = resolver.query(uri, arrayOf(column), null, null, null)?.use {
            val index = it.getColumnIndex(column)
            if (index >= 0 && it.moveToFirst()) it.getString(index) else null
        } ?: "本地声音"
        return requireNotNull(resolver.openInputStream(uri)).use {
            add(it, name.substringBeforeLast('.'), music)
        }
    }

    fun add(input: InputStream, name: String, music: Boolean): PersonalSound {
        check(root.isDirectory || root.mkdirs())
        val raw = File.createTempFile("source-", ".tmp", context.cacheDir)
        try {
            raw.outputStream().buffered().use { output ->
                val chunk = ByteArray(65536)
                var size = 0L
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    size += n
                    require(size <= 64L * 1024 * 1024)
                    output.write(chunk, 0, n)
                }
            }
            val wav = File.createTempFile("sound-", ".tmp", root)
            try {
                ArchiveAudio.importSound(raw, wav, if (music) 600 else 60)
                val key = (if (music) "usr_m_" else "usr_s_") + soundDigest(wav)
                val target = File(root, "$key.wav")
                val label = AtomicFile(File(root, "$key.txt"))
                val title = personalTitle(name)
                if (!target.isFile) check(wav.renameTo(target))
                val output = label.startWrite()
                try {
                    output.write(title.toByteArray())
                    label.finishWrite(output)
                } catch (e: Exception) {
                    label.failWrite(output)
                    throw e
                }
                return PersonalSound(key, title, target)
            } finally { wav.delete() }
        } finally { raw.delete() }
    }

    fun remove(id: String) {
        require(personalKey.matches(id))
        val file = File(root, "$id.wav")
        check(!file.exists() || file.delete())
        AtomicFile(File(root, "$id.txt")).delete()
    }
}
