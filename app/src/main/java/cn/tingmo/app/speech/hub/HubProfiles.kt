package cn.tingmo.app

import org.json.JSONObject

/** Store inactive model profiles only on this device. Do not carry references to a new host. */
internal fun HubSettings.switchModel(id: String): HubSettings {
    if (id == modelId) return this
    val next = HubModels.get(id)
    require(next.tts)
    val saved = JSONObject(profiles.ifBlank { "{}" })
    val other = saved.optJSONObject(id) ?: JSONObject()
    saved.remove(id)
    saved.put(
        modelId,
        JSONObject()
            .put("instance", instance)
            .put("narration", narration)
            .put("seed", seed)
            .put("guidance", guidance)
            .put("extra", extra)
            .put("pin", pin)
            .put("describe", describe)
            .put("reference", reference)
            .put("speaker", speaker)
            .put("emotionRef", emotionRef),
    )
    return HubSettings(
        address = address,
        modelId = id,
        profiles = saved.toString(),
        instance = other.optString("instance"),
        narration = other.optString("narration", next.defaultNarration),
        seed = other.optInt("seed"),
        guidance = other.optDouble("guidance", next.defaultGuidance),
        extra = other.optString("extra"),
        pin = other.optBoolean("pin", next.canPin),
        describe = other.optBoolean("describe"),
        reference = other.optString("reference"),
        speaker = other.optString("speaker", next.defaultVoice),
        emotionRef = other.optString("emotionRef"),
    )
}

internal fun HubSettings.atAddress(value: String): HubSettings {
    if (value == address) return this
    val saved = JSONObject(profiles.ifBlank { "{}" })
    for (id in saved.keys()) {
        val profile = saved.getJSONObject(id)
        profile.remove("instance")
        profile.remove("reference")
        profile.remove("emotionRef")
    }
    return copy(
        address = value,
        instance = "",
        reference = "",
        emotionRef = "",
        profiles = if (saved.length() == 0) "" else saved.toString(),
    )
}

// Each role can be cast independently by multiple local engines. A single old
// Breeze binding is still a valid value. Only opaque local keys are persisted.
internal fun hubBindings(encoded: String): Map<String, String> {
    if (encoded.isEmpty()) return emptyMap()
    val map = JSONObject(encoded).optJSONObject("byModel") ?: return mapOf(BREEZE_MODEL to encoded)
    return map.keys().asSequence().associateWith { map.getString(it) }
}

internal fun Actor.hubBinding(modelId: String) = hubBindings(hubVoices)[modelId].orEmpty()

internal fun Actor.withHubBinding(modelId: String, encoded: String): Actor {
    val bindings = hubBindings(hubVoices).toMutableMap()
    if (encoded.isBlank()) bindings.remove(modelId) else bindings[modelId] = encoded
    val data =
        when {
            bindings.isEmpty() -> ""
            bindings.keys == setOf(BREEZE_MODEL) -> bindings.getValue(BREEZE_MODEL)
            else -> JSONObject().put("byModel", JSONObject(bindings.toSortedMap())).toString()
        }
    return copy(hubVoices = data)
}

internal fun Chapter.sameEngine(options: Options) =
    usesHub == options.usesHub && hubModel == options.voiceScope

internal val Chapter.engineLabel
    get() =
        if (hubModel == fishScope) "Fish Audio"
        else if (hubModel.startsWith("custom:")) mimoScopes[hubModel] ?: "自定义 TTS"
        else if (usesHub) HubModels.get(hubModel).label else "MOSS"

internal fun HubVoice.validateFor(model: HubModel, role: String = "") {
    val who = if (role.isEmpty()) "" else "「$role」"
    require(!model.needsRef || ref.isNotBlank()) { "$who 需要参考音，请先在选声或角色页绑定。" }
    require(model.acceptsRef || ref.isEmpty()) { "${model.label} 不接受参考音" }
    require(speaker.isEmpty() || speaker in model.voices) { "$who 的预设音色不属于 ${model.label}" }
}
