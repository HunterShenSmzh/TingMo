package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun Modal(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().imePadding(),
            color = colors.surface,
            shape = regular,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = gap,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading(title, Modifier.weight(1f), 20)
                    Act(Icons.Rounded.Close, "关闭", click = dismiss)
                }
                content()
            }
        }
    }
}
