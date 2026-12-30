package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EffectLibraryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val sound = "data".toByteArray()

    private fun digest(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private val hash = digest(sound)
    private val index =
        "md_knock\t$hash\tshot\t敲门\t敲了敲门|敲门\n" +
            "md_gate\t$hash\tshot\t铁门\t敲门环\n" +
            "nt_river\t$hash\tloop\t溪水\t溪水潺潺\n"
    private val library = EffectLibrary.parse(index)
    private val settings = ImmersionSettings(effects = true)
    private val timeline = SceneTimeline().apply { useEffects(library) }

    @Test
    fun stereoPackSupportsAllGroupsAndStopsOnExit() {
        val rows = (1..500).joinToString("") {
            val group = listOf("ax", "dx", "sx", "rx")[it % 4]
            "${group}_$it\t$hash\tshot\t音效$it\t触发第${it}号\n"
        }
        val parsed = EffectLibrary.parse(rows)
        assertEquals(500, parsed.names.size)
        assertEquals("ax_500", parsed.match("触发第500号", false))
        assertTrue(SoundPack.EFFECTS.maxBytes > SoundPack.AMBIENCE.maxBytes)
        assertEquals("TingMo-effects-v6.zip", SoundPack.EFFECTS.archive)
        val loop = EffectLibrary.parse("ax_army\t$hash\tloop\t行军\t军队入城\n")
        timeline.useEffects(loop)
        val lines = listOf(Cue(1, "军队入城。"), Cue(2, "脚步声渐远。"))
        assertEquals("ax_army", timeline.at(lines, 0, settings).scene)
        assertEquals("", timeline.at(lines, 1, settings).scene)
    }

    @Test
    fun expandedIndexPreservesDistinctIdsAndVocabularyForMatchingNames() {
        val rows = (1..1184).joinToString("") {
            val (group, kind) = listOf("fy" to "shot", "wd" to "shot", "bd" to "loop", "em" to "sting")[it % 4]
            "${group}_$it\t$hash\t$kind\t同名\t触发第${it}号\t市井与日常\t1100\n"
        }
        val parsed = EffectLibrary.parse(rows)
        assertEquals(1184, parsed.names.size)
        assertEquals("fy_1184", parsed.match("触发第1184号", false))
        assertEquals("bd_2", parsed.match("触发第2号", true))
        assertTrue("em_3" in parsed.stings)
        assertEquals(listOf("触发第1号"), parsed.tags["wd_1"])
        assertEquals("市井与日常", parsed.categories["wd_1"])
        assertEquals(1100, parsed.durations.getValue("wd_1"))
        assertEquals(listOf("敲了敲门", "敲门"), library.tags["md_knock"])
        assertTrue(library.durations.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            EffectLibrary.parse(rows.replaceFirst("\t1100\n", "\t-1\n"))
        }
    }

    @Test
    fun interruptedUpgradeRestoresPreviousPack() {
        val root = tmp.newFolder("recover")
        val store = SoundFiles(root, effectDigest = digest(index.toByteArray()))
        val pack = SoundPack.EFFECTS
        store.install(pack, archive().inputStream())
        val live = root.resolve(pack.nameOnDisk)
        assertTrue(live.renameTo(root.resolve(pack.nameOnDisk + ".previous")))
        assertTrue(store.ready(pack))
        assertTrue(live.isDirectory)
    }

    @Test
    fun oneShotIsNotInheritedByDialogueOrNextSentence() {
        val lines = listOf(Cue(1, "溪水潺潺。"), Cue(2, "他敲了敲门。"), Cue(3, "敲门。", "阿青"), Cue(4, "第二天。"))
        assertEquals(SceneMix("nt_river", "", "md_knock"), timeline.at(lines, 1, settings))
        assertEquals(SceneMix("nt_river"), timeline.at(lines, 2, settings))
        assertEquals(SceneMix(), timeline.at(lines, 3, settings))
        assertEquals("md_knock", timeline.at(lines, 1, settings).shot)
        assertEquals(
            SceneMix("rain", "", "md_knock"),
            timeline.at(lines, 1, settings.copy(scene = "rain")),
        )
        timeline.useEffects(EffectLibrary.Empty)
        assertEquals(SceneMix(), timeline.at(lines, 1, settings))
    }

    @Test
    fun mentionForecastAndNegationDoNotTriggerSounds() {
        for (text in
            listOf("“敲门。”", "他没有敲门。", "要是他敲门怎么办？", "他打算敲门。", "不要敲门。", "他回忆起敲门声。", "别敲门。")) {
            assertEquals(text, "", timeline.at(listOf(Cue(1, text)), 0, settings).shot)
        }
        assertEquals("md_gate", library.match("他敲门环。", false))
        assertEquals("md_knock", timeline.at(listOf(Cue(1, "识别成功后他敲了敲门。")), 0, settings).shot)
    }

    @Test
    fun oldDirectorStillControlsExistingLayersAndEffectsCanWorkWithoutAModel() {
        val cue =
            Cue(
                1,
                "他敲门。",
                hints =
                    LineHints(keepScene = true, keepScore = true, scene = "rain", score = "calm"),
            )
        assertEquals(
            SceneMix("rain", "calm", "md_knock"),
            timeline.at(listOf(cue), 0, ImmersionSettings("auto", "auto", effects = true)),
        )
        assertEquals(SceneMix(), timeline.at(listOf(cue), 0, ImmersionSettings()))
        assertFalse(settings.sceneHints || settings.scoreHints)
    }

    @Test
    fun indexRejectsBadPathsMissingFieldsDuplicateTagsAndUnknownTypes() {
        for (broken in
            listOf(
                index + index,
                index.replace("md_gate", "../escape"),
                index.replace("shot", "track"),
                "md_gate",
                index.replace("敲门环", "敲门"),
            )) {
            assertThrows(IllegalArgumentException::class.java) { EffectLibrary.parse(broken) }
        }
    }

    private fun archive(manifest: String = index, content: ByteArray = sound): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { z ->
            fun add(name: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
            add(EFFECT_INDEX, manifest.toByteArray())
            for (key in library.names.keys) add("$key.mp3", content)
        }
        return output.toByteArray()
    }

    @Test
    fun bothIndexAndIndividualAudioArePinned() {
        val store = SoundFiles(tmp.newFolder("audio"), effectDigest = digest(index.toByteArray()))
        val pack = SoundPack.EFFECTS
        store.install(pack, archive().inputStream())
        assertEquals(library.names, store.effects().names)
        assertTrue(store.ready(pack))
        assertThrows(IllegalArgumentException::class.java) {
            store.install(pack, archive(index + "!").inputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.install(pack, archive(content = byteArrayOf(7)).inputStream())
        }
        assertTrue(store.ready(pack))
        store.remove(pack)
        assertFalse(store.ready(pack))
    }
}
