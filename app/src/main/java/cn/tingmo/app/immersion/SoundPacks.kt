package cn.tingmo.app

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class SoundPack(
    val title: String,
    val nameOnDisk: String,
    val tracks: Map<String, String>,
    val index: String,
    val archive: String,
    private val maxMiB: Int,
    val legacyArchive: String,
) {
    // Keep the original storage and preference keys for users with the previous pack.
    AMBIENCE("环境音", "ambience-v1", sceneNames, AMBIENCE_INDEX,
        "TingMo-ambience-v3.zip", 16, "TingMo-ambience-v2.zip"),
    MUSIC("背景音乐", "music-v1", scoreNames, SCORE_INDEX,
        "TingMo-music-v5.zip", 224, "TingMo-music-v4.zip"),
    EFFECTS("场景与动作", "effects-v1", emptyMap(), EFFECT_INDEX,
        "TingMo-effects-v7.zip", 256, "TingMo-effects-v5.zip");

    val maxBytes get() = maxMiB * 1024L * 1024
}

private const val MAX_INDEX = 512 * 1024L
private const val MAX_TRACK = 10 * 1024 * 1024L
internal const val SOUND_BUNDLE = "TingMo-Immersive-v3.zip"
private const val PREVIEW_BUNDLE_SHA = "83c56e9bb3509b77160228047f7a362236f264e2a2dfbce652a9cdacf58adee9"
private const val PRE_REVIEW_BUNDLE_SHA = "be369984ecb7feafc32eac3ad3d6c0ddf91dde835bc9d5149666d104d6733888"
private const val REVIEWED_BUNDLE_SHA = "e96321de4770b4e7334c3a81ba649de5f3d23f6605f239ee7d892aad5c6fbf9d"
private const val BUNDLE_SHA = "64d84bcb2699f4e0cd5c6ec80c23d9d2cbbafce62b18c94a84e75ff69e868483"
private const val V2_SHA = "0cd228a57541a36278fc2bf5bf7cf7d6b64c61851bc91582adf1740a47f2ba33"
// Same v2 indexes and tracks, before the standalone notice clarified voice-only exports.
private const val EARLY_V2_SHA = "28a2a5352bfc39b5b84ec4bb9ee0ca0457f56fe7b7ebd9e5d4360d2e76682eb4"
private const val LEGACY_BUNDLE_SHA = "3c21baa74a662d832fd986e123fffddbb2118293f24173437d54ecbd137590d5"
private const val MAX_NOTICE = 64 * 1024L
private val bundleLimit = SoundPack.entries.sumOf { it.maxBytes } + MAX_NOTICE + 16384

private fun InputStream.receive(limit: Long, target: OutputStream? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = ByteArray(16384)
    var count = 0L
    while (true) {
        val size = read(bytes)
        if (size == -1) break
        count += size
        require(count <= limit)
        digest.update(bytes, 0, size)
        target?.write(bytes, 0, size)
    }
    return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

// No service headers, API keys, user text, or book identifiers go into a resource request.
internal fun fetchPack(base: String, pack: SoundPack?, accept: (InputStream) -> Unit) {
    val url = (base.trimEnd('/') + "/" + (pack?.archive ?: SOUND_BUNDLE)).toHttpUrl()
    require((url.isHttps || url.host == "127.0.0.1") && url.username.isEmpty() && url.password.isEmpty())
    // Allow slow links for the full library while still failing stalled reads.
    val timeoutSeconds = when (pack) {
        null -> 3600L
        SoundPack.AMBIENCE -> 90L
        else -> 300L
    }
    val client =
        OkHttpClient.Builder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    val request = Request.Builder().url(url).get().build()
    client.newCall(request).execute().use {
        require(it.isSuccessful)
        val body = requireNotNull(it.body)
        require(body.contentLength() <= (pack?.maxBytes ?: bundleLimit))
        accept(body.byteStream())
    }
}

/** Called in a single background queue. The APK pins the allowed contents, not the server. */
internal class SoundFiles(
    private val root: File,
    private val hashes: Map<String, String> = soundHashes,
    private val effectDigest: String = EFFECT_DIGEST,
    private val scoreDigest: String = SCORE_DIGEST,
    private val ambienceDigest: String = AMBIENCE_DIGEST,
    private val bundleDigest: String = BUNDLE_SHA,
) {
    private fun backup(pack: SoundPack) = File(root, pack.nameOnDisk + ".previous")
    private val previous = root.resolveSibling(root.name + ".old")
    private val incoming = root.resolveSibling(root.name + ".incoming")
    private val archiveDownload = root.resolveSibling(root.name + ".import")

    // The live directory is renamed only after every nested pack has passed its normal checks.
    // A crash between the two renames leaves the entire old set available for recovery.
    private fun recover() {
        if (previous.isDirectory) {
            if (!root.exists()) check(previous.renameTo(root))
            else discard(previous)
        }
    }

    // An interrupted first download has no installed-pack preference to trigger a check.
    // Run under the same queue as imports so an in-progress download cannot be removed.
    fun recoverImport() {
        recover()
        archiveDownload.delete()
        discard(incoming)
    }

    private fun discard(directory: File) {
        if (!directory.isDirectory) return
        for (pack in SoundPack.entries) {
            for (suffix in listOf("", ".part", ".previous"))
                clear(pack, File(directory, pack.nameOnDisk + suffix))
            File(directory, pack.nameOnDisk + ".tmp").delete()
        }
        directory.delete()
    }

    private fun folder(pack: SoundPack): File {
        recover()
        val live = File(root, pack.nameOnDisk)
        val old = backup(pack)
        // Recover an interruption between the two renames during an upgrade.
        if (!live.exists() && old.isDirectory) check(old.renameTo(live))
        return live
    }

    private fun readIndex(pack: SoundPack, file: File): String {
        val output = ByteArrayOutputStream()
        val digest = file.inputStream().use { it.receive(MAX_INDEX, output) }
        val accepted = when (pack) {
            SoundPack.EFFECTS -> digest == effectDigest || (effectDigest == EFFECT_DIGEST &&
                digest in setOf(LEGACY_EFFECT_DIGEST, STEREO_EFFECT_DIGEST, STING_EFFECT_DIGEST,
                    EXPANDED_EFFECT_DIGEST, CURATED_EFFECT_DIGEST, V6_EFFECT_DIGEST, PREVIEW_EFFECT_DIGEST,
                    PRE_REVIEW_EFFECT_DIGEST, REVIEWED_EFFECT_DIGEST))
            SoundPack.MUSIC -> digest == scoreDigest ||
                (scoreDigest == SCORE_DIGEST && digest in setOf(LEGACY_SCORE_DIGEST, EXPANDED_SCORE_DIGEST))
            SoundPack.AMBIENCE -> digest == ambienceDigest ||
                (ambienceDigest == AMBIENCE_DIGEST &&
                    digest in setOf(LEGACY_AMBIENCE_DIGEST, PRE_REVIEW_AMBIENCE_DIGEST))
        }
        require(accepted)
        return output.toString("UTF-8")
    }

    fun music(): ScoreLibrary {
        val index = File(folder(SoundPack.MUSIC), SCORE_INDEX)
        if (!index.exists()) return ScoreLibrary.Original
        return ScoreLibrary.parse(readIndex(SoundPack.MUSIC, index))
    }

    fun effects(): EffectLibrary {
        val index = File(folder(SoundPack.EFFECTS), EFFECT_INDEX)
        return EffectLibrary.parse(readIndex(SoundPack.EFFECTS, index))
    }

    // The first ambience and music packs have no index. Only accept their original track sets.
    private fun pins(pack: SoundPack, directory: File): Map<String, String> {
        val file = File(directory, pack.index)
        if (!file.exists()) {
            require(pack != SoundPack.EFFECTS)
            return pack.tracks.keys.intersect(soundHashes.keys).associateWith { requireNotNull(hashes[it]) }
        }
        val index = readIndex(pack, file)
        return when (pack) {
            SoundPack.EFFECTS -> EffectLibrary.parse(index).hashes
            SoundPack.MUSIC -> ScoreLibrary.parse(index).hashes
            SoundPack.AMBIENCE -> {
                val rows = index.lineSequence().filter { it.isNotEmpty() }.toList()
                val pins = rows.associate { row ->
                    val fields = row.split('\t')
                    require(fields.size == 2 && fields[0] in sceneIds && fields[1].length == 64)
                    fields[0] to fields[1]
                }
                require(rows.size == pins.size && pins.keys == sceneIds)
                pins
            }
        }
    }

    fun files(pack: SoundPack): Map<String, File> {
        val live = folder(pack)
        return pins(pack, live).keys.associateWith { File(live, "$it.mp3") }
    }

    fun indexDigest(pack: SoundPack): String? {
        val index = File(folder(pack), pack.index)
        return if (index.isFile) index.inputStream().use { it.receive(MAX_INDEX) } else null
    }

    fun ready(pack: SoundPack): Boolean {
        val live = folder(pack)
        if (!live.isDirectory) return false
        val verified = runCatching { pins(pack, live) }.getOrNull() ?: return false
        return verified.all { (id, hash) ->
            val file = File(live, "$id.mp3")
            file.isFile &&
                file.length() in 1..MAX_TRACK &&
                file.inputStream().use { it.receive(MAX_TRACK) } == hash
        }
    }

    private fun clear(pack: SoundPack, directory: File) {
        File(directory, pack.index).delete()
        if (pack == SoundPack.MUSIC) {
            for (file in directory.listFiles().orEmpty()) {
                if (file.extension == "mp3" && extraScore.matches(file.nameWithoutExtension))
                    file.delete()
            }
        }
        if (pack == SoundPack.EFFECTS) {
            for (file in directory.listFiles().orEmpty()) {
                if (file.isFile && file.extension == "mp3" && isExtra(file.nameWithoutExtension))
                    file.delete()
            }
        }
        for (id in pack.tracks.keys) File(directory, "$id.mp3").delete()
        directory.delete()
    }

    fun remove(pack: SoundPack) {
        val live = folder(pack)
        clear(pack, backup(pack))
        clear(pack, live)
        check(!live.exists() && !backup(pack).exists())
    }

    /** One picker accepts the full library as well as individual archives from older versions. */
    fun installArchive(source: InputStream, bundleOnly: Boolean = false): Set<SoundPack> {
        recover()
        try {
            val digest = archiveDownload.outputStream().buffered().use { source.receive(bundleLimit, it) }
            // A release download must match this APK. Only the file picker accepts older bundles.
            if (bundleOnly) require(digest == bundleDigest)
            val legacy = bundleDigest == BUNDLE_SHA && digest == LEGACY_BUNDLE_SHA
            val version2 = bundleDigest == BUNDLE_SHA && (digest == V2_SHA || digest == EARLY_V2_SHA)
            val previousV3 = bundleDigest == BUNDLE_SHA &&
                digest in setOf(PREVIEW_BUNDLE_SHA, PRE_REVIEW_BUNDLE_SHA, REVIEWED_BUNDLE_SHA)
            if (digest != bundleDigest && !legacy && !version2 && !previousV3) {
                val first = ZipInputStream(archiveDownload.inputStream().buffered()).use { it.nextEntry?.name }
                val pack = SoundPack.entries.singleOrNull { group ->
                    first == group.index || group.tracks.keys.any { first == "$it.mp3" }
                }
                requireNotNull(pack)
                archiveDownload.inputStream().use { install(pack, it) }
                return setOf(pack)
            }
            discard(incoming)
            check(incoming.mkdir())
            val next = SoundFiles(incoming, hashes, effectDigest, scoreDigest, ambienceDigest)
            ZipInputStream(archiveDownload.inputStream().buffered()).use { archive ->
                for (pack in SoundPack.entries) {
                    val name = when {
                        legacy -> pack.legacyArchive
                        version2 && pack == SoundPack.EFFECTS -> "TingMo-effects-v6.zip"
                        else -> pack.archive
                    }
                    require(archive.nextEntry?.name == name)
                    next.install(pack, archive)
                }
                // v1 ended after the three packs. v2 ships the terms with the download.
                if (!legacy) {
                    require(archive.nextEntry?.name == "AUDIO-LICENSE.md")
                    require(archive.read() != -1)
                    archive.receive(MAX_NOTICE - 1)
                }
                require(archive.nextEntry == null)
            }
            if (root.exists()) check(!previous.exists() && root.renameTo(previous))
            if (!incoming.renameTo(root)) {
                recover()
                error("Sound library replacement failed")
            }
            discard(previous)
            return SoundPack.entries.toSet()
        } finally {
            archiveDownload.delete()
            discard(incoming)
        }
    }

    fun install(pack: SoundPack, source: InputStream) {
        val live = folder(pack)
        val staging = File(root, pack.nameOnDisk + ".part")
        val download = File(root, pack.nameOnDisk + ".tmp")
        clear(pack, staging)
        check(staging.mkdirs())
        try {
            download.outputStream().use { source.receive(pack.maxBytes, it) }
            var credits = false
            ZipInputStream(download.inputStream().buffered()).use { archive ->
                var first = archive.nextEntry
                if (first?.name == pack.index) {
                    File(staging, pack.index).outputStream().use { archive.receive(MAX_INDEX, it) }
                    first = null
                }
                val pins = pins(pack, staging)
                val missing = pins.keys.map { "$it.mp3" }.toMutableSet()
                while (true) {
                    val entry = first ?: archive.nextEntry ?: break
                    first = null
                    if (entry.name == "CREDITS.md" && !credits) {
                        credits = true
                        archive.receive(if (pack == SoundPack.EFFECTS) 131072 else 65536)
                        continue
                    }
                    require(!entry.isDirectory && missing.remove(entry.name))
                    val file = File(staging, entry.name)
                    val hash = file.outputStream().use { archive.receive(MAX_TRACK, it) }
                    require(hash == pins[file.nameWithoutExtension])
                }
                require(missing.isEmpty())
            }
            if (live.exists() && ready(pack)) {
                val installed = File(live, pack.index)
                val incoming = File(staging, pack.index)
                if (!installed.exists() && !incoming.exists()) return
                if (installed.exists() && incoming.exists() &&
                    installed.readBytes().contentEquals(incoming.readBytes())) return
            }
            val old = backup(pack)
            clear(pack, old)
            if (live.exists()) check(live.renameTo(old))
            if (!staging.renameTo(live)) {
                if (old.exists()) check(old.renameTo(live))
                error("Pack installation failed")
            }
            clear(pack, old)
        } finally {
            download.delete()
            clear(pack, staging)
        }
    }
}
