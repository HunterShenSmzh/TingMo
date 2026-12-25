package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import kotlinx.coroutines.*

internal data class ReadingLayout(val text: PageText?, val window: ChapterStrip?)

/** Keep a stable surface across chapter boundaries only in continuous scroll mode. */
@Composable
internal fun rememberReadingLayout(
    vm: Reader,
    data: PageData,
    book: Book,
    chapter: Chapter,
    session: ReadSession,
    style: Appearance,
    continuous: Boolean,
    surfaceState: State<PageSurface?>,
    raw: String?,
    lines: List<Cue>,
): ReadingLayout {
    val prefs = vm.preferences
    val surface by surfaceState
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val speakerMode = prefs.int("speakerMode", 1)
    val fontPx = with(density) { 1.sp.toPx() }
    val hit = session.selected
    val roleNames = remember(data.people) { data.people.map { it.name } }
    val labels =
        remember(lines, speakerMode) {
            if (speakerMode == 0) emptyList()
            else lines.map { Cue(it.id, it.text, it.role, start = it.start) }
        }
    val rendered by
        produceState<Pair<Long, PageText>?>(
            null,
            chapter.id,
            raw,
            style.type,
            hit,
            fontPx,
            density.density,
            labels,
            speakerMode,
            roleNames,
            vm.textRevision,
            continuous,
        ) {
            if (!continuous && raw != null)
                value = vm.io {
                    val marks = vm.db.chapterArt(chapter.id)
                    chapter.id to
                        typesetFiltered(
                                chapter.title,
                                marks.readingBody(raw),
                                style.type,
                                density.density,
                                fontPx,
                                hit,
                                vm.db.filters(chapter.book),
                            )
                            .withSpeakers(raw, labels, speakerMode, roleNames)
                            .withArt(ctx, marks)
                }
        }
    val stitched by
        produceState<ChapterStrip?>(
            null,
            continuous,
            chapter.id,
            chapter.marked,
            book.count,
            style.type,
            hit,
            fontPx,
            density.density,
            speakerMode,
            roleNames,
            vm.textRevision,
        ) {
            if (!continuous) {
                value = null
                return@produceState
            }
            // Crossing a boundary only changes the chapter indicator. Re-centre after the scroll
            // settles.
            if (value?.get(chapter.id) != null) {
                delay(210)
                while (!session.auto && surface?.scrollSettled == false) delay(90)
            }
            val nearby = neighbours(data.chapters, chapter.no - 1)
            value = vm.io {
                val filters = vm.db.filters(chapter.book)
                val pages = nearby.map { item ->
                    val source = vm.db.body(item.id)
                    val speakers =
                        if (item.marked > 0 && speakerMode > 0) vm.db.lines(item.id)
                        else emptyList()
                    val marks = vm.db.chapterArt(item.id)
                    item.id to
                        typesetFiltered(
                                item.title,
                                marks.readingBody(source),
                                style.type,
                                density.density,
                                fontPx,
                                hit,
                                filters,
                            )
                            .withSpeakers(source, speakers, speakerMode, roleNames)
                            .withArt(ctx, marks)
                }
                ChapterStrip(pages, nearby.last().id == data.chapters.last().id)
            }
        }
    val window = stitched?.takeIf { continuous && it[chapter.id] != null }
    val table =
        if (continuous) window?.merged else rendered?.takeIf { it.first == chapter.id }?.second

    return ReadingLayout(table, window)
}

@Composable
internal fun ColumnScope.ReadingViewport(
    actions: ReadingActions,
    table: PageText?,
    surfaceId: Long,
    continuous: Boolean,
    style: Appearance,
    face: android.graphics.Typeface,
    accent: Color,
) =
    with(actions) {
        val spoken = playback.spoken
        val t = style.type
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val x = (maxWidth.value / 4).roundToInt()
            val y = (maxHeight.value / 5).roundToInt()
            val spread =
                style.turn != Turn.Scroll && maxWidth > maxHeight && prefs.flag("spread", true)
            if (table != null)
                key(surfaceId, continuous) {
                    AndroidView(
                        factory = { PageSurface(it).also { view -> surface = view } },
                        modifier =
                            Modifier.fillMaxSize()
                                .padding(
                                    minOf(x, t.left).dp,
                                    minOf(y, t.top).dp,
                                    minOf(x, t.right).dp,
                                    minOf(y, t.bottom).dp,
                                )
                                .clip(RectangleShape)
                                .semantics { contentDescription = "阅读正文" },
                        update = { view ->
                            bindHandlers(view)
                            view.bind(
                                table,
                                style,
                                face,
                                session.anchor,
                                spread,
                                window,
                                chapter.id,
                            )
                            view.underline(spoken, accent.toArgb())
                        },
                    )
                }
            else CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
