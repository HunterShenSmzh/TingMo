package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

internal val Day =
    lightColorScheme(
        primary = Color(0xFFAD432E),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFFFE4D8),
        onPrimaryContainer = Color(0xFF772C1D),
        secondary = Color(0xFF416065),
        tertiaryContainer = Color(0xFFCDECE6),
        onTertiaryContainer = Color(0xFF20544E),
        secondaryContainer = Color(0xFFF8DFD4),
        onSecondaryContainer = Color(0xFF8F301E),
        background = Color(0xFFF8F6F2),
        onBackground = Color(0xFF252327),
        surface = Color(0xFFFFFEFC),
        onSurface = Color(0xFF252327),
        surfaceDim = Color(0xFFEAE5DE),
        surfaceBright = Color.White,
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFFCFAF7),
        surfaceContainer = Color(0xFFF1EDE7),
        surfaceContainerHigh = Color(0xFFF5EFE7),
        surfaceContainerHighest = Color(0xFFEAE5DF),
        surfaceVariant = Color(0xFFF0EBE5),
        onSurfaceVariant = Color(0xFF716963),
        outline = Color(0xFF978E87),
        outlineVariant = Color(0xFFE5DFD7),
        inverseSurface = Color(0xFF2E2A28),
        inverseOnSurface = Color.White,
    )
internal val Night =
    darkColorScheme(
        primary = Color(0xFFFFAB8D),
        onPrimary = Color(0xFF562213),
        primaryContainer = Color(0xFF57342B),
        onPrimaryContainer = Color(0xFFFFDAC8),
        secondary = Color(0xFFA2CBD2),
        tertiaryContainer = Color(0xFF1D403D),
        onTertiaryContainer = Color(0xFFAFF0E3),
        secondaryContainer = Color(0xFF52332A),
        onSecondaryContainer = Color(0xFFFFBEA2),
        background = Color(0xFF171719),
        onBackground = Color(0xFFF3EDE7),
        surface = Color(0xFF232325),
        onSurface = Color(0xFFF3EDE7),
        surfaceContainerLow = Color(0xFF212123),
        surfaceContainer = Color(0xFF2B2829),
        surfaceContainerHigh = Color(0xFF302D2F),
        surfaceContainerHighest = Color(0xFF393536),
        surfaceVariant = Color(0xFF353133),
        onSurfaceVariant = Color(0xFFC1B7B2),
        outline = Color(0xFF968984),
        outlineVariant = Color(0xFF423C3B),
    )
val colors
    @Composable get() = MaterialTheme.colorScheme
val regular = RoundedCornerShape(20.dp)
val small = RoundedCornerShape(12.dp)
val pagePadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 32.dp)
val gap = Arrangement.spacedBy(12.dp)

@Composable
fun Hint(
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = colors.onSurfaceVariant,
    limit: Int = Int.MAX_VALUE,
) {
    Text(
        text,
        modifier,
        color = tint,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.sp,
        maxLines = limit,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun Heading(title: String, modifier: Modifier = Modifier, size: Int = 18, limit: Int = 2) {
    Text(
        title,
        modifier,
        fontSize = size.sp,
        lineHeight = (size + 7).sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-.25).sp,
        maxLines = limit,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun Panel(
    modifier: Modifier = Modifier,
    color: Color = colors.surface,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), shape = regular, color = color) {
        Column(
            Modifier.padding(17.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
            content = content,
        )
    }
}

@Composable
fun Act(icon: ImageVector, label: String, enabled: Boolean = true, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled) { Icon(icon, label) }
}

@Composable
fun MainButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    click: () -> Unit,
) {
    Button(
        click,
        modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = RoundedCornerShape(15.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, letterSpacing = 0.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InkSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val fraction =
        ((value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f, 1f)
    val tint = if (enabled) colors.primary else colors.onSurface.copy(alpha = .32f)
    Slider(
        value,
        onValueChange,
        modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        thumb = { Box(Modifier.size(16.dp).background(tint, CircleShape)) },
        track = {
            Box(
                Modifier.height(5.dp)
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(colors.outlineVariant)
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(tint))
            }
        },
    )
}

@Composable
fun Chips(choices: List<String>, selected: Int, select: (Int) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ChipOptions(choices, selected, select)
    }
}

@Composable
internal fun WrappedChips(choices: List<String>, selected: Int, select: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChipOptions(choices, selected, select)
    }
}

@Composable
internal fun ChipOptions(choices: List<String>, selected: Int, select: (Int) -> Unit) {
    choices.forEachIndexed { i, s ->
        FilterChip(
            i == selected,
            { select(i) },
            { Text(s, fontWeight = if (i == selected) FontWeight.Bold else FontWeight.Normal) },
            shape = small,
            border = null,
            colors =
                FilterChipDefaults.filterChipColors(
                    containerColor = colors.surfaceContainer,
                    labelColor = colors.onSurfaceVariant,
                    selectedContainerColor = colors.primaryContainer,
                    selectedLabelColor = colors.onPrimaryContainer,
                ),
        )
    }
}

// Keep the actions together on a second line when the title needs the space.
@Composable
internal fun AdaptiveToolbar(
    modifier: Modifier = Modifier,
    title: @Composable RowScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, content = title)
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
fun Bar(title: String, back: (() -> Unit)? = null, slot: @Composable RowScope.() -> Unit = {}) {
    AdaptiveToolbar(
        Modifier.padding(start = if (back == null) 20.dp else 6.dp, end = 10.dp)
            .heightIn(min = 62.dp),
        title = {
            if (back != null) Act(Icons.AutoMirrored.Rounded.ArrowBack, "返回", click = back)
            Heading(title, size = if (back != null) 19 else 26, limit = 1)
        },
        actions = slot,
    )
}

@Composable
fun Confirm(title: String, body: String, button: String, close: () -> Unit, click: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Heading(title) },
        text = { Text(body, Modifier.verticalScroll(rememberScrollState()), lineHeight = 23.sp) },
        confirmButton = { TextButton(click) { Text(button) } },
        dismissButton = { TextButton(close) { Text("取消") } },
    )
}

@Composable
internal fun rememberCoverImage(
    book: Book,
    initial: android.graphics.Bitmap? = null,
): android.graphics.Bitmap? {
    val app = LocalContext.current.applicationContext as? TingMo ?: return null
    val changes by app.db.changes.collectAsStateWithLifecycle()
    return key(book.id) {
        val cover by
            produceState<android.graphics.Bitmap?>(initial, changes) {
                value =
                    withContext(Dispatchers.IO) {
                        app.db.coverImage(book.id)?.let { ArtBitmaps.decode(app, it, 384) }
                    }
            }
        cover
    }
}

@Composable
fun Cover(book: Book, w: Int = 68, image: android.graphics.Bitmap? = rememberCoverImage(book)) {
    BookJacket(book.name, w, image)
}

@Composable
internal fun BookJacket(title: String, w: Int, image: android.graphics.Bitmap? = null) {
    Box(
        Modifier.width(w.dp)
            .height((w * 1.38f).dp)
            .clip(RoundedCornerShape(5.dp, 11.dp, 11.dp, 5.dp))
    ) {
        if (image != null) {
            Image(
                image.asImageBitmap(),
                "$title 封面",
                Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
            return@Box
        }
        ClothCover(Modifier.fillMaxSize(), title.hashCode())
        Box(Modifier.fillMaxHeight().width(5.dp).background(Color.Black.copy(.12f)))
        val glyphs = title.filterNot { it.isWhitespace() }.codePoints().limit(10).toArray()
        val step = 1.11f / glyphs.size.coerceAtLeast(6)
        Text(
            glyphs.take(9).joinToString("\n") { String(Character.toChars(it)) } +
                if (glyphs.size > 9) "\n⋮" else "",
            Modifier.padding(start = (w * .16f).dp, top = (w * .12f).dp),
            color = Color.White,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            fontSize = (w * step * .81f / LocalDensity.current.fontScale).sp,
            lineHeight = (w * step / LocalDensity.current.fontScale).sp,
            maxLines = 10,
        )
    }
}

@Composable
internal fun ThemeButton(vm: Reader) {
    val night = colors.background.luminance() < .35f
    Act(
        if (night) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
        if (night) "切换到日间模式" else "切换到夜间模式",
    ) {
        vm.preferences.choose(if (night) 1 else 2)
    }
}

@Composable
internal fun ThemeOptions(vm: Reader) {
    Heading("全局外观", size = 16)
    Chips(listOf("跟随系统", "日间", "夜间"), vm.preferences.mode, vm.preferences::choose)
}
