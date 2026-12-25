package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pure offline contract checks. No instance, model files, credentials or network. */
class HubModelsTest {
    private val fixture by lazy {
        val json =
            javaClass
                .getResourceAsStream("/audiohub/models.json")!!
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        val all = JSONArray(json)
        (0 until all.length()).map { all.getJSONObject(it) }.associateBy { it.getString("id") }
    }

    private fun JSONArray.strings() = List(length()) { getString(it) }

    private fun request(
        id: String,
        extra: String = "",
        direction: String = "轻声叙述",
        voice: String = "",
        language: String = "Chinese",
        mood: Int = 0,
    ): JSONObject {
        val model = HubModels.get(id)
        return HubRequests.speech(
            model,
            "原文。",
            direction,
            73,
            model.defaultGuidance,
            extra,
            voice,
            language,
            mood,
        )
    }

    private fun invalid(reason: String, action: () -> Any) {
        assertTrue(reason, runCatching(action).isFailure)
    }

    @Test
    fun offlineCatalogueMatchesEveryPublishedModelIncludingVevo() {
        assertEquals(26, HubModels.all.size)
        assertEquals(15, HubModels.speech.size)
        assertEquals(fixture.keys, HubModels.all.map { it.id }.toSet())
        assertEquals(
            fixture.filterValues { it.getString("category") == "tts" }.keys + "vevo2",
            HubModels.speech.map { it.id }.toSet(),
        )
        for ((id, definition) in fixture) {
            val model = HubModels.get(id)
            val inputs = definition.getJSONObject("inputs")
            assertEquals(id, definition.getString("serverTask"), model.task)
            assertEquals(id, definition.getString("outputType"), model.output)
            assertEquals(id, inputs.getString("voiceRef") == "required", model.needsRef)
            assertEquals(
                id,
                inputs.getString("voiceRef") != "none" || id == "vibevoice",
                model.acceptsRef,
            )
            val schema = definition.getJSONObject("paramSchema")
            assertEquals(id, schema.has("seed"), model.hasSeed)
            assertEquals(id, schema.has("reference_text"), model.acceptsTranscript)
            val lang = definition.optJSONObject("language")
            assertEquals(id, lang?.getJSONArray("values")?.strings().orEmpty(), model.languages)
            assertEquals(id, lang?.getString("default").orEmpty(), model.defaultLanguage)
            val speaker = schema.optJSONObject("speaker") ?: schema.optJSONObject("voice_id")
            assertEquals(id, speaker?.getJSONArray("values")?.strings().orEmpty(), model.voices)
            assertEquals(id, speaker?.getString("default").orEmpty(), model.defaultVoice)
            if (!model.tts) invalid(id) { request(id) }
        }
        invalid("unknown id") { HubModels.get("../unknown") }
    }

    @Test
    fun supportedOptionsFollowPerModelTypesAndLimits() {
        val managed =
            setOf(
                "text",
                "voice_ref",
                "reference_text",
                "instruct",
                "caption",
                "instruction",
                "speaker",
                "voice_id",
                "seed",
                "task_route",
            )
        for ((id, definition) in fixture) {
            val model = HubModels.get(id)
            val schema = definition.getJSONObject("paramSchema")
            val defaults = model.options("")
            for (key in schema.keys()) {
                val field = schema.optJSONObject(key) ?: continue
                if (key in managed) continue
                if (key == "guidance_scale" && model.tts) {
                    assertTrue(id, model.hasGuidance)
                    assertEquals(id, field.getDouble("default"), model.defaultGuidance, 0.0001)
                    if (field.has("max"))
                        assertEquals(id, field.getDouble("max"), model.maxGuidance, 0.0001)
                    continue
                }
                val label = "$id $key"
                assertTrue(label, key in model.extraKeys)
                assertTrue(label, key in model.extraHint)
                fun input(value: Any) = JSONObject().put(key, value).toString()
                fun checked(value: Any) = model.validateExtra(input(value)).get(key)
                val expected = field.get("default")
                if (expected is String && expected.isEmpty()) {
                    assertFalse(label, defaults.has(key))
                    checked("示例文本")
                    continue
                }
                checked(expected)
                if (id != BREEZE_MODEL && key != "lang" && key != "language") {
                    if (expected is Number)
                        assertEquals(label, expected.toDouble(), defaults.getDouble(key), .0001)
                    else assertEquals(label, expected, defaults.get(key))
                }
                when (field.getString("type")) {
                    "number",
                    "integer" -> {
                        val min = field.getDouble("min")
                        checked(min)
                        invalid(label) { checked(min - 1) }
                        if (field.has("max")) {
                            val max = field.getDouble("max")
                            checked(max)
                            invalid(label) { checked(max + 1) }
                        }
                        invalid(label) { checked("1") }
                        if (field.getString("type") == "integer")
                            invalid(label) { checked(min + .5) }
                    }
                    "boolean" -> {
                        checked(true)
                        checked(false)
                        invalid(label) { checked(1) }
                    }
                    "enum" -> {
                        field.getJSONArray("values").strings().forEach { checked(it) }
                        invalid(label) { checked("other") }
                    }
                }
            }
        }
    }

    @Test
    fun allTtsModelsRespectVoiceCapabilitiesAndKeepServerPathsOutOfCache() {
        for (model in HubModels.speech) {
            val id = model.id
            val body = request(id)
            assertEquals(id, "原文。", HubRequests.plainText(model, body))
            assertFalse(id, body.has("voice_ref") || body.has("reference_text"))
            val changed = HubRequests.replaceText(model, body, "合并后的原文。")
            assertEquals(id, "合并后的原文。", HubRequests.plainText(model, changed))
            assertEquals(id, "原文。", HubRequests.plainText(model, body))
            val opts = body.getJSONObject("options")
            assertEquals(id, model.hasSeed, opts.has("seed") || body.has("seed"))
            assertEquals(id, model.hasGuidance, opts.has("guidance_scale"))
            assertEquals(
                id,
                model.allowsPrompt,
                body.has("instruct") || opts.has("instruction") || opts.has("caption"),
            )
            assertEquals(id, model.voices.isNotEmpty(), body.has("speaker") || body.has("voice_id"))
            val schema = fixture.getValue(id).getJSONObject("paramSchema")
            for (key in opts.keys()) assertTrue("$id $key", schema.has(key))
            if (model.needsTranscript || !model.acceptsRef)
                invalid(id) { HubRequests.attach(model, body, "ref.wav", "") }
            if (model.acceptsRef) {
                val withRef = HubRequests.attach(model, body, "ref.wav", "参考原文")
                assertFalse(id, "ref.wav" in body.toString())
                assertEquals(id, model.acceptsTranscript, withRef.has("reference_text"))
                if (id == "vibevoice") {
                    assertEquals(
                        "ref.wav",
                        withRef.getJSONObject("options").getString("voice_samples"),
                    )
                    assertFalse(withRef.has("voice_ref"))
                } else assertEquals(id, "ref.wav", withRef.getString("voice_ref"))
                if (!model.needsTranscript)
                    assertFalse(
                        HubRequests.attach(model, body, "ref.wav", "").has("reference_text")
                    )
            } else invalid(id) { HubRequests.attach(model, body, "ref.wav", "参考原文") }
        }
    }

    @Test
    fun modelSpecificSpeakerLanguageAndSeedStayInTheirOwnSlots() {
        val voice = request("qwen3_tts_customvoice", voice = "Dylan", language = "Japanese")
        assertEquals("Dylan", voice.getString("speaker"))
        assertEquals("japanese", voice.getString("language"))
        assertEquals("轻声叙述", voice.getString("instruct"))
        val design = request("qwen3_tts_voicedesign")
        assertEquals(73, design.getInt("seed"))
        assertFalse(design.getJSONObject("options").has("seed"))
        invalid("VoiceDesign needs a prompt") { request("qwen3_tts_voicedesign", direction = "  ") }
        invalid("speaker list") { request("qwen3_tts_customvoice", voice = "F1") }
        val supertonic = request("supertonic", """{"language":"ko"}""", voice = "F2")
        assertEquals("ko", supertonic.getString("language"))
        assertEquals("F2", supertonic.getString("voice_id"))
        assertFalse(supertonic.getJSONObject("options").has("language"))
        val ja = request("irodori_tts")
        assertEquals("ja", ja.getString("language"))
        assertEquals("轻声叙述", ja.getJSONObject("options").getString("caption"))
        assertEquals("轻声叙述", request("omnivoice").getString("instruct"))
        assertEquals("zero_shot_tts", request("vevo2").getString("task_route"))
        val vibe = request("vibevoice")
        assertEquals("Speaker 1: 原文。", vibe.getString("text"))
        val merged = HubRequests.replaceText(HubModels.get("vibevoice"), vibe, "等等。\nSpeaker 2: 喂。")
        assertEquals("Speaker 1: 等等。 Speaker 2: 喂。", merged.getString("text"))
        val breeze = request("breeze-tts", """{"top_p":0.5}""").getJSONObject("options")
        assertEquals(4, breeze.length())
        assertEquals("轻声叙述", breeze.getString("instruction"))
        assertEquals(.5, breeze.getDouble("top_p"), .001)
        assertEquals(73, breeze.getInt("seed"))
    }

    @Test
    fun indexEmotionModesAndLanguagePlacement() {
        val index = request("index_tts2", mood = 2)
        assertEquals("zh", index.getString("language"))
        assertTrue(index.getJSONObject("options").getBoolean("use_emotion_text"))
        assertEquals(moods[2], index.getJSONObject("options").getString("emotion_text"))
        val newer =
            request(
                "index_tts2_5",
                """{"emotion_vector":[1,0,0,0,0,0,0,0]}""",
                language = "Spanish",
                mood = 3,
            )
        assertFalse(newer.has("language"))
        val options = newer.getJSONObject("options")
        assertEquals("es", options.getString("lang"))
        assertEquals(8, options.getJSONArray("emotion_vector").length())
        assertFalse(options.has("use_emotion_text") || options.getBoolean("use_random_emotion"))
        for (bad in
            listOf(
                """{"emotion_vector":[1,0]}""",
                """{"emotion_vector":[1,1,1,1,1,1,1,2]}""",
                """{"emotion_vector":[1,0,0,0,0,0,0,0],"emotion_text":"开心"}""",
            )) invalid(bad) { request("index_tts2", bad) }
    }

    @Test
    fun rejectTransportAndPathInjectionEvenInOfflineMode() {
        for (model in HubModels.all) {
            for (key in
                listOf(
                    "path",
                    "api_key",
                    "audio",
                    "voice_ref",
                    "voice_samples",
                    "instanceId",
                    "reference_text",
                    "speaker",
                    "voice_id",
                    "task_route",
                    "seed",
                    "instruction",
                    "url",
                    "options",
                    "text",
                    "__proto__",
                )) {
                invalid(model.id + " " + key) {
                    model.validateExtra(JSONObject().put(key, "blocked").toString())
                }
            }
            for (malformed in
                listOf("[]", "{}{}", "{", """{"voice_ref":{"path":"bad"}}""", "[]".repeat(1000))) {
                invalid(model.id) { model.validateExtra(malformed) }
            }
        }
        val model = HubModels.get("vibevoice")
        val body = request(model.id)
        for (path in
            listOf(
                "a,b",
                "../ref.wav",
                "https://example.invalid/ref.wav",
                "file:/tmp/a",
                "a\r\nb",
                "//server/ref.wav",
            )) invalid(path) { HubRequests.attach(model, body, path, "") }
        val drive = """C:\voices\sample.wav"""
        assertEquals(
            drive,
            HubRequests.attach(model, body, drive, "")
                .getJSONObject("options")
                .getString("voice_samples"),
        )
    }
}
