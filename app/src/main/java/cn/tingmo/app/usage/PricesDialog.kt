package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun RateButton(vm: Reader, form: RateForm) {
    var open by rememberSaveable(form.title) { mutableStateOf(false) }
    TextButton({ open = true }) {
        Text(if (form.customized) "本地费率 · 自定义" else "本地费率")
    }
    if (open) PricesDialog(form, { open = false }) { vm.draft = it }
}

@Composable
private fun PricesDialog(form: RateForm, close: () -> Unit, applyDraft: (Options) -> Unit) {
    var rows by rememberSaveable { mutableStateOf(form.fields.map { it.value }) }
    val valid = rows.indices.all { form.fields[it].valid(rows[it]) }

    @Composable
    fun field(i: Int, modifier: Modifier) {
        val spec = form.fields[i]
        OutlinedTextField(
            rows[i],
            { raw -> rows = rows.toMutableList().also { it[i] = raw.trim().take(18) } },
            modifier.semantics { contentDescription = spec.name },
            singleLine = true,
            shape = small,
            isError = !spec.valid(rows[i]),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
    }

    Modal("本地费率", close) {
        Hint(form.title)
        if (form.splitHours) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.width(58.dp))
                Hint("空闲", Modifier.weight(1f))
                Hint("高峰", Modifier.weight(1f))
            }
            for ((i, name) in listOf("命中", "未命中", "输出").withIndex()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Hint(name, Modifier.width(58.dp), colors.onSurface)
                    field(i, Modifier.weight(1f))
                    field(i + 3, Modifier.weight(1f))
                }
            }
            Hint("高峰为工作日 09–12 时、14–18 时（北京时间）")
        } else {
            form.fields.forEachIndexed { i, spec ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(spec.name, Modifier.weight(1f))
                    field(i, Modifier.weight(1f))
                }
            }
        }
        if (!valid) Hint("请核对单价和汇率", tint = colors.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ rows = form.fields.map { it.default } }) { Text("恢复本页默认") }
            Spacer(Modifier.weight(1f))
            MainButton("应用到设置", enabled = valid) {
                applyDraft(form.apply(rows))
                close()
            }
        }
    }
}
