package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** A fresh decision per request, independent of first-launch consent. */
@Composable
internal fun ExportConsent(
    action: String,
    catalog: Immersion? = null,
    cancel: () -> Unit,
    confirm: (Int) -> Unit,
) {
    var mask by rememberSaveable { mutableIntStateOf(0) }
    val available = if (catalog != null) {
        val revision by catalog.revision.collectAsStateWithLifecycle()
        remember(revision) { catalog.exportLayers() }
    } else 0
    val selected = mask and available
    AlertDialog(
        onDismissRequest = cancel,
        modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 500.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        containerColor = colors.surface,
        title = { Heading("确认" + action, size = 20) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (catalog != null) {
                    if (available == 0) Hint("纯人声 · 未安装音效包")
                    else {
                        Heading(if (selected == 0) "纯人声" else "人声与所选音轨", size = 15)
                        val settings by catalog.settings.collectAsStateWithLifecycle()
                        for ((pack, name, gain) in listOf(
                            Triple(SoundPack.EFFECTS, "动作音效", settings.effectsVolume),
                            Triple(SoundPack.AMBIENCE, "环境音", settings.sceneVolume),
                            Triple(SoundPack.MUSIC, "背景音乐", settings.scoreVolume),
                        )) {
                            if (available and pack.exportBit == 0) continue
                            if (gain > 0f) Toggle(name, selected and pack.exportBit != 0) {
                                mask = selected xor pack.exportBit
                            } else Hint(name + "已静音，请先调整音量")
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                UseNotice()
            }
        },
        dismissButton = { TextButton(cancel) { Text("取消") } },
        confirmButton = { MainButton("同意并" + action) { confirm(selected) } },
    )
}

internal fun ExportMix?.result(message: String) =
    if (this != null && !used) message + " · 未匹配到所选音效，仅含人声" else message
