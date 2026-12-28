package cn.tingmo.app

/** One form per selected model. Editing a rate never switches the active provider. */
internal data class RateField(
    val name: String,
    val value: String,
    val default: String,
    val positive: Boolean = false,
) {
    fun valid(text: String): Boolean {
        if (text.isBlank()) return default.isEmpty()
        val number = rateValue(text) ?: return false
        return !positive || number > 0
    }
}

internal class RateForm(
    val title: String,
    val fields: List<RateField>,
    val splitHours: Boolean = false,
    val apply: (List<String>) -> Options,
) {
    val customized get() = fields.any { it.value != it.default }
}

private fun Options.deepSeekRates(): RateForm {
    val flash = model == FLASH
    val defaults = PriceBook.defaults
    val original = if (flash) prices.flash else prices.pro
    val standard = if (flash) defaults.flash else defaults.pro
    fun band(name: String, rate: TokenRate, base: TokenRate) = listOf(
        RateField(name + "命中", rate.cached.decimal(), base.cached.decimal()),
        RateField(name + "未命中", rate.input.decimal(), base.input.decimal()),
        RateField(name + "输出", rate.output.decimal(), base.output.decimal()),
    )
    val label = if (flash) "Flash" else "V4 Pro"
    return RateForm("DeepSeek $label · 元 / 百万 Token",
        band("空闲", original.offPeak, standard.offPeak) + band("高峰", original.peak, standard.peak),
        splitHours = true,
    ) { rows ->
        fun rate(i: Int) = TokenRate(rows[i].toDouble(), rows[i + 1].toDouble(), rows[i + 2].toDouble())
        val plan = TokenPlan(rate(0), rate(3))
        copy(prices = if (flash) prices.copy(flash = plan) else prices.copy(pro = plan))
    }
}

private fun Options.modelRates(title: String, keys: List<String>, labels: List<String>, defaults: List<String>): RateForm {
    val fields = keys.mapIndexed { i, k ->
        RateField(labels[i], prices.rates[k]?.decimal() ?: defaults[i], defaults[i])
    }
    return RateForm(title, fields) { rows ->
        val edited = prices.rates.toMutableMap()
        keys.forEachIndexed { i, k ->
            if (rows[i] == defaults[i]) edited.remove(k) else edited[k] = rows[i].toDouble()
        }
        copy(prices = prices.copy(rates = edited))
    }
}

internal fun Options.textRates(): RateForm = when (textApi) {
    TextApi.DEEPSEEK -> deepSeekRates()
    TextApi.MIMO -> {
        val id = mimo.textModel
        modelRates("MiMo " + mimo.modelLabel + " · 元 / 百万 Token",
            listOf("$id.input", "$id.cached", "$id.output"), listOf("输入", "缓存命中", "输出"),
            mimoTextModels.getValue(id).toList())
    }
    TextApi.OPENAI, TextApi.ANTHROPIC -> {
        val open = textApi == TextApi.OPENAI
        val c = chat
        val name = listOf(textApi.label, c.model).filter { it.isNotBlank() }.joinToString(" · ")
        val fields = buildList {
            add(RateField("输入", c.input, ""))
            add(RateField("输出", c.output, ""))
            add(RateField("缓存命中", c.cached, ""))
            if (!open) add(RateField("缓存写入", c.write, ""))
        }
        RateForm("$name · 元 / 百万 Token", fields) { rows ->
            val next = c.copy(input = rows[0], output = rows[1], cached = rows[2], write = rows.getOrElse(3) { c.write })
            if (open) copy(openAi = next) else copy(anthropic = next)
        }
    }
}

private fun Options.mossRates(designOnly: Boolean = false): RateForm {
    val defaults = PriceBook.defaults
    val fields = buildList {
        if (!designOnly) add(RateField("语音合成", prices.speech.price.decimal(), defaults.speech.price.decimal()))
        add(RateField("音色设计", prices.design.price.decimal(), defaults.design.price.decimal()))
    }
    return RateForm("MOSS · 元 / 万字符", fields) { rows ->
        copy(prices = prices.copy(
            speech = if (designOnly) prices.speech else UnitPrice(rows.first().toDouble(), 10000),
            design = UnitPrice(rows.last().toDouble(), 10000),
        ))
    }
}

private fun Options.fishRates(model: FishModel, includeDesign: Boolean): RateForm {
    val fields = buildList {
        add(RateField("美元 / 百万 UTF-8 字节", fish.copy(model = model).usd.decimal(), model.usdPerMillion.toString()))
        if (includeDesign) add(RateField("设计 · 美元 / 次", fish.designUsd.decimal(), FishSettings().designUsd.decimal()))
        add(RateField("美元兑人民币汇率", fish.exchange, "", positive = true))
    }
    return RateForm("Fish Audio · " + model.label, fields) { rows ->
        val rates = fish.rates.toMutableMap()
        fun set(id: String, i: Int) {
            if (rows[i] == fields[i].default) rates.remove(id) else rates[id] = rows[i].toDouble()
        }
        set(model.id, 0)
        if (includeDesign) set(FISH_DESIGN_MODEL, 1)
        copy(fish = fish.copy(rates = rates, exchange = rows.last()))
    }
}

private fun Options.speechRate(label: String, key: String) =
    modelRates(label, listOf(key), listOf("元 / 万字符"), listOf("0"))

internal fun Options.speechRates(): RateForm = when {
    usesMimo -> speechRate("MiMo · " + mimo.mode.label, mimo.mode.id)
    usesFish -> fishRates(fish.model, true)
    usesHub -> speechRate(hub.model.label, "hub." + hub.modelId)
    usesCustom -> RateForm(custom.label, listOf(RateField("元 / 万字符", custom.price, ""))) {
        copy(custom = custom.copy(price = it.single()))
    }
    else -> mossRates()
}

internal fun Options.activeSampleRates(): RateForm? = when {
    usesFish && !importsSamples -> speechRates()
    usesMimo && !tts.requiresAudio || usesHub && !hub.model.acceptsRef -> speechRates()
    else -> sampleRates(samples.primary)
}

internal fun Options.sampleRates(source: SampleSource): RateForm? = when (source) {
    SampleSource.MOSS -> mossRates(designOnly = true)
    SampleSource.MIMO -> speechRate(source.label, MiMoMode.DESIGN.id)
    SampleSource.FISH -> fishRates(samples.fishModel, false)
    SampleSource.CUSTOM -> null
    SampleSource.HUB -> samples.hubModel.takeIf { it.isNotBlank() }?.let { speechRate(HubModels.get(it).label, "hub.$it") }
    else -> speechRate(source.label, "hub." + source.designer)
}
