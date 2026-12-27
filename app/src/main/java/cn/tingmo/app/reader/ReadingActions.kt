package cn.tingmo.app

import android.view.KeyEvent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * Commands from gestures, hardware keys, the menu and the audio cursor share one navigation
 * history.
 */
internal class ReadingActions(
    val vm: Reader,
    val book: Book,
    val chapter: Chapter,
    val data: PageData,
    val session: ReadSession,
    val prefs: ReadingSettings,
    val window: ChapterStrip?,
    val playback: ReadingPlayback,
    private val raw: String?,
    private val surfaceState: MutableState<PageSurface?>,
    private val showArticle: (ArtMark) -> Unit,
) {
    var surface by surfaceState
    private val deck = playback.deck
    private val voice = playback.voice

    fun jump(id: Long, offset: Int, term: String = "", remember: Boolean = false) {
        if (remember) {
            if (session.history.size >= 30) session.history.removeFirst()
            session.history.addLast(chapter.id to session.anchor)
        }
        session.panel = ""
        session.menu = false
        session.selected = term
        session.anchor = offset
        if (session.chapter == id) {
            surface?.locate(offset)
            session.locates++
        } else {
            session.point = ReadingPoint()
            session.chapter = id
            if (window?.get(id) != null) surface?.locate(offset, id)
        }
    }

    fun adjacent(step: Int, fromPage: Boolean = false) {
        session.follow = false
        val dest = data.chapters.getOrNull(chapter.no - 1 + step)
        if (dest == null) {
            if (data.series?.neighbor(book.id, step) != null) {
                vm.turnVolume(book, step, step < 0 && fromPage)
                return
            }
            vm.say(if (step > 0) "已读到全书末尾" else "已经是第一章")
            session.auto = false
        } else jump(dest.id, if (step < 0 && fromPage) Int.MAX_VALUE else 0)
    }

    fun bookmark(offset: Int = session.anchor, quote: String? = null, source: Long = chapter.id) {
        val text = quote ?: raw?.drop(offset.coerceAtLeast(0))?.trimStart()?.take(96).orEmpty()
        val bookmarkChapter = data.chapters.firstOrNull { it.id == source } ?: chapter
        session.pending = Passage(bookmarkChapter.id, bookmarkChapter.title, offset, text)
        session.panel = "bookmark"
    }

    fun action(a: ReadAction) {
        when (a) {
            ReadAction.Previous -> {
                session.follow = false
                surface?.turn(-1)
            }
            ReadAction.Next -> {
                session.follow = false
                surface?.turn(1)
            }
            ReadAction.Menu -> session.menu = !session.menu
            ReadAction.BackChapter -> {
                session.follow = false
                adjacent(-1)
            }
            ReadAction.ForwardChapter -> {
                session.follow = false
                adjacent(1)
            }
            ReadAction.Bookmark -> bookmark()
            ReadAction.Catalog -> session.panel = "toc"
            ReadAction.Dark -> prefs.toggleNight()
            ReadAction.Auto -> {
                session.auto = !session.auto
                session.menu = false
                session.follow = false
            }
            ReadAction.Audio ->
                when {
                    voice != null -> vm.speech.toggle()
                    deck != null -> vm.app.deck?.toggle()
                    else -> vm.listenHere(chapter, true)
                }
            ReadAction.None -> Unit
        }
    }

    val handleKey: (KeyEvent) -> Boolean = { event ->
        val a = prefs.hardware(event.keyCode)
        if (
            a == null ||
                session.panel.isNotEmpty() ||
                (event.keyCode in 24..25 && playback.isPlaying && !prefs.flag("volumeAudio"))
        )
            false
        else {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                session.interactions++
                action(a)
            }
            true
        }
    }

    fun bindHandlers(view: PageSurface) {
        view.keyboard = handleKey
        view.point = { pt ->
            if (session.chapter == chapter.id || window?.get(session.chapter) != null) {
                val current = if (window != null) view.activeChapter else chapter.id
                if (session.chapter != current) session.chapter = current
                session.point = pt
                session.anchor = view.readingAnchor
                vm.record(book.id, current, session.anchor)
            }
        }
        view.edge = { step -> adjacent(step, true) }
        view.selectedText = { offset, text ->
            bookmark(offset, text, view.selectionChapter.takeIf { it > 0L } ?: chapter.id)
        }
        view.moreSelection = { offset, text, source ->
            vm.openSelection(
                view.selectionChapter.takeIf { it > 0L } ?: chapter.id,
                offset,
                text,
                source,
            )
        }
        view.article = { mark ->
            session.follow = false
            if (mark.kind == "jump") {
                val dest =
                    data.chapters.firstOrNull {
                        it.no == mark.target.substringBefore(':').toIntOrNull()
                    }
                if (dest != null)
                    jump(
                        dest.id,
                        mark.target.substringAfter(':').toIntOrNull() ?: 0,
                        remember = true,
                    )
                else vm.say("原文位置已变更")
            } else showArticle(mark)
        }
        view.gesture = {
            session.interactions++
            session.auto = false
        }
        view.drag = { session.follow = false }
        view.tapped = { i ->
            if (session.menu) session.menu = false
            else action(if (i == 4 || !prefs.flag("tap", true)) ReadAction.Menu else prefs.zone(i))
        }
    }
}
