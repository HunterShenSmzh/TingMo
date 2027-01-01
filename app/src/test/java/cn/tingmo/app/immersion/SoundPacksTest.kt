package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SoundPacksTest {
    @get:Rule val tmp = TemporaryFolder()
    private val group = SoundPack.AMBIENCE
    private val original = group.tracks.keys.intersect(soundHashes.keys)
    private val tracks = original.associate { "$it.mp3" to it.toByteArray() }
    private val hashes =
        group.tracks.keys.associateWith {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b ->
                "%02x".format(b)
            }
        }
    private val store by lazy { SoundFiles(tmp.newFolder("assets"), hashes) }

    private fun zip(files: Map<String, ByteArray> = tracks): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((name, data) in files) {
                out.putNextEntry(ZipEntry(name))
                out.write(data)
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun unifiedArchiveIsTransactionalAndStillRecognizesSinglePacks() {
        val dir = tmp.newFolder("all")
        val index = "wx_knock\t${"tap".digest()}\tshot\t敲门\t有人敲门\n"
        val score = scoreIds.associate { "$it.mp3" to it.toByteArray() }
        val notices = mapOf("AUDIO-LICENSE.md" to "音频资源非商业许可".toByteArray())
        fun present(sound: String, docs: Map<String, ByteArray> = notices) = zip(linkedMapOf(
            SoundPack.AMBIENCE.archive to zip(),
            SoundPack.MUSIC.archive to zip(score),
            SoundPack.EFFECTS.archive to zip(linkedMapOf(
                EFFECT_INDEX to index.toByteArray(),
                "wx_knock.mp3" to sound.toByteArray(),
            )),
        ) + docs)
        fun open(bytes: ByteArray) = SoundFiles(
            dir, hashes + scoreIds.associateWith { it.digest() }, effectDigest = index.digest(),
            bundleDigest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) },
        )
        val good = present("tap")
        val library = open(good)
        assertEquals(setOf(group), library.installArchive(zip().inputStream()))
        val broken = present("bad")
        assertThrows(IllegalArgumentException::class.java) {
            open(broken).installArchive(broken.inputStream())
        }
        assertTrue(library.ready(group))
        assertFalse(library.ready(SoundPack.MUSIC))
        assertEquals(SoundPack.entries.toSet(), library.installArchive(good.inputStream()))
        assertTrue(SoundPack.entries.all(library::ready))
        for (docs in listOf(
            emptyMap(),
            notices + ("AUDIO-LICENSE.md" to byteArrayOf()),
            notices + ("AUDIO-LICENSE.md" to ByteArray(65537)),
            notices + ("unexpected" to byteArrayOf(1)),
        )) {
            val invalid = present("tap", docs)
            assertThrows(IllegalArgumentException::class.java) {
                open(invalid).installArchive(invalid.inputStream())
            }
            assertTrue(SoundPack.entries.all(library::ready))
        }
        assertThrows(IllegalArgumentException::class.java) {
            val altered = present("tap", mapOf("AUDIO-LICENSE.md" to "changed".toByteArray()))
            library.installArchive(altered.inputStream())
        }
        assertTrue(dir.renameTo(dir.resolveSibling("all.old")))
        dir.resolveSibling("all.import").writeBytes(good.copyOf(10))
        val partial = dir.resolveSibling("all.incoming").also { assertTrue(it.mkdir()) }
        partial.resolve(group.nameOnDisk + ".tmp").writeBytes(byteArrayOf(1))
        library.recoverImport()
        assertEquals(listOf("all"), tmp.root.list()!!.toList())
        assertTrue(SoundPack.entries.all(library::ready))
        assertThrows(IllegalArgumentException::class.java) {
            library.installArchive(good.copyOf(good.size / 2).inputStream())
        }
        assertTrue(SoundPack.entries.all(library::ready))
        assertEquals(listOf("all"), tmp.root.list()!!.toList())
    }

    @Test
    fun versionFollowsVerifiedIndexesAfterIndividualChanges() {
        val current = mapOf(
            SoundPack.AMBIENCE to PackStatus(1, indexDigest = AMBIENCE_DIGEST),
            SoundPack.MUSIC to PackStatus(1, indexDigest = SCORE_DIGEST),
            SoundPack.EFFECTS to PackStatus(1, indexDigest = EFFECT_DIGEST),
        )
        assertEquals("v3", current.bundleVersion())
        val reviewed = current + (SoundPack.EFFECTS to PackStatus(1, indexDigest = REVIEWED_EFFECT_DIGEST))
        assertEquals("v3 扩充前", reviewed.bundleVersion())
        val prior = current + (SoundPack.AMBIENCE to PackStatus(1, indexDigest = PRE_REVIEW_AMBIENCE_DIGEST))
        assertNull(prior.bundleVersion())
        val unfiltered = prior + (SoundPack.EFFECTS to PackStatus(1, indexDigest = PRE_REVIEW_EFFECT_DIGEST))
        assertEquals("v3 复听前", unfiltered.bundleVersion())
        val preview = prior + (SoundPack.EFFECTS to PackStatus(1, indexDigest = PREVIEW_EFFECT_DIGEST))
        assertEquals("v3 试听版", preview.bundleVersion())
        val previous = prior + (SoundPack.EFFECTS to PackStatus(1, indexDigest = V6_EFFECT_DIGEST))
        assertEquals("v2", previous.bundleVersion())
        for (pack in SoundPack.entries) assertNull((current - pack).bundleVersion())
        val mixed = current + (SoundPack.AMBIENCE to PackStatus(1, indexDigest = LEGACY_AMBIENCE_DIGEST))
        assertNull(mixed.bundleVersion())
        val old = mixed + (SoundPack.EFFECTS to PackStatus(1, indexDigest = CURATED_EFFECT_DIGEST))
        assertEquals("v1", old.bundleVersion())
        assertNull((old + (SoundPack.MUSIC to PackStatus(1))).bundleVersion())
    }

    @Test
    fun releaseAssetRedirectFollowsWithoutServiceHeadersAndRefusesWrongArchives() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = "http://127.0.0.1:${server.port}/releases/download/test"
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/assets/sound.zip"))
            server.enqueue(MockResponse().setBody(Buffer().write(zip())))
            assertThrows(IllegalArgumentException::class.java) {
                fetchPack(base, null) { store.installArchive(it, bundleOnly = true) }
            }
            for (path in listOf("/releases/download/test/TingMo-Immersive-v3.zip", "/assets/sound.zip")) {
                val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals(path, request.path)
                assertEquals("GET", request.method)
                assertEquals(0L, request.bodySize)
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
                assertNull(request.getHeader("api-key"))
            }
            assertFalse(store.ready(group))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun publishedCatalogPinsEachLayerExactlyOnce() {
        val ids = SoundPack.entries.flatMap { it.tracks.keys }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(original + scoreIds, soundHashes.keys)
        assertEquals(6, original.size)
        assertEquals(14, sceneIds.size)
        assertEquals(sceneIds, ambienceTags.keys)
        assertTrue(soundHashes.values.all { it.matches(Regex("[0-9a-f]{64}")) })
        assertNotEquals(SoundPack.MUSIC.archive, group.archive)
    }

    @Test
    fun expandedAmbienceVerifiesBeforeReplacingTheOriginalSixTracks() {
        val index = hashes.entries.joinToString("") { (id, hash) -> "$id\t$hash\n" }
        val expanded = linkedMapOf(AMBIENCE_INDEX to index.toByteArray()) +
            sceneIds.associate { "$it.mp3" to it.toByteArray() }
        val store = SoundFiles(tmp.newFolder("expanded"), hashes, ambienceDigest = index.digest())
        store.install(group, zip().inputStream())
        assertEquals(original, store.files(group).keys)
        for (invalid in listOf(
            expanded - AMBIENCE_INDEX,
            expanded - "env_thunder.mp3",
            expanded + ("env_falls.mp3" to "wrong".toByteArray()),
            expanded + (AMBIENCE_INDEX to index.replace("env_rail", "../rail").toByteArray()),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                store.install(group, zip(invalid).inputStream())
            }
            assertTrue(store.ready(group))
            assertEquals(original, store.files(group).keys)
        }
        store.install(group, zip(expanded).inputStream())
        assertTrue(store.ready(group))
        assertEquals(sceneIds, store.files(group).keys)
        store.install(group, zip().inputStream())
        assertEquals(original, store.files(group).keys)
        store.remove(group)
        assertFalse(store.ready(group))
    }

    @Test
    fun musicCategoriesAreOptionalForLegacyIndexes() {
        val old = "calm\t${"calm".digest()}\t静谧\t休憩\t25\n"
        val next = "bg_n_letter\t${"bg_n_letter".digest()}\t家书\t思乡\t32\t家庭与情感\n"
        val tracks = ScoreLibrary.parse(old + next).tracks
        assertEquals("", tracks.getValue("calm").category)
        assertEquals("家庭与情感", tracks.getValue("bg_n_letter").category)
    }

    @Test
    fun stagedInstallVerifiesEveryTrackAndRemovesIndependently() {
        assertFalse(store.ready(group))
        store.install(group, zip(tracks + ("CREDITS.md" to "CC0".toByteArray())).inputStream())
        assertTrue(store.ready(group))
        assertFalse(store.ready(SoundPack.MUSIC))
        store.files(group).getValue("rain").writeText("changed")
        assertFalse(store.ready(group))
        store.install(group, zip().inputStream())
        assertTrue(store.ready(group))
        store.remove(group)
        assertFalse(store.ready(group))
        assertTrue(tmp.root.resolve("assets").listFiles()!!.isEmpty())
    }

    @Test
    fun badNameMissingWrongPackWrongHashAndOversizeCannotReplaceWorkingAudio() {
        store.install(group, zip().inputStream())
        val invalid =
            listOf(
                tracks - "rain.mp3",
                tracks + ("rain.mp3" to "wrong".toByteArray()),
                tracks + ("../escape" to "bad".toByteArray()),
                tracks + ("calm.mp3" to "extra".toByteArray()),
                tracks + ("CREDITS.md" to ByteArray(65537)),
                tracks + ("sea.mp3" to ByteArray(2097153)),
            )
        for (files in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                store.install(group, zip(files).inputStream())
            }
            assertTrue(store.ready(group))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.install(SoundPack.MUSIC, zip().inputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.install(group, ByteArray(12 * 1024 * 1024 + 1).inputStream())
        }
        assertEquals(listOf(group.nameOnDisk), tmp.root.resolve("assets").list()!!.toList())
    }

    @Test
    fun musicUpgradePinsItsIndexAndRejectsIncompleteReplacement() {
        val group = SoundPack.MUSIC
        val id = "bg_dawn"
        val legacy = scoreIds.associateWith { it.digest() }
        val tracks = scoreIds.associate { "$it.mp3" to it.toByteArray() }
        val index = "$id\t${id.digest()}\t初晴\t温暖\t28\n"
        val archive = linkedMapOf(SCORE_INDEX to index.toByteArray(), "$id.mp3" to id.toByteArray())
        val store = SoundFiles(tmp.newFolder("music"), legacy, scoreDigest = index.digest())
        store.install(group, zip(tracks).inputStream())
        assertEquals(scoreIds, store.files(group).keys)
        for (invalid in listOf(
            archive - "$id.mp3",
            archive + ("$id.mp3" to byteArrayOf(1)),
            archive + (SCORE_INDEX to index.replace("初晴", "未知").toByteArray()),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                store.install(group, zip(invalid).inputStream())
            }
            assertTrue(store.ready(group))
            assertEquals(scoreIds, store.files(group).keys)
        }
        store.install(group, zip(archive).inputStream())
        assertTrue(store.ready(group))
        assertEquals("初晴", store.music().names[id])
        store.remove(group)
        assertFalse(store.ready(group))
    }

    @Test
    fun downloadUsesOnlyThePackPathAndFailuresKeepExistingCopy() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = "http://127.0.0.1:${server.port}/audio/"
        fun fetch() = fetchPack(base, group) { store.install(group, it) }
        try {
            server.enqueue(MockResponse().setBody(Buffer().write(zip())))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("not audio"))
            fetch()
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertEquals("/audio/TingMo-ambience-v3.zip", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
            assertEquals(0L, request.bodySize)
            assertThrows(IllegalArgumentException::class.java) { fetch() }
            assertThrows(IllegalArgumentException::class.java) { fetch() }
        } finally {
            server.shutdown()
        }
        assertThrows(IOException::class.java) { fetch() }
        assertTrue(store.ready(group))
        assertThrows(IllegalArgumentException::class.java) {
            fetchPack("http://example.invalid", group) {}
        }
    }
}
