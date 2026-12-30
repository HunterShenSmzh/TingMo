package cn.tingmo.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import kotlinx.coroutines.*

internal data class EngineChoice(val id: String, val label: String)

@Suppress("DEPRECATION")
internal fun systemEngines(context: Context): List<EngineChoice> {
    val pm = context.packageManager
    val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
    return pm.queryIntentServices(intent, 0)
        .mapNotNull { resolved ->
            val pkg = resolved.serviceInfo?.packageName ?: return@mapNotNull null
            EngineChoice(pkg, resolved.loadLabel(pm)?.toString() ?: pkg)
        }
        .distinctBy { it.id }
        .sortedBy { it.label }
}

private suspend fun openSystem(context: Context, pkg: String, timeoutSeconds: Int = 0): TextToSpeech {
    if (pkg.isNotEmpty())
        check(withContext(Dispatchers.IO) { systemEngines(context).any { it.id == pkg } }) {
            "选中的系统引擎已不可用，请重新选择"
        }
    val ready = CompletableDeferred<Int>()
    val listener = TextToSpeech.OnInitListener { ready.complete(it) }
    val tts =
        if (pkg.isEmpty()) TextToSpeech(context, listener) else TextToSpeech(context, listener, pkg)
    try {
        val limit = timeoutSeconds.takeIf { it > 0 } ?: 15
        check(withTimeoutOrNull(limit * 1000L) { ready.await() } == TextToSpeech.SUCCESS) {
            "未能连接系统朗读引擎，请确认手机已安装并启用文字转语音服务"
        }
        return tts
    } catch (e: Exception) {
        tts.shutdown()
        throw e
    }
}

internal suspend fun systemVoices(
    context: Context,
    pkg: String,
    language: String,
): List<EngineChoice> {
    val tts = openSystem(context, pkg)
    try {
        return withContext(Dispatchers.IO) {
            val target = Locale.forLanguageTag(language)
            tts.voices
                .orEmpty()
                .filter { it.locale.language == target.language }
                .sortedWith(
                    compareBy(
                        { it.locale != target },
                        { it.isNetworkConnectionRequired },
                        { it.name },
                    )
                )
                .map { v ->
                    val note = if (v.isNetworkConnectionRequired) "需联网" else "本机"
                    EngineChoice(v.name, "${v.name} · ${v.locale.toLanguageTag()} · $note")
                }
        }
    } finally {
        tts.shutdown()
    }
}

internal suspend fun initSystem(context: Context, cfg: EngineConfig, timeoutSeconds: Int = 0): TextToSpeech {
    val tts = openSystem(context, cfg.engine, timeoutSeconds)
    try {
        withContext(Dispatchers.IO) {
            val language = Locale.forLanguageTag(cfg.language)
            if (cfg.voice.isBlank()) {
                check(tts.setLanguage(language) >= 0) { "当前引擎没有该语种，请安装对应语音包或切换语种" }
            } else {
                val voice =
                    checkNotNull(tts.voices?.firstOrNull { it.name == cfg.voice }) {
                        "原音色已不可用，请在设置中重新选择"
                    }
                check(tts.setVoice(voice) == TextToSpeech.SUCCESS) { "该音色加载失败，请检查语音包" }
            }
            check(
                tts.setSpeechRate(cfg.speed) == TextToSpeech.SUCCESS &&
                    tts.setPitch(cfg.pitch) == TextToSpeech.SUCCESS
            ) {
                "该引擎不支持指定语速或音高"
            }
        }
        return tts
    } catch (e: Exception) {
        tts.shutdown()
        throw e
    }
}

/**
 * A single in-flight utterance per instance. Rendering locally enables sample-accurate
 * pause/resume.
 */
internal suspend fun systemSynthesis(tts: TextToSpeech, text: String, target: File, timeoutSeconds: Int = 0) {
    val result = CompletableDeferred<Int>()
    val uid = target.name
    tts.setOnUtteranceProgressListener(
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                if (utteranceId == uid) result.complete(TextToSpeech.SUCCESS)
            }

            @Deprecated("Android callback")
            override fun onError(utteranceId: String?) {
                if (utteranceId == uid) result.complete(TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == uid) result.complete(errorCode)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == uid) result.complete(TextToSpeech.ERROR)
            }
        }
    )
    val start = tts.synthesizeToFile(text, Bundle(), target, uid)
    check(start == TextToSpeech.SUCCESS) { "系统引擎未接受朗读请求，请检查语音数据或尝试切换引擎" }
    val limit = timeoutSeconds.takeIf { it > 0 } ?: 120
    val outcome = withTimeoutOrNull(limit * 1000L) { result.await() }
        ?: error("系统朗读超时，可在「服务 → 语音合成」延长请求超时")
    check(outcome == TextToSpeech.SUCCESS && target.length() > 0) {
        when (outcome) {
            TextToSpeech.ERROR_NETWORK,
            TextToSpeech.ERROR_NETWORK_TIMEOUT -> "当前音色需要网络连接，请检查网络或换用本机音色"
            TextToSpeech.ERROR_NOT_INSTALLED_YET -> "系统语音包尚未安装完成"
            TextToSpeech.ERROR_OUTPUT -> "无法写入语音临时文件，请检查存储空间"
            else -> "系统引擎合成失败，请尝试其他音色或调短分段"
        }
    }
}
