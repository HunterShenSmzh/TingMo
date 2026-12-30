package cn.tingmo.app

import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

/** Device-local. Not an account setting, and never part of a book or settings backup. */
internal object UserAgreement {
    private fun prefs(context: Context) =
        context.getSharedPreferences("user-agreement", Context.MODE_PRIVATE)

    fun accepted(context: Context) = prefs(context).getBoolean("accepted", false)

    fun accept(context: Context) = prefs(context).edit().putBoolean("accepted", true).apply()
}

@Composable
internal fun AgreementText(close: () -> Unit) {
    val context = LocalContext.current
    val paragraphs = remember {
        context.assets.open("user-agreement.txt").bufferedReader().use { it.readText() }
            .replace("\r\n", "\n").trim().split("\n\n")
    }
    Modal(paragraphs.first(), close) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (text in paragraphs.drop(1)) {
                    if (text.length <= 16) Heading(text, size = 16)
                    else Text(text, fontSize = 15.sp, lineHeight = 24.sp)
                }
            }
        }
        TextButton(close, Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
internal fun UseNotice() {
    var reading by rememberSaveable { mutableStateOf(false) }
    Text("有声书仅限非商业用途", color = colors.primary, fontWeight = FontWeight.Bold,
        fontSize = 17.sp, lineHeight = 24.sp)
    Text("可自听、经授权免费分享。纯人声也不得售卖、收费代制或用于广告分成。",
        fontSize = 15.sp, lineHeight = 23.sp)
    TextButton({ reading = true }, contentPadding = PaddingValues(0.dp)) { Text("查看用户协议") }
    if (reading) AgreementText { reading = false }
}

@Composable
internal fun WelcomeAgreement(accept: () -> Unit, exit: () -> Unit) {
    val night = isSystemInDarkTheme()
    AppSystemBars(night)
    MaterialTheme(colorScheme = if (night) Night else Day) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            AlertDialog(
                onDismissRequest = exit,
                modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 500.dp),
                properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
                containerColor = colors.surface,
                title = { Heading("听墨用户协议", size = 21) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        UseNotice()
                    }
                },
                dismissButton = { TextButton(exit) { Text("不同意，退出") } },
                confirmButton = { MainButton("同意并继续", click = accept) },
            )
        }
    }
}
