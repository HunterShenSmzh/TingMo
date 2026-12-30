package cn.tingmo.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

internal const val PLAYER_HIDE_MS = 5000L

/** Count idle time after the gesture ends. Let the transcript own its taps and drags. */
@Stable
internal class PlayerPanels {
    private var touch = false
    private var activity by mutableIntStateOf(0)
    private var hidden by mutableStateOf(false)

    fun reveal() {
        activity++
        hidden = false
    }

    val observe = Modifier.pointerInput(this) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touch = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                touch = false
                reveal()
            }
        }
    }

    @Composable
    fun immersive(playing: Boolean, onChange: (Boolean) -> Unit): Boolean {
        var resumed by remember { mutableStateOf(false) }
        LifecycleResumeEffect(this) {
            resumed = true
            onPauseOrDispose {
                resumed = false
                reveal()
            }
        }
        val keepVisible = !playing || !resumed
        val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
            PLAYER_HIDE_MS, containsIcons = true, containsText = true, containsControls = true
        ) ?: PLAYER_HIDE_MS
        LaunchedEffect(keepVisible, activity, timeout) {
            if (keepVisible) hidden = false
            else {
                delay(timeout)
                if (!touch) hidden = true
            }
        }
        val full = hidden && !keepVisible
        BackHandler(full, ::reveal)
        SideEffect { onChange(full) }
        val window = LocalActivity.current?.window
        if (full && window != null) DisposableEffect(window) {
            val bars = WindowCompat.getInsetsController(window, window.decorView)
            val oldBehavior = bars.systemBarsBehavior
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
            onDispose {
                bars.show(WindowInsetsCompat.Type.systemBars())
                bars.systemBarsBehavior = oldBehavior
            }
        }
        return full
    }
}

@Composable
internal fun PlayerBar(vm: Reader, s: Listening, short: Boolean, open: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
        val font = if (maxWidth < 360.dp) 16 else 18
        val titleWidth = with(LocalDensity.current) { font.sp.toDp() * 4 + 3.dp }
        val mix = s.sampleEnd == 0
        val count = 4 + (if (mix) 1 else 0) + (if (short) 1 else 0)
        // Theme controls are also available in playback settings on a very narrow display.
        val theme = maxWidth - titleWidth >= 40.dp * (count + 1)
        val width = ((maxWidth - titleWidth) / (count + if (theme) 1 else 0)).coerceIn(40.dp, 48.dp)
        @Composable
        fun button(icon: ImageVector, description: String, onClick: () -> Unit) {
            Box(Modifier.width(width), contentAlignment = Alignment.Center) {
                Act(icon, description, click = onClick)
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
            button(Icons.AutoMirrored.Rounded.ArrowBack, "返回", vm::back)
            Heading("正在收听", Modifier.weight(1f), size = font, limit = 1)
            if (short) button(Icons.Rounded.AutoStories, "读原文", vm::readAlong)
            if (theme) Box(Modifier.width(width), contentAlignment = Alignment.Center) {
                ThemeButton(vm)
            }
            button(Icons.Rounded.History, "收听记录") { open(5) }
            button(Icons.AutoMirrored.Rounded.QueueMusic, "播放队列") { open(3) }
            if (mix) button(Icons.Rounded.GraphicEq, "声音混合") { open(7) }
            button(Icons.Rounded.Tune, "播放设置") { open(1) }
        }
    }
}

@Composable
internal fun PlayingLineHeader(manager: Immersion, line: Cue, showTracks: Boolean) {
    val mix by manager.nowPlaying.collectAsStateWithLifecycle()
    val settings by manager.settings.collectAsStateWithLifecycle()
    val audible = showTracks && settings.enabled
    val song = if (audible) manager.music.names[mix.score] ?: scoreNames[mix.score] else null
    val room = if (audible) manager.effects.names[mix.scene] ?: sceneNames[mix.scene] else null
    val hit = if (audible && settings.effects) manager.effects.names[mix.shot] else null
    var last by remember(line.id) { mutableStateOf<String?>(null) }
    // Keep brief hits readable without reserving a second row or shifting the text.
    LaunchedEffect(hit, audible, settings.effects) {
        if (hit == null && audible && settings.effects && last != null) delay(800)
        last = hit
    }
    val shot = if (audible && settings.effects) hit ?: last else null
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val ambient = room.takeIf { shot == null || song == null || maxWidth >= 374.dp }
        val count = listOfNotNull(song, ambient, shot).size
        val cap = ((maxWidth - 98.dp) / count.coerceAtLeast(1)).coerceIn(50.dp, 106.dp)
        Row(Modifier.fillMaxWidth().heightIn(min = 24.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GraphicEq, null, Modifier.size(18.dp), tint = colors.primary)
            Spacer(Modifier.width(5.dp))
            Hint("${line.role} · ${moods[line.mood]}", Modifier.weight(1f), tint = colors.primary, limit = 1)
            if (song != null) TrackTag(Icons.Rounded.MusicNote, "背景音乐", song, cap)
            if (ambient != null) TrackTag(Icons.Rounded.Waves, "环境音", ambient, cap)
            if (shot != null) TrackTag(Icons.Rounded.Bolt, "音效", shot, cap, true)
        }
    }
}

@Composable
private fun TrackTag(icon: ImageVector, label: String, name: String, max: Dp, accent: Boolean = false) {
    val tint = if (accent) colors.onPrimaryContainer else colors.onSurfaceVariant
    Row(
        Modifier.widthIn(max = max).padding(start = 5.dp)
            .then(if (accent) Modifier.background(colors.primaryContainer, CircleShape) else Modifier)
            .padding(horizontal = if (accent) 5.dp else 0.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, label, Modifier.size(15.dp), tint = tint)
        Spacer(Modifier.width(2.dp))
        Text(name, color = tint, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, letterSpacing = 0.sp)
    }
}
