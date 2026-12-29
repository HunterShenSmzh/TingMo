package cn.tingmo.app

import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation

@Composable
internal fun ApiKeyField(key: String, title: String, set: (String) -> Unit) {
    MaskedKeyField(key, "$title API Key", set)
}

// Some devices replace password keyboards with a restricted IME that disables paste.
// Keep the mask, but request ordinary text input without suggestions or personalized learning.
@OptIn(ExperimentalComposeUiApi::class)
private val keyInput = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod { info ->
        request.createInputConnection(info).also {
            info.inputType = info.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MaskedKeyField(value: String, label: String, set: (String) -> Unit) {
    val context = LocalContext.current
    InterceptPlatformTextInput(keyInput) {
        OutlinedTextField(
            value,
            set,
            Modifier.fillMaxWidth(),
            label = { Text(label) },
            shape = small,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
            trailingIcon = {
                if (value.isEmpty()) {
                    Act(Icons.Rounded.ContentPaste, "粘贴密钥") { context.pasteKey(set) }
                } else {
                    Act(Icons.Rounded.Close, "清空密钥") { set("") }
                }
            },
        )
    }
}

// Only read plain text on an explicit tap. Never resolve a clipboard URI or display its contents.
private fun Context.pasteKey(set: (String) -> Unit) {
    val text =
        try {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
            clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()?.trim()
        } catch (_: SecurityException) {
            null
        }
    if (text.isNullOrEmpty() || text.any(Char::isISOControl)) {
        Toast.makeText(this, "请先复制一行密钥文本", Toast.LENGTH_SHORT).show()
        return
    }
    set(text)
}
