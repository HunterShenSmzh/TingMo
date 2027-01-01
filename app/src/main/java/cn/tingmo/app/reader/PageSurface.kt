package cn.tingmo.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.text.*
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import androidx.core.view.isVisible
import kotlin.math.*
import kotlinx.coroutines.*

data class ReadingPoint(val offset: Int = 0, val index: Int = 0, val count: Int = 1)

/** Use the very same TextView layout for reading, pagination, hit testing and text selection. */
@SuppressLint("ViewConstructor")
class PageSurface(context: Context, private val partner: Boolean = false) : FrameLayout(context) {
    private val text = ReadingTextView(context)
    private val scroller =
        object : ScrollView(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent?) =
                scrolling && super.onInterceptTouchEvent(ev)

            // PageSurface handles clicks and accessibility for both paging and scrolling.
            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(ev: MotionEvent?) = scrolling && super.onTouchEvent(ev)

            override fun requestChildRectangleOnScreen(
                child: View,
                rect: Rect,
                immediate: Boolean,
            ) = scrolling && super.requestChildRectangleOnScreen(child, rect, immediate)
        }
    private var sheet: PageText? = null
    private var strip: ChapterStrip? = null
    private var localFirst = 0
    private var restoreLine: Pair<Int, Int>? = null
    var activeChapter = 0L
        private set

    var selectionChapter = 0L
        private set

    private var rightPage: PageSurface? = null
    private val columns
        get() = if (rightPage == null) 1 else 2

    private val leaf
        get() = current.index * columns

    private val gutter
        get() = (resources.displayMetrics.density * 24).roundToInt()

    private val imageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val decoder = Dispatchers.IO.limitedParallelism(2)
    private val visibleImages = mutableMapOf<ArtSpan, Job?>()
    private var images = emptyList<ArtSpan>()
    private var scrolling = false
    private var docStyle: Appearance? = null
    private var breaks = intArrayOf(0, 1)
    private var current = ReadingPoint()
    private var anchor = 0
    val readingAnchor
        get() = if (preview != null) previewAnchor else anchor

    private var atStart = false
    private var atEnd = false
    private var oldWidth = 0
    private var oldHeight = 0
    private var reset = true
    private var moving = false
    private var oldPage: Bitmap? = null
    private var fraction = 1f
    private var direction = 1
    private var animator: ValueAnimator? = null
    private var preview: ReadingPoint? = null
    private var previewAnchor = 0
    private var tracking = false
    private var pullY = .78f
    private var velocity: VelocityTracker? = null
    private val fold = PageFold()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var initialX = 0f
    private var initialY = 0f
    private var selected = false
    private var dragged = false
    private var touching = false
    private var lastMotion = 0L
    val scrollSettled
        get() =
            !touching &&
                !text.hasSelection() &&
                android.os.SystemClock.uptimeMillis() - lastMotion > 120

    var keyboard: (KeyEvent) -> Boolean = { false }

    override fun dispatchKeyEvent(event: KeyEvent) =
        keyboard(event) || super.dispatchKeyEvent(event)

    var point: (ReadingPoint) -> Unit = {}
    var edge: (Int) -> Unit = {}
    var tapped: (Int) -> Unit = {}
    var gesture: () -> Unit = {}
    var drag: () -> Unit = {}
    var selectedText: (Int, String) -> Unit = { _, _ -> }
    var moreSelection: (Int, String, IntArray) -> Unit = { _, _, _ -> }
    var article: (ArtMark) -> Unit = {}

    init {
        scroller.isVerticalScrollBarEnabled = false
        scroller.overScrollMode = OVER_SCROLL_NEVER
        text.includeFontPadding = false
        text.gravity = Gravity.TOP or Gravity.START
        text.setPadding(0, 0, 0, 0)
        scroller.addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scroller.setOnScrollChangeListener { _, _, y, _, _ ->
            if (scrolling && !moving && !reset && text.layout != null) {
                lastMotion = android.os.SystemClock.uptimeMillis()
                val layout = text.layout
                val line = layout.getLineForVertical(y)
                report(line)
            }
        }
        text.customSelectionActionModeCallback =
            object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu
                        .add(Menu.NONE, 1107, 0, "摘录")
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    menu
                        .add(Menu.NONE, 1108, 1, "更多操作")
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    if (item.itemId != 1107 && item.itemId != 1108) return false
                    val start = min(text.selectionStart, text.selectionEnd)
                    val end = max(text.selectionStart, text.selectionEnd)
                    if (start >= 0 && end > start) {
                        val section = strip?.at(start)
                        selectionChapter = section?.id ?: 0L
                        val limit = minOf(end, section?.end?.coerceAtLeast(start) ?: end)
                        fun original(i: Int) = section?.original(i) ?: sheet?.original(i) ?: 0
                        val raw = IntArray(limit - start + 1)
                        val selection = buildString {
                            for (i in start until limit) if (text.text[i] != '\uFFFC') {
                                raw[length] = original(i)
                                append(text.text[i])
                            }
                            raw[length] = original(limit)
                        }
                        if (selection.isNotBlank()) {
                            if (item.itemId == 1107) selectedText(raw[0], selection)
                            else moreSelection(raw[0], selection, raw.copyOf(selection.length + 1))
                        }
                    }
                    mode.finish()
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) {}
            }
    }

    fun bind(
        content: PageText,
        settings: Appearance,
        font: Typeface,
        pos: Int,
        spread: Boolean = false,
        pages: ChapterStrip? = null,
        chapter: Long = 0L,
    ) {
        val two = spread && !partner && settings.turn != Turn.Scroll
        if (sheet === content && docStyle == settings && two == (rightPage != null)) return
        finishTurn()
        val changed =
            sheet !== content ||
                docStyle?.type != settings.type ||
                docStyle?.turn != settings.turn ||
                two != (rightPage != null)
        if (two) {
            val other =
                rightPage
                    ?: PageSurface(context, true).also { column ->
                        rightPage = column
                        column.selectedText = { a, b -> selectedText(a, b) }
                        column.moreSelection = { a, b, source -> moreSelection(a, b, source) }
                        addView(column, LayoutParams(1, LayoutParams.MATCH_PARENT, Gravity.END))
                    }
            other.bind(content, settings, font, pos)
        } else
            rightPage?.let {
                removeView(it)
                rightPage = null
            }
        restoreLine = null
        if (
            changed && pages != null && chapter == activeChapter && docStyle?.type == settings.type
        ) {
            val before = strip?.get(chapter)
            val after = pages[chapter]
            val layout = text.layout
            if (
                before != null &&
                    after != null &&
                    layout != null &&
                    before.page.text.length == after.page.text.length
            ) {
                val line = layout.getLineForVertical(scroller.scrollY)
                val local = layout.getLineStart(line) - before.start
                if (local in 0..after.page.text.length)
                    restoreLine =
                        (after.start + local) to (scroller.scrollY - layout.getLineTop(line))
            }
        }
        strip = pages
        activeChapter = chapter
        docStyle = settings
        text.setTextColor(settings.ink)
        text.highlightColor = 0x7067aa96
        if (!changed) {
            invalidate()
            return
        }
        val t = settings.type
        reset = true
        releaseImages()
        sheet = content
        images =
            (content.text as? Spanned)
                ?.getSpans(0, content.text.length, ArtSpan::class.java)
                ?.toList()
                .orEmpty()
        scrolling = settings.turn == Turn.Scroll
        anchor = pos
        text.setTextIsSelectable(t.select)
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.size.toFloat())
        text.letterSpacing = t.letter / 100f
        text.setLineSpacing(t.line * resources.displayMetrics.density, 1f)
        text.typeface = font
        configureParagraph(t.justify)
        text.text = content.text
        requestLayout()
    }

    // SDK 36 annotates these setters with LineBreaker (API 29). The Layout constants
    // available on API 26 have the same values: simple/none = 0, inter-word = 1.
    @SuppressLint("WrongConstant")
    private fun configureParagraph(justify: Boolean) {
        text.breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        text.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        text.justificationMode =
            if (justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val full = MeasureSpec.getSize(widthMeasureSpec)
        val width = if (rightPage != null) maxOf(1, (full - gutter) / 2) else full
        scroller.layoutParams.width = if (rightPage == null) LayoutParams.MATCH_PARENT else width
        rightPage?.layoutParams?.width = width
        if (images.isNotEmpty()) {
            var changed = false
            for (span in images) {
                val w = if (span.entry.plate) width - 2 else (width * .88f).toInt()
                val h = (height * (if (span.entry.plate) .88f else .72f)).toInt()
                if (span.resize(w, h)) changed = true
            }
            if (changed) {
                text.text = sheet?.text
                rightPage?.text?.text = sheet?.text
            }
        }
        val padding = if (scrolling) 0 else height
        if (text.paddingBottom != padding) text.setPadding(0, 0, 0, padding)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        moving = true
        super.onLayout(changed, l, t, r, b)
        moving = false
        val layout = text.layout ?: return
        if (sheet == null || height <= 0 || width <= 0 || layout.lineCount == 0) return
        if (reset || oldWidth != width || oldHeight != height) {
            finishTurn()
            val plates =
                images
                    .filter { it.entry.plate }
                    .map { layout.getLineForOffset((text.text as Spanned).getSpanStart(it)) }
                    .toSet()
            breaks =
                pageBreaks(IntArray(layout.lineCount + 1) { layout.getLineTop(it) }, height, plates)
            reset = false
            oldWidth = width
            oldHeight = height
            val keep = restoreLine
            restoreLine = null
            if (keep != null && scrolling) {
                val top = layout.getLineTop(layout.getLineForOffset(keep.first)) + keep.second
                scrollPosition(top)
            } else locate(anchor)
        }
    }

    private fun scrollPosition(top: Int, focus: Long? = null) {
        val layout = text.layout ?: return
        moving = true
        scroller.scrollTo(0, top)
        moving = false
        report(layout.getLineForVertical(scroller.scrollY), focus = focus)
    }

    private fun leafAt(line: Int) =
        breaks.binarySearch(line).let { index ->
            (if (index >= 0) index else -index - 2).coerceIn(0, breaks.size - 2)
        }

    private fun report(
        line: Int,
        retain: Int? = null,
        notify: Boolean = true,
        focus: Long? = null,
    ) {
        val layout = text.layout ?: return
        val i = line.coerceIn(0, layout.lineCount - 1)
        val start = layout.getLineStart(i)
        val end = scrolling && !scroller.canScrollVertically(1)
        val window = strip
        val section =
            when {
                focus != null -> window?.get(focus)
                end && window?.lastInBook == true && scroller.scrollY > 0 -> window.sections.last()
                else -> window?.at(start)
            }
        val offset = section?.original(start) ?: sheet?.original(start) ?: return
        if (section != null) {
            activeChapter = section.id
            localFirst = leafAt(layout.getLineForOffset(section.start))
            val last =
                leafAt(layout.getLineForOffset((section.end - 1).coerceAtLeast(section.start)))
            current =
                ReadingPoint(
                    offset,
                    if (end) last - localFirst
                    else (leafAt(i) - localFirst).coerceIn(0, last - localFirst),
                    last - localFirst + 1,
                )
        } else {
            localFirst = 0
            current =
                ReadingPoint(
                    offset,
                    if (end) breaks.size - 2 else leafAt(i) / columns,
                    (breaks.size - 2) / columns + 1,
                )
        }
        anchor = retain?.takeIf { it in 0..(sheet?.source?.lastOrNull() ?: 0) } ?: offset
        updateImages()
        if (notify) point(current)
    }

    fun locate(offset: Int, chapter: Long = activeChapter) {
        anchor = offset
        activeChapter = chapter
        if (reset) return
        val layout = text.layout ?: return
        val display = strip?.get(chapter)?.displayed(offset) ?: sheet?.displayed(offset) ?: return
        val line = layout.getLineForOffset(display)
        if (scrolling) scrollPosition(layout.getLineTop(line), chapter)
        else showPage(leafAt(line) / columns, false, offset)
    }

    internal fun underline(speech: SpokenSpan?, color: Int) {
        val range = sheet?.let { speech?.displayed(it, strip, activeChapter) }
        text.underline(range, color)
        rightPage?.text?.underline(range, color)
    }

    /** Leave the page still while the cue fits. If it moves offscreen keep a little context. */
    internal fun reveal(speech: SpokenSpan, cursor: Int? = null) {
        val range = speech.displayed(sheet ?: return, strip, activeChapter) ?: return
        val at = cursor ?: speech.start
        if (reset) {
            anchor = at
            activeChapter = speech.chapter
            return
        }
        val layout = text.layout ?: return
        val line = layout.getLineForOffset(range.first)
        val offset =
            if (cursor == null) range.first
            else
                (strip?.get(speech.chapter)?.displayed(at) ?: sheet?.displayed(at) ?: range.first)
                    .coerceIn(range)
        val focusLine = layout.getLineForOffset(offset)
        if (!scrolling) {
            if (leafAt(focusLine) / columns != current.index)
                showPage(leafAt(focusLine) / columns, false, at)
            else anchor = at
            return
        }
        val top = layout.getLineTop(line)
        val bottom = layout.getLineBottom(layout.getLineForOffset(range.last))
        if (cursor != null && bottom - top > height && height > 0) {
            val focus = (layout.getLineTop(focusLine) + layout.getLineBottom(focusLine)) / 2f
            val target = top - transcriptTop(height, bottom - top, focus - top)
            if (target != scroller.scrollY || speech.chapter != activeChapter)
                scrollPosition(target, speech.chapter)
            return
        }
        if (
            top < scroller.scrollY ||
                bottom > scroller.scrollY + height ||
                speech.chapter != activeChapter
        ) {
            val room = (height - (bottom - top)).coerceIn(0, height / 5)
            val floor =
                strip?.get(speech.chapter)?.let {
                    layout.getLineTop(layout.getLineForOffset(it.start))
                } ?: 0
            scrollPosition(maxOf(floor, top - room), speech.chapter)
        }
    }

    fun page(number: Int) {
        if (reset) return
        val target = number.coerceIn(0, current.count - 1)
        if (scrolling) {
            if (target == 0) locate(0)
            else scrollPosition(text.layout.getLineTop(breaks[localFirst + target]))
        } else showPage(target, false)
    }

    fun turn(step: Int) {
        if (reset) return
        if (scrolling) {
            if (!scroller.canScrollVertically(step)) edge(step)
            else scroller.smoothScrollBy(0, step * max(height / 2, height - text.lineHeight))
        } else {
            val next = current.index + step
            if (next < 0 || next >= current.count) edge(step) else showPage(next, true)
        }
    }

    fun drift(pixels: Int) {
        if (!scrolling || touching || text.hasSelection() || reset) return
        if (scroller.canScrollVertically(1)) scroller.scrollBy(0, pixels) else edge(1)
    }

    private fun showPage(page: Int, animated: Boolean, retain: Int? = null) {
        finishTurn()
        val animate = animated && capture(page)
        positionPage(page, retain)
        if (animate) animateTo(1f)
        invalidate()
    }

    private fun positionPage(page: Int, retain: Int?, notify: Boolean = true) {
        val layout = text.layout ?: return
        val line = breaks[page * columns]
        moving = true
        scroller.scrollTo(0, layout.getLineTop(line))
        moving = false
        rightPage?.let { other ->
            val next = page * columns + 1
            other.visibility = if (next < breaks.size - 1) VISIBLE else INVISIBLE
            if (other.isVisible) other.page(next)
        }
        report(line, retain, notify)
    }

    private fun capture(page: Int): Boolean {
        if (reset || scrolling || docStyle?.turn == Turn.Instant || width * height !in 1..5_000_000)
            return false
        direction = if (page > current.index) 1 else -1
        oldPage =
            createBitmap(width, height).also {
                val canvas = Canvas(it)
                canvas.drawColor(docStyle!!.page)
                drawPage(canvas)
            }
        pullY = .78f
        fraction = 0f
        return true
    }

    private fun animateTo(end: Float) {
        animator =
            ValueAnimator.ofFloat(fraction, end).apply {
                duration =
                    ((if (docStyle?.turn == Turn.Curl) 340 else 220) * abs(end - fraction))
                        .roundToLong()
                        .coerceAtLeast(75)
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    fraction = it.animatedValue as Float
                    if (it.animatedFraction >= 1f) finishTurn()
                    invalidate()
                }
                start()
            }
    }

    private fun trackFold(dx: Float, y: Float) {
        if (reset || scrolling || selected || hasSelection() || docStyle?.turn != Turn.Curl) return
        if (!tracking) {
            val target = current.index + (if (dx < 0) 1 else -1)
            if (target !in 0 until current.count || !capture(target)) return
            preview = current
            previewAnchor = anchor
            tracking = true
            positionPage(target, null, false)
        }
        fraction = (-dx * direction / width).coerceIn(0f, 1f)
        pullY = (y / height).coerceIn(0f, 1f)
        invalidate()
    }

    private fun releaseFold(commit: Boolean) {
        tracking = false
        if (commit) {
            preview = null
            point(current)
        }
        animateTo(if (commit) 1f else 0f)
    }

    private fun finishTurn() {
        animator?.removeAllUpdateListeners()
        animator?.cancel()
        animator = null
        oldPage = null
        fraction = 1f
        tracking = false
        val prev = preview
        preview = null
        if (prev != null && !reset && prev.index in 0 until current.count)
            positionPage(prev.index, previewAnchor, false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateImages()
    }

    override fun onDetachedFromWindow() {
        velocity?.recycle()
        velocity = null
        finishTurn()
        releaseImages()
        super.onDetachedFromWindow()
    }

    private fun releaseImages() {
        imageScope.coroutineContext.cancelChildren()
        visibleImages.keys.forEach { it.bitmap = null }
        visibleImages.clear()
    }

    // TextView can record many pages into one hardware display list. Use the actual
    // viewport, not draw callbacks or the cache contents, to decide which images to load.
    // Both columns share the same spans and are managed by the left page.
    private fun updateImages() {
        if (partner || reset || images.isEmpty() || height <= 0) return
        val layout = text.layout ?: return
        val chars = text.text as? Spanned ?: return
        val top = scroller.scrollY
        val first = if (scrolling) layout.getLineForVertical(top) else breaks[leaf]
        val end =
            if (scrolling) layout.getLineForVertical(top + height - 1) + 1
            else breaks[minOf(leaf + columns, breaks.lastIndex)]
        val visible =
            chars.getSpans(
                layout.getLineStart(first),
                layout.getLineStart(end),
                ArtSpan::class.java,
            )
        val iter = visibleImages.iterator()
        while (iter.hasNext()) {
            val (span, job) = iter.next()
            if (span !in visible) {
                job?.cancel()
                span.bitmap = null
                iter.remove()
            }
        }
        for (span in visible) {
            if (span in visibleImages || span.failed) continue
            val id = span.entry.target
            val cached = ArtBitmaps.find(id, 1200)
            if (cached != null) {
                visibleImages[span] = null
                displayImage(span, cached)
            } else
                visibleImages[span] = imageScope.launch {
                    val bitmap = withContext(decoder) { ArtBitmaps.decode(context, id, 1200) }
                    displayImage(span, bitmap)
                }
        }
    }

    private fun displayImage(span: ArtSpan, bitmap: Bitmap?) {
        span.bitmap = bitmap
        span.failed = bitmap == null
        refreshImage(span)
        rightPage?.refreshImage(span)
    }

    // A selectable TextView caches display lists per text block. Invalidate the span as well
    // as the view, otherwise a placeholder can persist after decoding on hardware canvases.
    private fun refreshImage(span: ArtSpan) {
        val chars = text.text as? Spannable
        if (chars != null && chars.getSpanStart(span) >= 0) {
            val token = object : android.text.style.UpdateAppearance {}
            chars.setSpan(
                token,
                chars.getSpanStart(span),
                chars.getSpanEnd(span),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            chars.removeSpan(token)
        }
        text.invalidate()
        invalidate()
    }

    private fun articleAt(viewX: Float, y: Float): ArtMark? {
        rightPage?.let {
            if (viewX >= it.left && viewX < it.right)
                return if (it.isVisible) it.articleAt(viewX - it.left, y) else null
        }
        val x = viewX - scroller.left
        val spans = text.text as? Spanned ?: return null
        val layout = text.layout ?: return null
        var line = layout.getLineForVertical(scroller.scrollY + y.toInt())
        if (!scrolling && !reset) {
            val first = breaks[leaf]
            val end = breaks[leaf + 1]
            val spare = height - layout.getLineTop(end) + layout.getLineTop(first)
            if (
                docStyle?.type?.bottomAlign == true &&
                    current.index < current.count - 1 &&
                    end - first > 1 &&
                    spare > 0
            ) {
                line =
                    (first until end).lastOrNull { i ->
                        layout.getLineTop(i) - scroller.scrollY +
                            spare * (i - first).toFloat() / (end - first - 1) <= y
                    } ?: return null
            }
            if (line !in first until end) return null
        }
        val start = layout.getLineStart(line)
        val end = layout.getLineEnd(line)
        val hits = spans.getSpans(start, end, ArtTap::class.java)
        val slop = resources.displayMetrics.density * 9f
        hits
            .firstOrNull { hit -> hit.bounds?.let { x in it.left - slop..it.right + slop } == true }
            ?.let {
                return it.entry
            }
        if (x !in layout.getLineLeft(line)..layout.getLineRight(line)) return null
        return hits
            .firstOrNull { tap ->
                val begin = maxOf(start, spans.getSpanStart(tap))
                val finish = minOf(end, spans.getSpanEnd(tap))
                val left = layout.getPrimaryHorizontal(begin)
                val right =
                    if (finish == end) layout.getLineRight(line)
                    else layout.getPrimaryHorizontal(finish)
                val margin = if (tap.entry.kind == "note") slop else 0f
                x in minOf(left, right) - margin..maxOf(left, right) + margin
            }
            ?.entry
    }

    private fun drawPage(canvas: Canvas) {
        val layout = text.layout
        if (scrolling || layout == null || reset || leaf + 1 >= breaks.size) {
            super.dispatchDraw(canvas)
            return
        }
        val first = breaks[leaf].coerceAtMost(layout.lineCount - 1)
        val end = breaks[leaf + 1].coerceAtMost(layout.lineCount)
        val used = layout.getLineTop(end) - layout.getLineTop(first)
        val count = end - first
        if (
            docStyle?.type?.bottomAlign == true &&
                current.index < current.count - 1 &&
                count >= 2 &&
                used < height
        ) {
            // Distribute the spare pixels between lines without stretching glyphs.
            for (i in first until end) canvas.withSave {
                val top = layout.getLineTop(i) - scroller.scrollY
                translate(0f, (height - used) * (i - first).toFloat() / (count - 1))
                clipRect(0, top, width, layout.getLineTop(i + 1) - scroller.scrollY)
                drawChild(canvas, scroller, drawingTime)
            }
        } else
            canvas.withSave {
                clipRect(0, 0, width, used)
                drawChild(canvas, scroller, drawingTime)
            }
        rightPage?.let {
            if (it.isVisible) drawChild(canvas, it, drawingTime)
            paint.color = (docStyle!!.ink and 0xffffff) or 0x30000000
            canvas.drawLine(width * .5f, height * .06f, width * .5f, height * .94f, paint)
            paint.color = Color.BLACK
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val bitmap = oldPage
        if (bitmap == null) {
            drawPage(canvas)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        val x = -direction * w * fraction
        when (docStyle?.turn) {
            Turn.Slide -> {
                canvas.withSave {
                    translate(x + direction * w, 0f)
                    drawPage(canvas)
                }
                canvas.drawBitmap(bitmap, x, 0f, null)
            }
            Turn.Curl -> {
                drawPage(canvas)
                fold.draw(canvas, bitmap, direction, fraction, pullY, docStyle!!.page)
            }
            else -> {
                drawPage(canvas)
                canvas.drawBitmap(bitmap, x, 0f, null)
                val edge = if (direction == 1) w + x else x
                paint.shader =
                    LinearGradient(
                        edge,
                        0f,
                        edge + direction * 40f,
                        0f,
                        0x30000000,
                        0,
                        Shader.TileMode.CLAMP,
                    )
                canvas.drawRect(edge - 40, 0f, edge + 40, h, paint)
                paint.shader = null
            }
        }
    }

    private fun hasSelection() = text.hasSelection() || rightPage?.text?.hasSelection() == true

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (partner) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                finishTurn()
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                initialX = event.x
                initialY = event.y
                atStart = !scroller.canScrollVertically(-1)
                atEnd = !scroller.canScrollVertically(1)
                selected = hasSelection()
                dragged = false
                touching = true
                gesture()
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                if (
                    !dragged && (abs(event.x - initialX) > slop || abs(event.y - initialY) > slop)
                ) {
                    dragged = true
                    drag()
                }
                val dx = event.x - initialX
                if (tracking || dragged && abs(dx) > abs(event.y - initialY) * 1.4f)
                    trackFold(dx, event.y)
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                velocity?.recycle()
                velocity = null
                if (tracking) releaseFold(false)
            }
        }
        super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            touching = false
            velocity?.addMovement(event)
            velocity?.computeCurrentVelocity(1000)
            val speed = -(velocity?.xVelocity ?: 0f) * direction
            velocity?.recycle()
            velocity = null
            val dx = event.x - initialX
            val dy = event.y - initialY
            if (tracking) {
                val threshold = resources.displayMetrics.density * 550
                releaseFold(
                    !hasSelection() &&
                        speed > -threshold &&
                        (fraction >= .27f || speed > threshold && -direction * dx > slop * 2)
                )
                return true
            }
            val short = event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
            if (!selected && !hasSelection()) {
                if (!dragged && short) {
                    articleAt(initialX, initialY)?.let {
                        article(it)
                        performClick()
                        return true
                    }
                    val col = (initialX * 3 / width).toInt().coerceIn(0, 2)
                    val row = (initialY * 3 / height).toInt().coerceIn(0, 2)
                    tapped(row * 3 + col)
                    performClick()
                } else if (abs(dx) > max(3f * slop, width * .08f) && abs(dx) > abs(dy) * 1.4f)
                    turn(if (dx < 0) 1 else -1)
                else if (abs(dy) > max(4f * slop, height * .09f) && abs(dy) > abs(dx) * 1.4f) {
                    if (!scrolling) turn(if (dy < 0) 1 else -1)
                    else if (dy < 0 && atEnd) edge(1) else if (dy > 0 && atStart) edge(-1)
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
