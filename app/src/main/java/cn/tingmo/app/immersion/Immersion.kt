package cn.tingmo.app

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val Context.immersion: Immersion
    get() {
        val app = applicationContext
        return (app as? TingMo)?.immersiveAudio ?: Immersion(app)
    }

internal data class PackStatus(
    val bytes: Long = 0L,
    val busy: Boolean = false,
    val error: String = "",
    val indexDigest: String? = null,
)

// Individual groups can be removed or replaced. Use the installed indexes, not the last ZIP name.
internal fun Map<SoundPack, PackStatus>.bundleVersion(): String? {
    if (get(SoundPack.MUSIC)?.indexDigest != SCORE_DIGEST) return null
    val ambience = get(SoundPack.AMBIENCE)?.indexDigest
    val effects = get(SoundPack.EFFECTS)?.indexDigest
    return when {
        ambience == AMBIENCE_DIGEST && effects == EFFECT_DIGEST -> "v3"
        ambience == AMBIENCE_DIGEST && effects == REVIEWED_EFFECT_DIGEST -> "v3 扩充前"
        ambience == PRE_REVIEW_AMBIENCE_DIGEST && effects == PRE_REVIEW_EFFECT_DIGEST -> "v3 复听前"
        ambience == PRE_REVIEW_AMBIENCE_DIGEST && effects == PREVIEW_EFFECT_DIGEST -> "v3 试听版"
        ambience == PRE_REVIEW_AMBIENCE_DIGEST && effects == V6_EFFECT_DIGEST -> "v2"
        ambience == LEGACY_AMBIENCE_DIGEST && effects == CURATED_EFFECT_DIGEST -> "v1"
        else -> null
    }
}

internal class Immersion(private val context: Context) {
    // Pack availability and permission to call a model are always device-local.
    private val prefs = context.getSharedPreferences("immersive-sound", Context.MODE_PRIVATE)

    private fun selection(key: String, ids: Set<String>) =
        prefs.getString(key, "")?.takeIf {
            it == "auto" || it in ids || (key == "score" && (extraScore.matches(it) || it.personalMusic()))
        }.orEmpty()

    private fun volume(key: String, fallback: Float) =
        prefs.getFloat(key, fallback).takeIf { it in 0f..1f } ?: fallback

    private fun readSettings() =
        ImmersionSettings(
            selection("scene", sceneIds),
            selection("score", scoreIds),
            volume("sceneLevel", .14f),
            volume("scoreLevel", .08f),
            prefs.getBoolean("effectsEnabled", false),
            volume("effectsLevel", .50f),
            prefs.getBoolean("pureVoice", false),
            prefs.getBoolean("director", false),
            if (prefs.contains("mixAmbience")) prefs.getBoolean("mixAmbience", false) else null,
            prefs.getInt("duck", 0).coerceIn(0, 3),
        )
    private val active = MutableStateFlow(readSettings())
    val settings = active.asStateFlow()
    val nowPlaying = MutableStateFlow(SceneMix())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<Map<SoundPack, PackStatus>>(emptyMap())
    val status = state.asStateFlow()
    private val importing = MutableStateFlow(PackStatus())
    val archiveStatus = importing.asStateFlow()
    private val changes = MutableStateFlow(0)
    val revision = changes.asStateFlow()
    @Volatile private var available = emptyMap<String, File>()
    @Volatile
    var effects: EffectLibrary = EffectLibrary.Empty
        private set

    @Volatile
    var music: ScoreLibrary = ScoreLibrary.Empty
        private set

    private val own = PersonalSounds(context)
    @Volatile var personal: Map<String, PersonalSound> = emptyMap()
        private set
    private val importingSound = MutableStateFlow(PackStatus())
    val soundStatus = importingSound.asStateFlow()
    val director = SoundDirector(context, this, scope)

    fun personalNames(pack: SoundPack) = personal.values.filter { it.pack == pack }
        .associate { it.id to "我的 · ${it.name}" }

    fun hasPersonal(pack: SoundPack) = personal.values.any { it.pack == pack }
    fun songs() = personalNames(SoundPack.MUSIC) + music.names

    @Synchronized
    fun duck(strength: Int) {
        require(strength in 0..3)
        prefs.edit { putInt("duck", strength) }
        active.value = active.value.copy(duck = strength)
    }

    @Synchronized
    fun reload() {
        personal = own.list()
        active.value = readSettings()
        changes.update { it + 1 }
    }

    fun importSound(uri: Uri, music: Boolean) = changePersonal {
        val item = own.import(uri, music)
        personal = personal + (item.id to item)
    }

    fun removeSound(id: String) = changePersonal {
        own.remove(id)
        personal = personal - id
        if (active.value.score == id) select(SoundPack.MUSIC, "")
    }

    @Synchronized
    private fun changePersonal(action: () -> Unit) {
        if (importingSound.value.busy) return
        importingSound.value = PackStatus(busy = true)
        scope.launch {
            importingSound.value = try {
                queue.withLock {
                    synchronized(LocalArchive) { action() }
                    changes.update { it + 1 }
                }
                PackStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PackStatus(error = "操作失败，请检查音频格式、时长和剩余空间")
            }
        }
    }

    @Synchronized
    fun pureVoice(enabled: Boolean) {
        prefs.edit().putBoolean("pureVoice", enabled).apply()
        active.value = active.value.copy(pureVoice = enabled)
    }

    @Synchronized
    fun direct(enabled: Boolean) {
        prefs.edit().putBoolean("director", enabled).apply()
        active.value = active.value.copy(directed = enabled)
    }

    private val store by lazy { SoundFiles(File(context.noBackupFilesDir, "sound-packs")) }
    private val queue = Mutex()

    fun file(id: String) = available[id] ?: personal[id]?.file

    init {
        scope.launch {
            queue.withLock {
                synchronized(LocalArchive) {
                    personal = own.list()
                    if (personal.isNotEmpty()) changes.update { it + 1 }
                }
                // If storage is temporarily unavailable, normal validation retries recovery.
                runCatching { store.recoverImport() }
            }
        }
        for (pack in SoundPack.entries) {
            if (prefs.getBoolean(pack.nameOnDisk, false)) {
                task(pack, "资源校验失败") { check(store.ready(pack)) }
            }
        }
    }

    fun selected(pack: SoundPack) =
        when (pack) {
            SoundPack.AMBIENCE -> active.value.scene
            SoundPack.MUSIC -> active.value.score
            SoundPack.EFFECTS -> if (active.value.effects) "auto" else ""
        }

    @Synchronized
    private fun mixAmbience(enabled: Boolean) {
        prefs.edit().putBoolean("mixAmbience", enabled).apply()
        active.value = active.value.copy(mixAmbience = enabled)
    }

    @Synchronized
    fun switchTrack(pack: SoundPack, enabled: Boolean) {
        if (pack == SoundPack.AMBIENCE) {
            if (effects.loops.isNotEmpty()) mixAmbience(enabled)
            if (file("rain") == null) return
        }
        if (pack == SoundPack.EFFECTS && effects.loops.isNotEmpty()) {
            mixAmbience(active.value.extraLoops || active.value.scene == "auto")
        }
        val key = "last." + pack.nameOnDisk
        if (!enabled) {
            prefs.edit().putString(key, selected(pack)).apply()
            select(pack, "")
        } else {
            val previous = prefs.getString(key, "auto").orEmpty()
            val names = when (pack) {
                SoundPack.MUSIC -> songs()
                SoundPack.AMBIENCE -> installedScenes()
                SoundPack.EFFECTS -> emptyMap()
            }
            select(pack, previous.takeIf { it in names } ?: "auto")
            if (active.value.pureVoice) pureVoice(false)
        }
    }

    fun installedScenes() = sceneNames.filterKeys { file(it) != null }

    @Synchronized
    fun select(pack: SoundPack, id: String) {
        require(id.isEmpty() || id == "auto" || id in pack.tracks ||
            (pack == SoundPack.MUSIC && (id in music.names || personal[id]?.music == true)))
        if (pack == SoundPack.EFFECTS) {
            prefs.edit().putBoolean("effectsEnabled", id == "auto").apply()
            active.value = active.value.copy(effects = id == "auto")
            return
        }
        val music = pack == SoundPack.MUSIC
        if (!music && effects.loops.isNotEmpty()) mixAmbience(id.isNotEmpty())
        prefs.edit().putString(if (music) "score" else "scene", id).apply()
        active.value = if (music) active.value.copy(score = id) else active.value.copy(scene = id)
    }

    @Synchronized
    fun setVolume(pack: SoundPack, value: Float) {
        require(value in 0f..1f)
        if (pack == SoundPack.AMBIENCE && effects.loops.isNotEmpty() &&
            active.value.mixAmbience == null) mixAmbience(active.value.extraLoops || active.value.scene == "auto")
        if (pack == SoundPack.EFFECTS) {
            prefs.edit().putFloat("effectsLevel", value).apply()
            active.value = active.value.copy(effectsVolume = value)
            return
        }
        val music = pack == SoundPack.MUSIC
        prefs.edit().putFloat(if (music) "scoreLevel" else "sceneLevel", value).apply()
        active.value =
            if (music) active.value.copy(scoreVolume = value)
            else active.value.copy(sceneVolume = value)
    }

    @Synchronized
    private fun task(
        pack: SoundPack,
        failure: String,
        deleting: Boolean = false,
        action: () -> Unit,
    ) {
        if (state.value[pack]?.busy == true || importing.value.busy) return
        val last = state.value[pack] ?: PackStatus()
        state.update { it + (pack to last.copy(busy = true, error = "")) }
        scope.launch {
            queue.withLock {
                var result = last
                val keys = when (pack) {
                    SoundPack.EFFECTS -> effects.names.keys
                    SoundPack.MUSIC -> music.names.keys
                    SoundPack.AMBIENCE -> pack.tracks.keys
                }
                try {
                    action()
                    val next = if (deleting) emptyMap() else store.files(pack)
                    val bytes = next.values.sumOf { it.length() }
                    if (pack == SoundPack.EFFECTS) {
                        effects = if (deleting) EffectLibrary.Empty else store.effects()
                        if (deleting) mixAmbience(false)
                    }
                    if (pack == SoundPack.MUSIC) {
                        music = if (deleting) ScoreLibrary.Empty else store.music()
                        val choice = active.value.score
                        if (choice.isNotEmpty() && choice != "auto" && choice !in music.names && !choice.personalMusic())
                            select(pack, if (deleting) "" else "auto")
                    }
                    prefs.edit().putBoolean(pack.nameOnDisk, !deleting).apply()
                    available = (available - keys) + next
                    if (pack == SoundPack.AMBIENCE && active.value.scene in sceneIds &&
                        active.value.scene !in next) select(pack, if (deleting) "" else "auto")
                    changes.update { it + 1 }
                    result = PackStatus(bytes, indexDigest = if (deleting) null else store.indexDigest(pack))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed replacement must leave a valid pack usable. A partial removal
                    // or damaged install must never leave dangling files in the player.
                    if (
                        last.bytes == 0L || !runCatching { store.ready(pack) }.getOrDefault(false)
                    ) {
                        if (pack == SoundPack.EFFECTS) {
                            effects = EffectLibrary.Empty
                            mixAmbience(false)
                        }
                        if (pack == SoundPack.MUSIC) music = ScoreLibrary.Empty
                        available = available - keys
                        changes.update { it + 1 }
                        prefs.edit().remove(pack.nameOnDisk).apply()
                        if (!hasPersonal(pack) && !selected(pack).personalMusic()) select(pack, "")
                        result = PackStatus(error = failure)
                    } else result = last.copy(error = failure)
                } finally {
                    state.update { it + (pack to result) }
                }
            }
        }
    }

    @Synchronized
    private fun installArchive(failure: String, action: () -> Set<SoundPack>) {
        if (importing.value.busy || state.value.values.any { it.busy }) return
        importing.value = PackStatus(busy = true)
        scope.launch {
            queue.withLock {
                try {
                    val groups = action()
                    val files = groups.associateWith { store.files(it) }
                    val nextMusic = if (SoundPack.MUSIC in groups) store.music() else music
                    val nextEffects = if (SoundPack.EFFECTS in groups) store.effects() else effects
                    val old = groups.flatMap {
                        when (it) {
                            SoundPack.MUSIC -> music.names.keys
                            SoundPack.EFFECTS -> effects.names.keys
                            SoundPack.AMBIENCE -> sceneIds
                        }
                    }
                    val next = (available - old.toSet()).toMutableMap()
                    val installed = files.mapValues { (pack, tracks) ->
                        next.putAll(tracks)
                        PackStatus(tracks.values.sumOf { it.length() }, indexDigest = store.indexDigest(pack))
                    }
                    val edit = prefs.edit()
                    for (pack in groups) edit.putBoolean(pack.nameOnDisk, true)
                    edit.apply()
                    music = nextMusic
                    effects = nextEffects
                    available = next
                    val current = active.value
                    if (SoundPack.MUSIC in groups && current.score !in music.names && !current.score.personalMusic() &&
                        current.score !in setOf("", "auto")) select(SoundPack.MUSIC, "auto")
                    if (SoundPack.AMBIENCE in groups && current.scene in sceneIds &&
                        current.scene !in next) select(SoundPack.AMBIENCE, "auto")
                    state.update { it + installed }
                    changes.update { it + 1 }
                    importing.value = PackStatus()
                } catch (e: CancellationException) {
                    importing.value = PackStatus()
                    throw e
                } catch (_: Exception) {
                    importing.value = PackStatus(error = failure)
                }
            }
        }
    }

    fun importArchive(uri: Uri) {
        if (uri.scheme != "content") return
        installArchive("导入失败，请检查 ZIP 文件和可用空间") {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { store.installArchive(it) }
        }
    }

    fun downloadArchive() {
        if (BuildConfig.SOUND_BASE.isEmpty()) return
        installArchive("下载或校验失败，可从 GitHub 下载完整 ZIP 后导入") {
            fetchPack(BuildConfig.SOUND_BASE, null) { store.installArchive(it, bundleOnly = true) }
            SoundPack.entries.toSet()
        }
    }

    fun remove(pack: SoundPack) {
        if (importing.value.busy) return
        if (!selected(pack).personalMusic()) select(pack, "")
        task(pack, "未能移除资源包", deleting = true) { store.remove(pack) }
    }
}
