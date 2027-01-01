package cn.tingmo.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ArchiveTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private fun Library.prepare(): Chapter {
        val id = add(Importer.text("原书", "下雨了。走吧！"), ByteArray(51000) { (it % 256).toByte() })
        val ch = chapters(id).single()
        append(
            ch,
            Page(
                listOf(Actor("晴", voice = "bound", locked = true)),
                listOf(Cue(1, "下雨了。"), Cue(2, "走吧！", "晴")),
            ),
            2,
        )
        for ((index, rate) in listOf(16000, 24000).withIndex()) {
            val key = "cache-$index".digest()
            val parent = file(key).parentFile!!
            parent.mkdirs()
            val wav = File(parent, "$key.wav")
            wav.writeBytes(Pcm(rate, ByteArray(rate / 5), 0).wav())
            clip(ch.id, index + 1, key, 100, wav.length(), MossSpeech.charge(3))
        }
        readPosition(id, ch.id, 1)
        position(id, ch.id, 2, 45)
        bookmark(Passage(ch.id, ch.title, 1, "雨", "笔记"))
        saveGroup(0, "试读")
        assignGroup(setOf(id), shelfIndex().groups.keys.single(), true)
        pinBooks(setOf(id), true)
        saveRule(TextRule(id, "雨", "雪", DISPLAY))
        return chapter(ch.id)!!
    }

    private fun Library.backup(
        spec: ArchiveSpec = ArchiveSpec(),
        services: ArchiveServices = ArchiveServices(app),
    ) =
        ByteArrayOutputStream()
            .also {
                LocalArchive.write(app, this, spec, it, listOf("dummy-private"), services)
            }
            .toByteArray()

    private fun ByteArray.entries() =
        ZipInputStream(inputStream()).use { input ->
            buildMap {
                while (true) {
                    val name = input.nextEntry?.name ?: break
                    put(name, input.readBytes())
                }
            }
        }

    private fun Map<String, ByteArray>.pack() =
        ByteArrayOutputStream()
            .also { out ->
                ZipOutputStream(out).use { zip ->
                    for ((name, bytes) in this) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
            }
            .toByteArray()

    // Robolectric has no Android Keystore. Give each simulated phone two independent AES keys.
    private fun device(): ArchiveServices {
        val gen = KeyGenerator.getInstance("AES")
        val api = gen.generateKey()
        val reader = gen.generateKey()
        return ArchiveServices(Vault(app) { api }, EngineStore(app) { reader })
    }

    @Test
    fun absentAndUnreadableKeysAreDistinguishedFromSuccessfulKeyExports() {
        Library(app).use { db ->
            val phone = device()
            val fresh = db.backup(services = phone)
            assertFalse(LocalArchive.inspect(fresh.inputStream()).spec.keys)
            assertFalse("services.json" in fresh.entries())
            phone.vault.save(Options(moss = "device-original-key"))
            val lost = device()
            val failure = runCatching { db.backup(services = lost) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("可关闭密钥选项"))
            val copy = db.backup(ArchiveSpec(keys = false), lost)
            assertFalse(LocalArchive.inspect(copy.inputStream()).spec.keys)
            assertFalse("services.json" in copy.entries())
            assertEquals("device-original-key", phone.vault.read().moss)
        }
    }

    @Test
    fun settingsTransferAllCredentialsAndResealOnTheNewDevice() {
        Library(app).use { db ->
            val source = device()
            val options =
                Options(
                    llm = "test-key-deepseek",
                    moss = "test-key-moss",
                    fish = FishSettings(key = "test-key-fish", voice = "a".repeat(32), title = "晴天"),
                    textApi = TextApi.OPENAI,
                    openAi =
                        ChatEndpoint(
                            ApiAccess("https://chat.example/v1", "test-key-openai"),
                            "chat",
                        ),
                    anthropic =
                        ChatEndpoint(
                            ApiAccess(
                                "https://messages.example",
                                "test-key-anthropic",
                                "x-api-key",
                            ),
                            "analysis",
                        ),
                    provider = CustomSpeech,
                    custom =
                        CustomTts(
                            ApiAccess(
                                "https://audio.example/render",
                                "test-key-custom",
                                "自定请求头",
                                "X-Auth",
                            ),
                            "voice-model",
                            "voice-9",
                            price = "0.51",
                        ),
                )
            val reader =
                EngineConfig(
                    http = true,
                    url = "https://read.example/tts",
                    model = "reader",
                    speed = 1.25f,
                    auth = "api-key",
                    metering = EngineMeter.TEXT,
                    unitPrice = "0.25",
                )
            source.vault.save(options)
            source.engine.save(reader, "test-key-reader", options.secrets)
            val prefs = app.getSharedPreferences("options", 0)
            val enginePrefs = app.getSharedPreferences("speech-engine", 0)
            val oldCiphertext = prefs.getString("moss", "")
            val withoutKeys = db.backup(ArchiveSpec(keys = false), source).entries()
            assertFalse("services.json" in withoutKeys)
            assertTrue(withoutKeys.values.none { it.decodeToString().contains("test-key-fish") })
            val copy = db.backup(ArchiveSpec(true, false, false), source)
            val header = LocalArchive.inspect(copy.inputStream())
            assertTrue(header.spec.keys)
            val entries = copy.entries()
            assertTrue("services.json" in entries)
            for ((name, bytes) in entries) if (name != "services.json")
                assertFalse(bytes.decodeToString().contains("test-key-"))
            prefs.edit().clear().commit()
            enginePrefs.edit().clear().commit()
            val target = device()
            LocalArchive.restore(app, db, copy.inputStream(), header, target)
            assertEquals(options, target.vault.read())
            assertEquals(reader, target.engine.load())
            assertEquals("test-key-reader", target.engine.token(reader))
            assertFalse(target.engine.hasKey(reader.copy(url = "https://other.example/tts")))
            assertFalse(target.engine.hasKey(reader.copy(auth = "Bearer")))
            assertNotEquals(oldCiphertext, prefs.getString("moss", ""))
            assertFalse(prefs.all.toString().contains("test-key-"))
            assertFalse(enginePrefs.all.toString().contains("test-key-"))
            assertTrue(runCatching { source.vault.read() }.isFailure)
            assertTrue(runCatching { source.engine.token(reader) }.isFailure)
        }
    }

    @Test
    fun missingServicesAndOlderBackupsKeepLocalKeysAndEndpoints() {
        Library(app).use { db ->
            val phone = device()
            val cfg = EngineConfig(http = false, url = "https://reader.example/say")
            phone.engine.save(cfg, "reader-saved-key", emptyList())
            phone.vault.save(Options(llm = "saved-deepseek-key"))
            val portable = db.backup(ArchiveSpec(), phone)
            val local =
                Options(
                    moss = "local-moss-key",
                    llm = "local-chat-key",
                    openAi =
                        ChatEndpoint(ApiAccess("https://new.example", "local-open-key"), "new"),
                )
            val book = db.backup(ArchiveSpec(false, true, false), phone)
            val disabled = db.backup(ArchiveSpec(keys = false), phone)
            val legacy = disabled.entries().toMutableMap()
            legacy["manifest.json"] =
                JSONObject(legacy.getValue("manifest.json").decodeToString())
                    .apply { remove("keys") }
                    .toString()
                    .toByteArray()
            phone.engine.save(cfg, "", emptyList())
            phone.vault.save(local)
            for (empty in listOf(book, disabled, legacy.pack())) {
                assertFalse(LocalArchive.inspect(empty.inputStream()).spec.keys)
                assertFalse("services.json" in empty.entries())
                LocalArchive.restore(app, db, empty.inputStream(), services = phone)
                assertEquals(local.llm, phone.vault.read().llm)
                assertEquals(local.moss, phone.vault.read().moss)
                assertEquals(local.openAi, phone.vault.read().openAi)
                assertFalse(phone.engine.hasKey(cfg))
            }
            LocalArchive.restore(app, db, portable.inputStream(), services = phone)
            assertEquals("saved-deepseek-key", phone.vault.read().llm)
            assertEquals(local.moss, phone.vault.read().moss)
            assertEquals(local.openAi, phone.vault.read().openAi)
            assertFalse(phone.engine.load().http)
            assertEquals("reader-saved-key", phone.engine.token(cfg.copy(http = true)))
        }
    }

    @Test
    fun incompleteOrMalformedCredentialsDoNotChangeLibraryOrLocalSecrets() {
        Library(app).use { db ->
            val phone = device()
            phone.vault.save(Options(moss = "incoming-moss-key"))
            val copy = db.backup(services = phone)
            val entries = copy.entries()
            val manifest = JSONObject(entries.getValue("manifest.json").decodeToString())
            val before = db.add(Importer.text("本机书籍", "冬日暖阳。"))
            val local = Options(moss = "original-moss-key")
            phone.vault.save(local)
            val bad = entries.toMutableMap()
            bad["services.json"] =
                """{"moss":"incoming-moss-key","openAi":{"url":"https://other.example"}}"""
                    .toByteArray()
            val hidden = entries.toMutableMap()
            hidden["manifest.json"] = manifest.put("keys", false).toString().toByteArray()
            for (data in
                listOf(entries - "complete.json", entries - "services.json", bad, hidden)) {
                assertTrue(
                    runCatching {
                        LocalArchive.restore(
                            app,
                            db,
                            data.pack().inputStream(),
                            services = phone,
                        )
                    }
                        .isFailure
                )
                assertEquals(before, db.books().single().id)
                assertEquals(local, phone.vault.read())
            }
        }
    }

    @Test
    fun interruptedRestoreRollsBackBothCredentialStoresWithoutPlaintextInJournal() {
        Library(app).use { db ->
            val phone = device()
            val original = Options(moss = "before-moss-key")
            val reader = EngineConfig(http = true, url = "https://read.example/say", speed = 1.5f)
            phone.vault.save(original)
            phone.engine.save(reader, "before-reader-key", emptyList())
            val spec = ArchiveSpec(true, false, false)
            val header = ArchiveHeader(spec, Library.VERSION, 0, false, false)
            val state =
                JSONObject()
                    .put("token", "not-committed")
                    .put("header", header.encode())
                    .put("before", JSONObject().apply { spec.paths.forEach { put(it, false) } })
                    .put("prefs", ArchiveSettings.collect(app, spec, journal = true))
            assertFalse(state.toString().contains("before-moss-key"))
            assertFalse(state.toString().contains("before-reader-key"))
            val stage = File(app.filesDir, "archive-stage")
            assertTrue(stage.mkdir())
            File(stage, "restore.json").writeText(state.toString())
            phone.vault.save(Options(llm = "after-chat-key"))
            phone.engine.save(reader.copy(speed = 1f), "after-reader-key", emptyList())
            LocalArchive.recover(app, db)
            assertEquals(original, phone.vault.read())
            assertEquals(reader, phone.engine.load())
            assertEquals("before-reader-key", phone.engine.token(reader))
            assertFalse(stage.exists())
        }
    }

    @Test
    fun personalAudioIsOptionalAndCueEditsRestoreWithoutAuthorizingModels() {
        Library(app).use { db ->
            val ch = db.prepare()
            val store = PersonalSounds(app)
            val wav = Pcm(16000, ByteArray(32000) { 4 }, 0).wav()
            val song = store.add(wav.inputStream(), "夜曲", true)
            val shot = store.add(wav.inputStream(), "纸张", false)
            val lib = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, false)
            val files = ChapterSoundPlans(app.noBackupFilesDir)
            val lines = db.lines(ch.id)
            val edit = DirectorPlan(listOf(SoundEvent("music", song.id, 0, 0.0, 0, 0, 2),
                SoundEvent("shots", shot.id, 1, .3, 50, 0, 3)))
            for (source in PlanSource.entries) {
                val plan = if (source == PlanSource.MANUAL) edit else DirectorPlan(emptyList())
                files.write(ch.id, source, files.key(ch, lines, lib, source), plan)
            }
            val prefs = app.getSharedPreferences("immersive-sound", 0)
            prefs.edit().putInt("duck", 2).putFloat("scoreLevel", .2f)
                .putString("score", song.id).putBoolean("director", true).commit()
            val light = db.backup(ArchiveSpec(audio = false, keys = false))
            assertFalse(light.entries().keys.any { it.startsWith("$PERSONAL_FOLDER/") })
            val copy = db.backup(ArchiveSpec(keys = false, personal = true))
            val raw = copy.entries()
            assertTrue(raw.keys.any { it.endsWith(song.id + ".wav") })
            assertFalse(raw.getValue("preferences.json").decodeToString().contains("director"))
            val changed = raw.toMutableMap()
            changed["$PERSONAL_FOLDER/${song.id}.wav"] = wav
            assertThrows(IllegalArgumentException::class.java) {
                LocalArchive.restore(app, db, changed.pack().inputStream())
            }
            assertEquals(2, store.list().size)
            store.remove(song.id)
            store.remove(shot.id)
            files.discardManual(ch.id)
            prefs.edit().clear().commit()
            LocalArchive.restore(app, db, copy.inputStream())
            assertEquals(2, store.list().size)
            assertEquals(edit.events, files.read(ch, lines, PlanSource.MANUAL, lib)?.events)
            assertEquals(song.id, prefs.getString("score", null))
            assertEquals(2, prefs.getInt("duck", 0))
            assertEquals(.2f, prefs.getFloat("scoreLevel", 0f), .0001f)
            assertFalse(prefs.getBoolean("director", false))
            files.discardManual(ch.id)
            LocalArchive.restore(app, db, light.inputStream())
            assertEquals(2, store.list().size)
            assertEquals(edit.events, files.read(ch, db.lines(ch.id), PlanSource.MANUAL, lib)?.events)
            for (source in PlanSource.entries) assertTrue(files.available(ch.id, source))
        }
    }

    @Test
    fun legacySettingsKeepMixerAndInvalidAudioIndexCannotOverwriteFiles() {
        Library(app).use { db ->
            val ch = db.prepare()
            val legacy = db.backup(ArchiveSpec(keys = false, plans = false)).entries().toMutableMap()
            legacy["manifest.json"] = JSONObject(legacy.getValue("manifest.json").decodeToString())
                .apply { remove("plans"); remove("personal") }.toString().toByteArray()
            legacy["preferences.json"] = JSONObject(legacy.getValue("preferences.json").decodeToString())
                .apply { remove("immersive-sound") }.toString().toByteArray()
            val prefs = app.getSharedPreferences("immersive-sound", 0)
            prefs.edit().putInt("duck", 3).commit()
            LocalArchive.restore(app, db, legacy.pack().inputStream())
            assertEquals(3, prefs.getInt("duck", 0))
            val bad = db.backup(ArchiveSpec(keys = false, personal = true)).entries().toMutableMap()
            bad["sound-index.json"] = JSONObject(bad.getValue("sound-index.json").decodeToString())
                .put(PERSONAL_FOLDER, org.json.JSONArray().put("../audio/x")).toString().toByteArray()
            assertThrows(IllegalArgumentException::class.java) {
                LocalArchive.restore(app, db, bad.pack().inputStream())
            }
            assertTrue(db.lines(ch.id).all(db::hasClip))
        }
    }

    @Test
    fun seriesOrderCastOverridesAndDictionariesRoundTrip() {
        Library(app).use { db ->
            val ch = db.prepare()
            val side = db.add(Importer.text("外传", "晴推开窗。"))
            val sid = db.saveSeries(Series(0, "月光", listOf(side, ch.book)))
            db.setSkipExtras(side, false)
            val p =
                db.seriesPeople(sid)
                    .single { it.actor.name == "晴" }
                    .copy(relations = "桐的姐姐", habits = "口头禅是好呀")
            db.savePerson(sid, p, ch.book, VoiceChoice.LOCAL)
            val words = Pronunciation("行=hang2", "晴=qing2")
            db.savePronunciation(ch.book, sid, words)
            val backup = db.backup(ArchiveSpec(keys = false))
            db.dissolveSeries(sid)
            LocalArchive.restore(app, db, backup.inputStream())
            assertEquals(listOf(side, ch.book), db.seriesFor(side)?.books)
            assertFalse(db.skipExtras(ch.book))
            assertEquals(p, db.seriesPeople(sid).single { it.actor.name == "晴" })
            assertEquals(setOf("晴"), db.localVoices(ch.book))
            assertEquals(words, db.pronunciation(ch.book))
            assertTrue(db.lines(ch.id).all(db::hasClip))
        }
    }

    @Test
    fun privateNamesAndRemovalSurviveUpgradeSyncAndBackupWithoutSampleUrls() {
        val key = "user1-fixture"
        val older =
            Voice(
                "bound",
                "年轻女声，平静、吐字清楚",
                sample = "https://invalid.example/secret-sample",
                personal = true,
            )
        val legacy =
            Library(app).use { db ->
                db.prepare()
                db.rememberVoices(key, listOf(older))
                val entries = db.backup(ArchiveSpec(keys = false)).entries().toMutableMap()
                val manifest = JSONObject(entries.getValue("manifest.json").decodeToString())
                entries["manifest.json"] = manifest.put("schema", 19).toString().encodeToByteArray()
                val rows = entries.getValue("tables.bin")
                val begin = rows.toString(Charsets.ISO_8859_1).indexOf("\u0000\u000cvoice_labels")
                require(begin > 0)
                entries["tables.bin"] = rows.copyOfRange(0, begin)
                db.writableDatabase.apply {
                    execSQL("DROP TABLE voice_labels")
                    version = 19
                }
                entries.pack()
            }
        Library(app).use { db ->
            fun voice() = db.personal(key).single()
            assertEquals("晴", voice().name)
            assertTrue(voice().matchesVoice("晴"))
            db.editPrivateVoice(key, "bound", "晴（成年）")
            db.editPrivateVoice(key, "bound", hidden = true)
            db.rememberVoices(key, listOf(older.copy(name = "41883620")), sync = true)
            assertEquals("晴（成年）", voice().name)
            assertTrue(voice().hidden)
            db.rememberVoices("second", listOf(older))
            assertFalse(db.personal("second").single().hidden)
            assertNotEquals(voice().name, db.personal("second").single().name)
            LocalArchive.restore(app, db, legacy.inputStream())
            assertTrue(voice().hidden)
            assertEquals("晴（成年）", voice().name)
            db.spend(0L, MossSpeech.charge(12))
            val backup = db.backup(ArchiveSpec(keys = false))
            val tables = backup.entries().getValue("tables.bin").decodeToString()
            assertFalse(tables.contains("secret-sample"))
            assertFalse(tables.contains(key))
            db.editPrivateVoice(key, "bound", "随意", false)
            db.rememberVoices(key, emptyList(), sync = true)
            LocalArchive.restore(app, db, backup.inputStream())
            db.rememberVoices(key, listOf(older), sync = true)
            assertTrue(voice().hidden)
            assertEquals("晴（成年）", voice().name)
            db.editPrivateVoice(key, "bound", hidden = false)
            assertFalse(voice().hidden)
            val book = db.books().single().id
            assertEquals("bound", db.cast(book).single { it.name == "晴" }.voice)
            assertTrue(db.lines(db.chapters(book).single().id).all(db::hasClip))
            assertEquals(
                12L,
                db.charges().sumOf { it.charge.quantity } -
                    db.charges(book).sumOf { it.charge.quantity },
            )
        }
    }

    @Test
    fun schema16UpgradesAndRestoresWithoutReviewTables() {
        val legacy =
            Library(app).use { db ->
                db.prepare()
                val entries = db.backup(ArchiveSpec(keys = false)).entries().toMutableMap()
                val manifest = JSONObject(entries.getValue("manifest.json").decodeToString())
                entries["manifest.json"] = manifest.put("schema", 16).toString().encodeToByteArray()
                // Reconstruct the version 16 fixture by excluding the new empty table header.
                val rows = entries.getValue("tables.bin")
                val raw = rows.toString(Charsets.ISO_8859_1)
                val begin = raw.indexOf("\u0000\u0009cue_flags")
                val end = raw.indexOf("\u0000\u0007reading", begin)
                val series = raw.indexOf("\u0000\u0006series", end)
                require(begin > 0 && end > begin && series > end)
                entries["tables.bin"] = rows.copyOfRange(0, begin) + rows.copyOfRange(end, series)
                db.writableDatabase.apply {
                    seriesTables.asReversed().forEach { execSQL("DROP TABLE $it") }
                    execSQL("DROP TABLE cue_flags")
                    execSQL("DROP TABLE listen_history")
                    version = 16
                }
                entries.pack()
            }
        Library(app).use { db ->
            assertEquals(Library.VERSION, db.writableDatabase.version)
            val book = db.books().single()
            val ch = db.chapters(book.id).single()
            db.flagCue(ch.id, 2, true)
            assertEquals(setOf(2), db.flaggedLines(ch.id))
            LocalArchive.restore(app, db, legacy.inputStream())
            assertTrue(db.flaggedLines(ch.id).isEmpty())
            assertEquals(book, db.books().single())
            assertTrue(db.lines(ch.id).all(db::hasClip))
        }
    }

    @Test
    fun listeningFlagsAndPreferencesMoveWithBackupButJumpsStayLocal() {
        Library(app).use { db ->
            val chapter = db.prepare()
            val lines = db.lines(chapter.id)
            db.flagCue(chapter.id, 1, true)
            db.rememberJump(Listening(db.books().single(), chapter, lines, starts(lines)))
            val controls = app.getSharedPreferences("listen", 0)
            controls.edit().putInt("forwardSeconds", 30).putInt("backSeconds", 5).apply()
            val shelf = app.getSharedPreferences("shelf-ui", 0)
            shelf
                .edit()
                .putInt("columns", 3)
                .putInt("covers", 2)
                .putInt("sort", ShelfOrder.MANUAL.ordinal)
                .putString("positions", "series-1,1,2")
                .apply()
            val backup = db.backup(ArchiveSpec(keys = false))
            db.flagCue(chapter.id, 1, false)
            controls.edit().clear().apply()
            shelf.edit().clear().apply()
            LocalArchive.restore(app, db, backup.inputStream())
            assertEquals(1, db.listeningPoints(chapter.book, true).single().line)
            assertTrue(db.listeningPoints(chapter.book, false).isEmpty())
            assertEquals(30, controls.jumpSeconds(true))
            assertEquals(5, controls.jumpSeconds(false))
            assertEquals(3, shelf.getInt("columns", 0))
            assertEquals(2, shelf.getInt("covers", 0))
            assertEquals(ShelfOrder.MANUAL.ordinal, shelf.getInt("sort", -1))
            assertEquals("series-1,1,2", shelf.getString("positions", ""))
        }
    }

    @Test
    fun translationRoundTripKeepsOriginalAndRecordedMode() {
        Library(app).use { db ->
            val book = db.add(Importer.text("序", "A new day."))
            val mode = ListeningLanguage("Chinese", "Japanese")
            db.setListeningLanguage(book, mode)
            val ch = db.chapters(book).single()
            db.append(ch, Page(emptyList(), listOf(Cue(1, "A new day.", lang = "English"))), 1)
            db.startLanguage(ch)
            val draft = Dub("Chinese", "新的一天。", "source".digest())
            db.saveDubs(ch.id, mapOf(1 to draft))
            val copy = db.backup()
            db.setListeningLanguage(book, ListeningLanguage())
            db.clear(book, true)
            LocalArchive.restore(app, db, copy.inputStream())
            val restored = db.chapter(ch.id)!!
            assertEquals(mode, restored.listeningLanguage)
            assertEquals(mode, restored.recordedLanguage)
            val line = db.lines(ch.id).single()
            assertEquals("A new day.", line.text)
            assertEquals(draft, line.dub)
        }
    }

    @Test
    fun roleReaderAndManualOriginTravelWithBookWithoutServiceKeys() {
        Library(app).use { db ->
            val book = db.add(Importer.text("夜航", "天空晴朗。"))
            val cfg = Options(hub = HubSettings(address = "127.0.0.1:9001"))
            val reader = RoleReader("hub:$BREEZE_MODEL")
            db.changeActor(book, Actor(NARRATOR, voice = "manual-voice", locked = true))
            db.setRoleReader(book, NARRATOR, reader, cfg)
            val copy = db.backup(ArchiveSpec(false, true, false))
            db.setRoleReader(book, NARRATOR, null, cfg)
            assertTrue(db.roleReaders(book).isEmpty())
            LocalArchive.restore(app, db, copy.inputStream())
            assertEquals(reader, db.roleReaders(book)[NARRATOR])
            assertTrue(db.roleOrigins(book).getValue(NARRATOR).single().manual)
        }
    }

    @Test
    fun fullRoundTripWithCredentialsDisabled() {
        Library(app).use { db ->
            val ch = db.prepare()
            val prefs = app.getSharedPreferences("options", 0)
            val reading = app.getSharedPreferences("reading-v1", 0)
            reading
                .edit()
                .putInt("seconds.${ch.book}", 160)
                .putInt("size", 25)
                .putBoolean("spread", false)
                .putBoolean("continuous", false)
                .commit()
            db.recordTime(ch.book, true, 45000L)
            db.spend(
                ch.book,
                DeepSeekBilling.receipt(
                    FLASH,
                    PriceBook.defaults,
                    JSONObject(
                        """{"usage":{"prompt_cache_hit_tokens":12,"prompt_cache_miss_tokens":10,"completion_tokens":19}}"""
                    ),
                    System.currentTimeMillis(),
                ),
            )
            val charges = db.charges(ch.book)
            db.playlist(ch.book, listOf(ch.id))
            val custom = PriceBook(speech = UnitPrice(.33, 10000))
            prefs
                .edit()
                .putString("prices", custom.encode())
                .putString("moss", "dummy-secret")
                .putString("direction", "dummy-private")
                .putString("model", "test-model")
                .commit()
            db.saveVoices(listOf(Voice("test", "晴", sample = "https://local.invalid/dummy-voice")))
            db.enqueue(listOf(ch.id), 2)
            val copy = db.backup(ArchiveSpec(keys = false))
            assertFalse(LocalArchive.inspect(copy.inputStream()).spec.keys)
            assertEquals(1, LocalArchive.inspect(copy.inputStream()).books)
            for (entry in copy.entries().values) assertFalse(
                entry.decodeToString().contains("dummy-")
            )
            db.clear(ch.book, true)
            prefs
                .edit()
                .remove("prices")
                .putString("moss", "new-secret")
                .putString("model", "changed")
                .commit()
            reading.edit().clear().commit()
            LocalArchive.restore(app, db, copy.inputStream())
            assertEquals("new-secret", prefs.getString("moss", ""))
            assertEquals("test-model", prefs.getString("model", ""))
            assertEquals(custom, PriceBook.decode(prefs.getString("prices", "").orEmpty()))
            assertEquals(25, reading.getInt("size", 0))
            assertFalse(reading.getBoolean("spread", true))
            assertFalse(reading.getBoolean("continuous", true))
            assertEquals(45000L, db.days(ch.book).sumOf { it.listening })
            assertEquals(listOf(ch.id), db.playlist(ch.book))
            assertTrue(db.jobs().ids.isEmpty())
            assertEquals(160, reading.getInt("seconds.${ch.book}", 0))
            val book = db.books().single()
            assertEquals(1, book.anchor)
            assertEquals(2, book.line)
            assertEquals(45L, book.offset)
            assertTrue(book.id in db.shelfIndex().pinned)
            assertEquals("试读", db.shelfIndex().groups.values.single())
            assertEquals("雪", db.filters(book.id).single().replacement)
            assertEquals("笔记", db.bookmarks(book.id).single().note)
            assertTrue(db.cast(book.id).any { it.voice == "bound" && it.locked })
            assertTrue(db.lines(ch.id).all { it.size > 0 && db.file(it.clip).length() == it.size })
            assertEquals(0, db.chapter(ch.id)!!.queue)
            assertEquals(6L, db.bill().chars)
            assertEquals(charges, db.charges(ch.book))
            db.recover()
            assertTrue(db.chapter(ch.id)!!.done)
        }
    }

    @Test
    fun selectiveRestoreAndAtomicFailure() {
        Library(app).use { db ->
            val ch = db.prepare()
            val light = db.backup(ArchiveSpec(false, true, false))
            val copy = db.backup().entries()
            val key = "cache-0".digest()
            val extra = db.add(Importer.text("第二本", "另外一册。"))
            val dangerous = copy.toMutableMap()
            val prefs = JSONObject(copy.getValue("preferences.json").decodeToString())
            prefs.getJSONObject("options").put("ds", "untrusted")
            dangerous["preferences.json"] = prefs.toString().toByteArray()
            val modified = copy.toMutableMap()
            modified["tables.bin"] =
                copy.getValue("tables.bin").copyOf().also { it[2] = '!'.code.toByte() }
            for (data in
                listOf(
                    dangerous,
                    modified,
                    copy - "complete.json",
                    copy - "audio/$key.wav",
                    copy + ("other" to byteArrayOf(1)),
                )) {
                assertTrue(
                    runCatching { LocalArchive.restore(app, db, data.pack().inputStream()) }
                        .isFailure
                )
                assertTrue(db.books().any { it.id == extra })
                assertTrue(db.file(key).exists())
                assertTrue(db.chapter(ch.id)!!.done)
            }
            val settings = db.backup(ArchiveSpec(true, false, false))
            LocalArchive.restore(app, db, settings.inputStream())
            assertEquals(2, db.books().size)
            assertTrue(db.file(key).exists())
            LocalArchive.restore(app, db, light.inputStream())
            assertEquals(1, db.books().size)
            assertFalse(db.file(key).exists())
            assertEquals(2, db.lines(ch.id).size)
            assertTrue(db.lines(ch.id).all { it.clip.isBlank() && it.size == 0L })
            assertEquals(0, db.chapter(ch.id)!!.ready)
        }
    }

    @Test
    fun restoredSeriesVolumeExportsOrderedZipWithTwoWavChapters() {
        Library(app).use { db ->
            val first = db.prepare()
            val volume = db.add(Importer.text("雾港 2", "第一章 潮汐\n海风吹来。\n第二章 灯塔\n远处亮了。"))
            db.saveSeries(Series(0, "雾港", listOf(first.book, volume)))
            val chapters = db.chapters(volume)
            assertEquals(2, chapters.size)
            for (ch in chapters) {
                db.append(ch, Page(db.cast(volume), listOf(Cue(1, db.body(ch.id)))), 1)
                val key = "volume-${ch.no}".digest()
                val wav = File(db.file(key).parentFile!!, "$key.wav")
                wav.writeBytes(Pcm(16000, ByteArray(3200 * ch.no), 0).wav())
                db.clip(ch.id, 1, key, ch.no * 100L, wav.length())
            }
            val backup = db.backup(ArchiveSpec(keys = false))
            LocalArchive.restore(app, db, backup.inputStream())
            val restored = db.chapters(db.volumeEdge(first.book, 1)!!.book)
            val output = ByteArrayOutputStream()
            ArchiveAudio.export(app, db, restored, 0, output)
            val entries = output.toByteArray().entries()
            assertEquals(chapters.map(ArchiveAudio::filename), entries.keys.toList())
            entries.values.forEachIndexed { index, bytes ->
                assertEquals("RIFF", bytes.copyOfRange(0, 4).decodeToString())
                assertEquals("WAVE", bytes.copyOfRange(8, 12).decodeToString())
                val wave = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(48000, wave.getInt(24))
                assertEquals(9600 * (index + 1), wave.getInt(40))
                assertEquals(44 + wave.getInt(40), bytes.size)
            }
        }
    }

    @Test
    fun chapterFileResamplesAndAppliesThePlayerPause() {
        Library(app).use { db ->
            val ch = db.prepare()
            for (mode in listOf(0, Pacing.NORMAL)) {
                val out = ByteArrayOutputStream()
                ArchiveAudio.export(app, db, listOf(ch), mode, out)
                val result = out.toByteArray()
                val wav = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(48000, wav.getInt(24))
                val padding =
                    if (mode == 0) 0 else 165 // 365ms dialogue join minus two silent 100ms clips.
                assertEquals(96 * (200 + padding), wav.getInt(40))
                assertEquals(44 + wav.getInt(40), result.size)
                assertEquals(result.size - 8, wav.getInt(4))
            }
        }
    }
}
