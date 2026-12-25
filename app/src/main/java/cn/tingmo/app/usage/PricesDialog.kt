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

private fun PriceBook.fields(): List<String> {
    fun TokenRate.amounts() = listOf(cached, input, output)
    return (flash.offPeak.amounts() +
            flash.peak.amounts() +
            pro.offPeak.amounts() +
            pro.peak.amounts() +
            listOf(speech.price, design.price))
        .map { it.decimal() }
}

@Composable
internal fun PricesDialog(prices: PriceBook, close: () -> Unit, apply: (PriceBook) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var fields by rememberSaveable { mutableStateOf(prices.fields()) }
    val start = tab * 6
    val visible = if (tab == 2) 12..13 else start..start + 5
    val error = fields.indexOfFirst { rateValue(it) == null }
    val tabs = listOf("Flash", "V4 Pro", "MOSS")
    @Composable
    fun field(index: Int, name: String, modifier: Modifier) {
        OutlinedTextField(
            fields[index],
            { raw ->
                fields = fields.toMutableList().also { it[index] = raw.take(18) }
            },
            modifier.semantics { contentDescription = name },
            singleLine = true,
            shape = small,
            isError = rateValue(fields[index]) == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
    }
    Modal("本地费率", close) {
        Sections(tabs, tab) { tab = it }
        if (tab == 2) {
            Hint("MOSS · 元 / 万字符")
            for (i in 12..13) {
                val name = if (i == 12) "语音合成" else "音色设计"
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f))
                    field(i, name, Modifier.weight(1f))
                }
            }
        } else {
            Hint("DeepSeek ${tabs[tab]} · 元 / 百万 Token")
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Spacer(Modifier.width(58.dp))
                Hint("空闲", Modifier.weight(1f))
                Hint("高峰", Modifier.weight(1f))
            }
            for ((i, name) in listOf("命中", "未命中", "输出").withIndex()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Hint(name, Modifier.width(58.dp), colors.onSurface)
                    field(start + i, "空闲$name", Modifier.weight(1f))
                    field(start + i + 3, "高峰$name", Modifier.weight(1f))
                }
            }
            Hint("北京时间周一至周五 09–12 时、14–18 时为高峰，节假日除外。")
        }
        if (error >= 0)
            Hint("请检查 ${tabs[error/6]} 费率，填写 0 至 100 万之间的数字，最多 8 位小数。", tint = colors.error)
        else Hint("回到设置页保存后生效，历史费用保持不变。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({
                val defaults = PriceBook.defaults.fields()
                fields = fields.mapIndexed { i, value -> if (i in visible) defaults[i] else value }
            }) {
                Text("恢复本页默认")
            }
            Spacer(Modifier.weight(1f))
            MainButton("应用到设置", enabled = error < 0) {
                val values = fields.map { checkNotNull(rateValue(it)) }
                fun rate(i: Int) = TokenRate(values[i], values[i + 1], values[i + 2])
                apply(
                    PriceBook(
                        TokenPlan(rate(0), rate(3)),
                        TokenPlan(rate(6), rate(9)),
                        UnitPrice(values[12], 10000),
                        UnitPrice(values[13], 10000),
                    )
                )
            }
        }
    }
}
