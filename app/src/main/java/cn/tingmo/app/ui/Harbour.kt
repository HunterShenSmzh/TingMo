package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

@Composable
internal fun InkMark() {
    val ink = colors.primary
    Canvas(Modifier.padding(end = 9.dp).size(30.dp)) {
        val u = size.width / 30
        drawCircle(ink)
        listOf(6, 13, 19, 11, 7).forEachIndexed { i, n ->
            val x = (7 + i * 4) * u
            drawLine(
                Color.White,
                Offset(x, (15 - n * .5f) * u),
                Offset(x, (15 + n * .5f) * u),
                2.35f * u,
                StrokeCap.Round,
            )
        }
    }
}

private val skies =
    listOf(
        listOf(0xFF292B49, 0xFF986566, 0xFFF6AF79, 0xFF463950),
        listOf(0xFF123C43, 0xFF3D8481, 0xFFDBBC8D, 0xFF143237),
        listOf(0xFF612F38, 0xFFB9553B, 0xFFF5BA70, 0xFF431F2B),
        listOf(0xFF232C4B, 0xFF507799, 0xFFBDCEE0, 0xFF15253E),
        listOf(0xFF422D4F, 0xFF875F80, 0xFFE4A28F, 0xFF32233E),
    )

/** Alternative printed jackets for books without artwork. */
@Composable
internal fun ClothCover(modifier: Modifier, key: Int) {
    val seed = key and Int.MAX_VALUE
    val palette = skies[seed % skies.size].map { Color(it) }
    if (seed % 3 == 0) {
        Harbour(modifier, key)
        return
    }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val foil = Color(0xFFFFDEA1)
        drawRect(Brush.linearGradient(listOf(palette[0], palette[1], palette[3])))
        if (seed % 3 == 1) {
            val c = Offset(w * .76f, h * .55f)
            for (i in 1..9) drawCircle(
                foil.copy(.25f + i * .045f),
                w * (.14f + i * .045f),
                c,
                style = Stroke(w * .007f),
            )
            drawCircle(foil, w * .11f, c)
            drawCircle(palette[0], w * .098f, c + Offset(.045f * w, -.02f * h))
            drawCircle(foil, w * .027f, c + Offset(-w * .21f, h * .187f))
        } else {
            drawCircle(foil, w * .135f, Offset(w * .68f, h * .39f))
            for (i in 0..12) {
                val y = h * (.62f + .032f * i)
                val line =
                    Path().apply {
                        moveTo(.08f * w, y)
                        cubicTo(
                            w * .52f,
                            y - h * .26f,
                            w * .55f,
                            y + h * .11f,
                            w * 1.05f,
                            y - h * .18f,
                        )
                    }
                drawPath(line, foil.copy(.75f - i * .036f), style = Stroke(w * .009f))
            }
        }
        drawRect(Brush.horizontalGradient(listOf(palette[0], palette[0].copy(0f)), 0f, w * .55f))
        drawLine(foil.copy(.48f), Offset(.095f * w, 0f), Offset(.095f * w, h), w * .008f)
    }
}

/** A dusk harbour, shared by the blank shelf, the resume banner and cloth-bound covers. */
@Composable
internal fun Harbour(
    modifier: Modifier,
    key: Int = 0,
    wide: Boolean = false,
    raised: Boolean = false,
) {
    val palette = skies[(key and Int.MAX_VALUE) % skies.size].map { Color(it) }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val u = minOf(w, h)
        val cx = if (wide) .775f else .687f
        val sun = Color(0xFFFFE4AC)
        val ink = palette[3]
        fun p(x: Float, y: Float) = Offset(w * x, h * y)
        drawRect(
            Brush.verticalGradient(
                0f to palette[0],
                .36f to palette[1],
                .61f to palette[2],
                1f to ink,
            )
        )
        val center = p(cx, .426f)
        drawCircle(
            Brush.radialGradient(listOf(sun.copy(.45f), Color.Transparent), center, u * .42f),
            u * .42f,
            center,
        )
        drawCircle(sun, u * .15f, center)
        for (i in 1..35) {
            val x = ((i * 37) % 79 + 10) / 100f
            val y = ((i * 43) % 37 + 1) / 100f
            drawCircle(Color.White.copy(if (i % 3 == 0) .65f else .3f), u * .003f, p(x, y))
        }
        for (layer in 0..3) {
            val path = Path()
            path.moveTo(0f, h * .7f)
            for (i in 0..100) {
                val x = i / 100f
                val rise = kotlin.math.abs(x - cx)
                val noise =
                    kotlin.math.sin(i * .23f + layer * 2) +
                        .4f * kotlin.math.cos(i * .47f + layer) +
                        .16f * kotlin.math.sin(i * 1.24f)
                val y = .52f + .038f * layer + noise * .027f - rise * (.32f - .025f * layer)
                path.lineTo(x * w, y * h)
            }
            path.lineTo(w, h * .655f)
            path.lineTo(0f, h * .655f)
            path.close()
            drawPath(path, lerp(palette[1], ink, layer / 3f).copy(alpha = .6f + layer * .13f))
        }
        drawRect(
            Brush.verticalGradient(listOf(lerp(palette[1], palette[2], .55f), ink), .64f * h, h),
            p(0f, .64f),
            Size(w, h * .36f),
        )
        for (i in 1..74) {
            val x = (i * 39 % 79 + 10) / 100f
            val y = .646f + (i * 71 % 93) / 285f
            drawLine(
                if (i % 3 == 0) ink.copy(.25f) else sun.copy(.18f),
                p(x, y),
                p(x + .046f, y),
                u * .0028f,
            )
        }
        for (i in 0..24) {
            val x = cx + ((i * 7 % 11) - 5) * .005f
            val y = .648f + i * .01f
            val d = .05f * (if (wide) .65f else 1f) * (1 - i * .035f)
            drawLine(
                sun.copy(.9f - i * .033f),
                p(x - d, y),
                p(x + d, y),
                u * .004f,
                StrokeCap.Round,
            )
        }
        val bx = cx + .063f
        val hull = (if (raised) .676f else .741f) * h
        val sail =
            Path().apply {
                moveTo(bx * w, hull)
                lineTo(bx * w, hull - .14f * u)
                quadraticTo(bx * w + .012f * u, hull - .061f * h, bx * w + .083f * u, hull)
                close()
            }
        drawPath(sail, Color(0xFFFFF3DB))
        drawPath(
            Path().apply {
                moveTo(bx * w - .01f * u, hull)
                lineTo(bx * w - .01f * u, hull - .109f * u)
                lineTo(bx * w - .085f * u, hull)
                close()
            },
            sun,
        )
        drawLine(
            ink,
            Offset(bx * w - .083f * u, hull + h * .017f),
            Offset(bx * w + .088f * u, hull + h * .017f),
            u * .017f,
            StrokeCap.Round,
        )
        for (i in 0..2) {
            val x = (cx - .12f + i * .043f) * w
            val y = (.215f + i * .041f - (i % 2) * .07f) * h
            drawPath(
                Path().apply {
                    moveTo(x - u * .023f, y - u * .01f)
                    quadraticTo(x - u * .01f, y - u * .015f, x, y)
                    quadraticTo(x + u * .005f, y - u * .02f, x + u * .024f, y - u * .022f)
                },
                ink,
                style = Stroke(u * .0055f),
            )
        }
        drawRect(
            Brush.horizontalGradient(
                0f to palette[0].copy(.97f),
                .31f to palette[0].copy(.82f),
                .66f to palette[0].copy(if (wide) .12f else 0f),
                1f to Color.Transparent,
            )
        )
    }
}

@Composable
internal fun Entry(icon: ImageVector, title: String, detail: String, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = action).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(42.dp).background(colors.primaryContainer, small),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = colors.onPrimaryContainer)
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Heading(title, size = 16)
            if (detail.isNotBlank()) Hint(detail, limit = 2)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun ShortAction(
    label: String,
    icon: ImageVector?,
    modifier: Modifier = Modifier,
    click: () -> Unit,
) {
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(small)
            .clickable(onClick = click)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(19.dp), tint = colors.primary)
            Spacer(Modifier.width(6.dp))
        }
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun LastBook(vm: Reader, book: Book, reading: Boolean, listen: Boolean) {
    fun resume() {
        if (reading) vm.read(book, book.reading) else vm.resumeListening(book)
    }
    Box(Modifier.fillMaxWidth().clip(regular).clickable { resume() }) {
        val separate = reading && listen && book.reading != book.chapter
        Harbour(Modifier.matchParentSize(), wide = true, raised = separate)
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (reading) Icons.Rounded.AutoStories else Icons.Rounded.Headphones,
                    null,
                    Modifier.size(16.dp),
                    tint = Color(0xFFFFDABD),
                )
                Spacer(Modifier.width(6.dp))
                Text(if (reading) "最近阅读" else "最近收听", color = Color(0xFFFFDABD), fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                Heading(book.name, Modifier.fillMaxWidth(.72f), size = 22, limit = 2)
            }
            Hint(
                if (reading) book.readingTitle else book.last,
                Modifier.fillMaxWidth(.65f),
                Color.White.copy(.86f),
                1,
            )
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    { resume() },
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFF4E3),
                            contentColor = Color(0xFF342736),
                        ),
                    contentPadding = PaddingValues(horizontal = 17.dp),
                ) {
                    Text(if (reading) "继续阅读" else "继续收听", fontWeight = FontWeight.SemiBold)
                }
                if (reading && listen && book.reading == book.chapter)
                    FilledIconButton(
                        { vm.resumeListening(book) },
                        colors =
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = Color(0xFF423340),
                                contentColor = Color.White,
                            ),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, "继续播放")
                    }
            }
            if (separate) {
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth()
                        .clip(small)
                        .background(Color(0xCC292538))
                        .clickable { vm.resumeListening(book) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.Headphones,
                        null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Hint("续听 · ${book.last}", Modifier.weight(1f), Color.White, 1)
                    Icon(Icons.Rounded.PlayArrow, "继续播放", tint = Color.White)
                }
            }
        }
    }
}
