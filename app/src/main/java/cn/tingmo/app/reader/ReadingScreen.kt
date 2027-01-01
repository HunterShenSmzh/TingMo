package cn.tingmo.app

import android.content.pm.ActivityInfo
import android.os.BatteryManager
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.*

class ReadSession(chapter: Long = 0, pos: Int = 0) {
    var chapter by mutableLongStateOf(chapter)
    var anchor = pos
    var selected by mutableStateOf("")
    var point by mutableStateOf(ReadingPoint(pos))
    var auto by mutableStateOf(false)
    var follow by mutableStateOf(false)
    var deckShown by mutableStateOf(false)
    var menu by mutableStateOf(false)
    var panel by mutableStateOf("")
    var pending by mutableStateOf<Passage?>(null)
    var locates by mutableIntStateOf(0)
    var interactions by mutableIntStateOf(0)
    val history = ArrayDeque<Pair<Long, Int>>()
}

@Composable
private fun UseReadingWindow(vm: Reader, style: Appearance, onKey: (KeyEvent) -> Boolean) {
    val activity = LocalActivity.current as? MainActivity ?: return
    val prefs = vm.preferences
    val session = vm.session
    val visible = session.menu || session.panel.isNotEmpty()
    val window = activity.window
    val bars = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    val old = remember(window) { window.attributes.screenBrightness }
    val oldLight =
        remember(window) {
            bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
        }
    val oldBehavior = remember(window) { bars.systemBarsBehavior }
    val event by rememberUpdatedState(onKey)
    DisposableEffect(activity) {
        activity.readerKey = { event(it) }
        onDispose {
            activity.readerKey = null
            window.attributes = window.attributes.apply { screenBrightness = old }
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            bars.show(WindowInsetsCompat.Type.systemBars())
            bars.systemBarsBehavior = oldBehavior
            bars.isAppearanceLightStatusBars = oldLight.first
            bars.isAppearanceLightNavigationBars = oldLight.second
            if (
                !activity.isChangingConfigurations &&
                    activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            )
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    val bright =
        if (prefs.flag("systemBrightness", true)) -1f else prefs.int("brightness", 52) / 100f
    val timeout = prefs.int("timeout")
    var timed by remember { mutableStateOf(false) }
    LaunchedEffect(timeout, session.interactions, session.menu, session.panel, session.chapter) {
        timed = timeout in 1..4
        if (timed) {
            delay(listOf(0, 1, 3, 5, 10)[timeout] * 60000L)
            timed = false
        }
    }
    val keep = timeout == 5 || timed || session.auto
    val portrait = prefs.int("orientation")
    val light = Color(style.page).luminance() > .45
    val hideTop = prefs.flag("hideTop") && !visible
    val hideBottom = prefs.flag("hideBottom") && !visible
    LaunchedEffect(bright, keep, portrait, light, hideTop, hideBottom) {
        window.attributes = window.attributes.apply { screenBrightness = bright }
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hideTop) bars.hide(WindowInsetsCompat.Type.statusBars())
        else bars.show(WindowInsetsCompat.Type.statusBars())
        if (hideBottom) bars.hide(WindowInsetsCompat.Type.navigationBars())
        else bars.show(WindowInsetsCompat.Type.navigationBars())
        bars.isAppearanceLightStatusBars = light
        bars.isAppearanceLightNavigationBars = light
        val orientation =
            when (portrait) {
                1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        if (activity.requestedOrientation != orientation)
            activity.requestedOrientation = orientation
    }
}

@Composable
private fun ReadTip(
    prefs: ReadingSettings,
    top: Boolean,
    book: Book,
    chapter: Chapter,
    pos: ReadingPoint,
    percentage: Float,
    ink: Color,
) {
    val label = if (top) "top" else "bottom"
    if (!prefs.flag("show$label", true)) return
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30000)
            now = System.currentTimeMillis()
        }
    }
    val time = remember(now) { SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(now)) }
    val battery =
        remember(now) {
            ctx.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }
    val options =
        listOf(
            "",
            book.name,
            chapter.title,
            time,
            if (battery in 0..100) "$battery%" else "",
            "${pos.index+1} / ${pos.count}",
            String.format(Locale.ROOT, "%.1f%%", percentage),
            "${chapter.chars} 字",
        )
    val base = if (top) listOf(2, 0, 3) else listOf(6, 5, 4)
    val slots = base.mapIndexed { i, v -> options.getOrElse(prefs.int("$label$i", v)) { "" } }
    val line = prefs.flag("line$label")
    Column(Modifier.fillMaxWidth().padding(horizontal = prefs.int("margin$label", 22).dp)) {
        if (line && !top) HorizontalDivider(color = ink.copy(.2f))
        Box(Modifier.fillMaxWidth().padding(vertical = prefs.int("space$label", 8).dp)) {
            slots.forEachIndexed { i, slotText ->
                val w = if (i == 1) .35f else if (slots[1].isEmpty()) .64f else .3f
                if (slotText.isNotBlank())
                    Text(
                        slotText,
                        Modifier.align(
                                listOf(
                                    Alignment.CenterStart,
                                    Alignment.Center,
                                    Alignment.CenterEnd,
                                )[i]
                            )
                            .fillMaxWidth(
                                if (slots[1].isEmpty() && i == 2 && slots[0].isNotEmpty()) .34f
                                else w
                            ),
                        color = ink.copy(.65f),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = listOf(TextAlign.Start, TextAlign.Center, TextAlign.End)[i],
                    )
            }
        }
        if (line && top) HorizontalDivider(color = ink.copy(.2f))
    }
}

@Composable
private fun ReadingActions.RememberReadingPosition() {
    fun save() {
        if (session.chapter == chapter.id && session.anchor != Int.MAX_VALUE)
            vm.record(book.id, chapter.id, session.anchor, true)
    }
    DisposableEffect(session) {
        onDispose {
            if (session.anchor != Int.MAX_VALUE)
                vm.record(book.id, session.chapter, session.anchor, true)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { save() }
    LaunchedEffect(session) {
        if (!prefs.flag("guided") && !session.follow) {
            session.menu = true
            prefs.put("guided", true)
        }
    }
}

@Composable
private fun ReadingActions.HandleReadingInput(style: Appearance) {
    UseReadingWindow(vm, style, handleKey)
    BackHandler {
        when {
            session.panel.isNotEmpty() -> session.panel = ""
            session.menu -> session.menu = false
            session.auto -> session.auto = false
            else -> vm.back()
        }
    }
}

@Composable
private fun ReadingActions.AutoTurnPages(style: Appearance) {
    val host = LocalLifecycleOwner.current
    val pageTime = prefs.int("autoTime", 14)
    val auto = session.auto && !session.menu && session.panel.isEmpty()
    LaunchedEffect(auto, chapter.id, surface, style.turn, pageTime) {
        val pane = surface ?: return@LaunchedEffect
        if (auto)
            host.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (style.turn == Turn.Scroll) {
                    var acc = 0f
                    while (isActive) {
                        delay(40)
                        acc += pane.height * 0.04f / pageTime
                        val distance = acc.toInt()
                        acc -= distance
                        if (distance > 0) pane.drift(distance)
                    }
                } else
                    while (isActive) {
                        delay(pageTime * 1000L)
                        pane.turn(1)
                    }
            }
    }
}

@Composable
private fun ReadingActions.ReadingFooter(
    style: Appearance,
    phase: ReadingPoint,
    fraction: Float,
    ink: Color,
    accent: Color,
    pageWork: Progress?,
) {
    when {
        playback.deck != null || playback.voice != null -> PlaybackControls(style, ink, accent)
        pageWork != null ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = accent, strokeWidth = 2.dp)
                Text(
                    pageWork.label,
                    Modifier.weight(1f),
                    color = ink,
                    fontSize = 14.sp,
                    maxLines = 2,
                )
                TextButton(vm::pause) { Text("暂停制作", color = accent) }
            }
        vm.speech.status != null -> EngineMini(vm)
        else -> ReadTip(prefs, false, book, chapter, phase, fraction, ink)
    }
}

@Composable
fun ReadingScreen(vm: Reader) {
    val data = vm.data
    val book = data.book!!
    val session = vm.session
    val prefs = vm.preferences
    val chapter = data.chapters.firstOrNull { it.id == session.chapter } ?: data.chapters.first()
    val style = prefs.appearance(book.id)
    val continuous = style.turn == Turn.Scroll && prefs.flag("continuous", true)
    val phase = session.point
    val totalBefore =
        remember(chapter.id, book.id) { data.chapters.take(chapter.no - 1).sumOf { it.chars } }
    val fraction =
        if (
            phase.index == phase.count - 1 &&
                chapter.no == book.count &&
                phase.count > 1 &&
                style.turn != Turn.Scroll
        )
            100f
        else
            100f * (totalBefore + phase.offset.coerceIn(0, chapter.chars)) /
                book.chars.coerceAtLeast(1)
    val ink = Color(style.ink)
    val dark = Color(style.page).luminance() < .35f
    var detail by remember(chapter.id) { mutableStateOf<ArtMark?>(null) }
    val body by
        produceState<Pair<Long, String>?>(null, chapter.id, vm.textRevision) {
            value = vm.io { chapter.id to vm.db.body(chapter.id) }
        }
    val raw = body?.takeIf { it.first == chapter.id }?.second
    val surfaceId = if (continuous) book.id else chapter.id

    val surfaceState = remember(surfaceId, continuous) { mutableStateOf<PageSurface?>(null) }
    val work by vm.app.active.collectAsStateWithLifecycle()
    val pageWork = work?.takeIf { it.ch == chapter.id && it.pageFirst > 0 }
    val cached by
        produceState<Pair<Long, List<Cue>>?>(null, chapter.id, chapter.marked, vm.textRevision) {
            value = vm.io {
                chapter.id to if (chapter.marked > 0) vm.db.lines(chapter.id) else emptyList()
            }
        }
    val lines = cached?.takeIf { it.first == chapter.id }?.second.orEmpty()

    val playback = rememberReadingPlayback(vm, book, chapter, session, raw, lines)
    val accent = if (dark) Night.primary else Day.primary
    val bg by
        produceState<android.graphics.Bitmap?>(null, style.pic) {
            value = if (style.pic > 0) vm.io { prefs.background() } else null
        }
    val face = remember(style.type.font, style.type.version) { prefs.typeface(style.type) }

    val layout =
        rememberReadingLayout(
            vm,
            data,
            book,
            chapter,
            session,
            style,
            continuous,
            surfaceState,
            raw,
            lines,
            dark,
            playback.deck?.takeIf { it.textOnly }?.ch?.id,
        )
    val actions =
        ReadingActions(
            vm,
            book,
            chapter,
            data,
            session,
            prefs,
            layout.window,
            playback,
            raw,
            surfaceState,
        ) {
            detail = it
        }
    actions.RememberReadingPosition()
    actions.HandleReadingInput(style)
    actions.AutoTurnPages(style)
    actions.FollowPlayback(layout.text)
    MaterialTheme(colorScheme = if (dark) Night else Day) {
        Box(Modifier.fillMaxSize().background(Color(style.page))) {
            bg?.let {
                Image(
                    it.asImageBitmap(),
                    null,
                    Modifier.matchParentSize(),
                    contentScale = ContentScale.Crop,
                    alpha = style.opacity / 100f,
                )
            }
            Column(Modifier.fillMaxSize()) {
                ReadTip(prefs, true, book, chapter, phase, fraction, ink)

                ReadingViewport(actions, layout.text, surfaceId, continuous, style, face, accent)
                actions.ReadingFooter(style, phase, fraction, ink, accent, pageWork)
            }
            ReadingMenu(actions, phase)
            ReadingPanel(vm, chapter, book, style) { a, b, c ->
                session.follow = false
                actions.jump(a, b, c, true)
            }
        }
        detail?.let { mark -> ArtDialog(mark) { detail = null } }
    }
}
