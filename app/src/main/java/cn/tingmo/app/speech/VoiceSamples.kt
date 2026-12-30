package cn.tingmo.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Use the same budget and ledger as the chapter, even when the sample provider differs. */
internal suspend fun <T> Options.meterSample(cost: Charge, call: suspend () -> T): T {
    check((allowance?.cap ?: 0.0) == 0.0 || !cost.incomplete) { "先设置制样费率或汇率" }
    val hold = allowance?.reserve(cost.high)
    val result = try {
        call()
    } catch (e: Exception) {
        if (hold != null && e.notSubmitted()) allowance?.settle(hold, 0.0)
        throw e
    }
    if (hold != null) allowance?.settle(hold, cost.high)
    sampleReceipt?.invoke(cost)
    return result
}

/** An explicit Hub source searches only that Hub, independently of the reader. */
internal suspend fun autoHubSample(
    context: Context, cfg: Options, actor: Actor, language: String, used: Set<String>,
): GeneratedSample {
    val address = cfg.samples.address(cfg)
    val hub = AudioCppHub(address)
    val ready = hub.instances().map { it.modelId }.toSet()
    val preferred = cfg.samples.hubModel
    val candidates = (listOf(preferred) + helperModels + listOf("irodori_tts", "supertonic"))
        .distinct().filter { it in ready && (it != "irodori_tts" || language == "Japanese") }
    var failure: Exception? = null
    for (id in candidates) {
        currentCoroutineContext().ensureActive()
        try {
            return hubSample(context, cfg.copy(hub = HubSettings(address = address)), id, actor, language, used)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failure = e
        }
    }
    throw IllegalStateException("AudioCppHub 没有可用的制样模型", failure)
}

internal suspend fun hubSample(
    context: Context, cfg: Options, modelId: String, actor: Actor, language: String, used: Set<String>,
    speaker: String = "", words: String = stockVoiceSample(language, actor.name == NARRATOR),
): GeneratedSample {
    val settings = HubSettings(address = cfg.hub.address).switchModel(modelId)
    val model = settings.model
    val selected = speaker.ifBlank {
        if (model.voices.isEmpty()) "" else model.voices.firstOrNull { "preset:$it" !in used }
            ?: error("没有可用预置音色")
    }
    val candidate = (0 until voiceVariations).firstNotNullOfOrNull { n ->
        val seed = (actor.name.hashCode() + n) and Int.MAX_VALUE
        val direction = when {
            model.voices.isNotEmpty() -> ""
            model.japaneseCaption -> {
                val profile = HubVoice.forActor(Actor(actor.name, actor.gender, actor.age), settings).prompt
                model.distinctDirection(profile, seed) { it == profile }
            }
            else -> sampleProfile(actor, language, n)
        }
        val body = HubRequests.speech(model, words, direction, seed, model.defaultGuidance, "", selected, language)
        val id = if (selected.isNotBlank()) "preset:$selected" else "hub:" + (modelId + "|" + body).digest()
        if (id in used) null else body to id
    } ?: error("没有可用的独立样音")
    val session = HubSession(context, settings, timeoutSeconds = cfg.ttsTimeoutSeconds)
    val cost = HubSpeech.charge(words.characters(), modelId, design = selected.isBlank(), prices = cfg.prices)
    val pcm = cfg.meterSample(cost) {
        session.request(candidate.first, "sample|" + candidate.first.toString().digest()) {}
    }
    pcm.checkSample()
    return GeneratedSample(pcm, words, candidate.second)
}
