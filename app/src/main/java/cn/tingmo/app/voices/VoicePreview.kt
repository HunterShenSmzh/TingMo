package cn.tingmo.app

import android.net.Uri
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.*

// Never re-design a voice to audition it. Refresh only its signed resources, and ignore
// partial keyword matches. Download/playback failure must not change a binding.
internal suspend fun previewPrivateVoice(
    voice: Voice,
    refresh: suspend (String) -> Voice?,
    local: suspend () -> Boolean = { false },
    play: suspend (String) -> Boolean,
): Boolean {
    require(voice.personal)
    suspend fun tryLinks(entry: Voice): Boolean {
        for (url in (listOf(entry.sample) + entry.alternateSamples).distinct()) {
            if (url.startsWith("https://") && play(url)) return true
        }
        return false
    }
    if (tryLinks(voice) || local()) return true
    val fresh =
        refresh(voice.id)?.takeIf { it.personal && it.id == voice.id }
            ?: error("当前 MOSS 账号下没有找到这个音色，请刷新私有音色列表")
    if (tryLinks(fresh)) return true
    check(fresh.available) { "音色暂不可用 · ${fresh.privateDetail()}" }
    return false
}

private const val VOICE_CHECK_LINE = "你好，今天的故事从这里开始。"

internal fun voiceCheckRequest(id: String) =
    MossSpeech.render(Cue(1, VOICE_CHECK_LINE, NARRATOR), id, Options())

internal class VoicePreview(private val vm: Reader, private val scope: CoroutineScope) {
    private var job: Job? = null
    private val samples =
        object : android.util.LruCache<String, ByteArray>(4 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ByteArray) = value.size
        }
    var current by mutableStateOf("")
        private set

    var message by mutableStateOf("")
        private set

    var offer by mutableStateOf<Voice?>(null)
        private set

    fun stop() {
        job?.cancel()
        job = null
        current = ""
        message = ""
        offer = null
    }

    private fun toggle(id: String, action: suspend () -> Unit) {
        val playing = id == current
        stop()
        if (playing) return
        vm.app.deck?.pause()
        current = id
        job = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.userMessage()
            } finally {
                if (isActive) current = ""
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun play(
        url: String = "",
        bytes: ByteArray? = null,
        local: Recording? = null,
    ): Boolean {
        val data =
            if (url.startsWith("https://")) {
                try {
                    withTimeoutOrNull(12_000) { vm.app.api.sampleAudio(url) } ?: return false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return false
                }
            } else bytes
        val player =
            ExoPlayer.Builder(vm.app)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                        .build(),
                    true,
                )
                .setUsePlatformDiagnostics(false)
                .setHandleAudioBecomingNoisy(true)
                .build()
        val prepared = CompletableDeferred<Boolean>()
        val finished = CompletableDeferred<Boolean>()
        try {
            player.addListener(
                object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) prepared.complete(true)
                        if (playbackState == Player.STATE_ENDED) finished.complete(true)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        prepared.complete(false)
                        finished.complete(false)
                    }
                }
            )
            when {
                data != null -> {
                    val source =
                        ProgressiveMediaSource.Factory(
                                DataSource.Factory { ByteArrayDataSource(data) }
                            )
                            .createMediaSource(MediaItem.fromUri("memory:///voice-sample"))
                    player.setMediaSource(source)
                }
                local != null -> player.setMediaSource(
                    ProgressiveMediaSource.Factory(DataSource.Factory { RecordingSource(local) })
                        .createMediaSource(MediaItem.fromUri(Uri.fromFile(local.file)))
                )
                url.startsWith("content://") ->
                    player.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
                else -> return false
            }
            player.prepare()
            if (withTimeoutOrNull(12_000) { prepared.await() } != true) return false
            player.play()
            return finished.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } finally {
            player.release()
        }
    }

    fun listen(url: String) =
        toggle(url) {
            check(play(url)) { "无法播放试听音频，请检查文件或重新获取试听链接" }
        }

    fun listen(id: String, sample: VoiceSample) =
        toggle(id) { check(play(bytes = sample.bytes)) { "无法播放候选样音" } }

    fun listen(v: Voice) =
        toggle(v.id) {
            if (!v.personal) {
                check(play(v.sample)) { "试听链接不可用，请在设置中同步公用音色" }
                return@toggle
            }
            val key = vm.options.moss
            val saved = samples.get(v.id)
            if (saved != null) {
                check(play(bytes = saved)) { "本机无法播放这段音频" }
                return@toggle
            }
            val played =
                previewPrivateVoice(
                    v,
                    local = {
                        val clip = vm.io { vm.db.privateVoiceClip(key, v.id) }
                        if (clip == null) false
                        else {
                            message = "正在试听「${v.name}」的本机录音"
                            try {
                                play(local = clip)
                            } finally {
                                message = ""
                            }
                        }
                    },
                    refresh = { id ->
                        message = "正在获取「${v.name}」的新试听链接…"
                        val refreshed = vm.io {
                            vm.app.api
                                .voices(key, true, keyword = id)
                                .firstOrNull { it.id == id }
                                ?.also { vm.db.refreshPrivateSample(key, it) }
                        }
                        message = ""
                        refreshed
                    },
                    play = { play(it) },
                )
            if (!played) offer = v
        }

    fun generate(v: Voice, request: SpeechRequest, cost: Charge) {
        if (vm.working) {
            stop()
            message = "请先暂停制作，再生成试听"
            return
        }
        val key = vm.options.moss
        val book = vm.data.book?.id ?: 0L
        toggle(v.id) {
            message = "正在生成试听…"
            val data = vm.io {
                vm.app.api.audio(request.body, key, timeoutSeconds = vm.options.ttsTimeoutSeconds)
                    .also { vm.db.spend(book, cost) }
            }
            samples.put(v.id, data)
            message = ""
            check(play(bytes = data)) { "已生成试听，本机播放失败" }
        }
    }
}

@Composable
internal fun rememberVoicePreview(vm: Reader): VoicePreview {
    val scope = rememberCoroutineScope()
    val controller = remember(vm, vm.options.moss) { VoicePreview(vm, scope) }
    DisposableEffect(controller) { onDispose { controller.stop() } }
    controller.offer?.let { v ->
        val request = voiceCheckRequest(v.id)
        val cost = MossSpeech.charge(request.characters, prices = vm.options.prices)
        Confirm(
            "没有可播放的样音",
            "可用「${v.name}」朗读一句固定文本。\n\n“$VOICE_CHECK_LINE”\n\n将调用 MOSS 语音合成，预计 ${cost.high.yuan()}，不会创建新音色。取消不计费。",
            "生成试听",
            controller::stop,
        ) {
            controller.generate(v, request, cost)
        }
    }
    return controller
}
