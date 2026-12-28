package cn.tingmo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Exercises the production composable in an offscreen scene, not a native window or file chooser.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class WorkbenchRenderTest {
    @get:Rule val temp = TemporaryFolder()

    private fun label(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap(::nodes)

    @Test
    fun importedBookRendersInRealWorkbench() = runBlocking {
        val source = temp.newFile("工作台样例.txt")
        source.writeText("第一章 雨\n风吹过窗台。\n第二章 风\n树叶𠀀落在石阶。")
        Library(temp.newFolder()).use { library ->
            var busy by mutableStateOf(false)
            val scene =
                ImageComposeScene(width = 1100, height = 760, coroutineContext = coroutineContext) {
                    DesktopTheme { Workbench(library, source, busy, { busy = it }) { null } }
                }
            try {
                val deadline = System.nanoTime() + 10_000_000_000L
                var rendered = false
                do {
                    scene.render().use { image ->
                        val text =
                            scene.semanticsOwners
                                .flatMap { nodes(it.rootSemanticsNode) }
                                .flatMap(::label)
                        if (
                            text.any { it.contains("01  第一章 雨") } &&
                                text.any { it.contains("02  第二章 风") } &&
                                text.any { it.contains("导入完成") }
                        ) {
                            assertEquals(1100, image.width)
                            assertEquals(760, image.height)
                            val bytes =
                                image.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
                            assertTrue(bytes.size > 2000)
                            System.getProperty("tingmo.preview")?.let {
                                java.io.File(it).writeBytes(bytes)
                            }
                            rendered = true
                        }
                    }
                    if (!rendered) delay(20)
                } while (!rendered && System.nanoTime() < deadline)
                assertTrue("实际工作台未显示导入完成及章节目录", rendered)
                val id = library.books().single().id
                assertEquals("风吹过窗台。", library.passage(id, 1).body)
                val second =
                    scene.semanticsOwners
                        .flatMap { nodes(it.rootSemanticsNode) }
                        .first { label(it).any { value -> value.contains("02  第二章 风") } }
                assertTrue(
                    second.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
                )
                val chapterDeadline = System.nanoTime() + 10_000_000_000L
                var selected = false
                do {
                    scene.render().use {
                        val text =
                            scene.semanticsOwners
                                .flatMap { nodes(it.rootSemanticsNode) }
                                .flatMap(::label)
                        selected =
                            text.any { value -> value == "第二章 风" } &&
                                text.any { value -> value.contains("已记录章节位置") }
                    }
                    if (!selected) delay(20)
                } while (!selected && System.nanoTime() < chapterDeadline)
                assertTrue("第二章未显示", selected)
                assertEquals(Reading(2, 0), library.reading(id))
                val body = "树叶𠀀落在石阶。"
                assertEquals(body, library.passage(id, 2).body)
                val anchor = body.indexOf("𠀀") + "𠀀".length
                val field =
                    scene.semanticsOwners
                        .flatMap { nodes(it.rootSemanticsNode) }
                        .first {
                            it.config.getOrNull(SemanticsProperties.EditableText)?.text == body
                        }
                assertTrue(
                    field.config
                        .getOrNull(SemanticsActions.SetSelection)
                        ?.action
                        ?.invoke(anchor, anchor, false) == true
                )
                scene.render().close()
                val save =
                    scene.semanticsOwners
                        .flatMap { nodes(it.rootSemanticsNode) }
                        .first { label(it).any { value -> value == "保存光标位置" } }
                assertTrue(
                    save.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
                )
                val saveDeadline = System.nanoTime() + 10_000_000_000L
                do {
                    scene.render().close()
                    if (library.reading(id) != Reading(2, anchor) || busy) delay(20)
                } while (
                    (library.reading(id) != Reading(2, anchor) || busy) &&
                        System.nanoTime() < saveDeadline
                )
                assertEquals(Reading(2, anchor), library.reading(id))
            } finally {
                scene.close()
            }
        }
    }
}
