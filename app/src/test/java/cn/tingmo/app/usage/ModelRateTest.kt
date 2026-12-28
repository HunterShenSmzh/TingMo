package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ModelRateTest {
    @Test fun rateFormsOnlyChangeTheActiveModel() {
        val cfg = Options(model = FLASH)
        val form = cfg.textRates()
        assertTrue("Flash" in form.title && "Pro" !in form.title)
        val changed = form.apply(form.fields.map { "2.75" })
        assertEquals(cfg.prices.pro, changed.prices.pro)
        assertEquals(cfg.prices.speech, changed.prices.speech)
        assertEquals(2.75, changed.prices.flash.peak.input, .0)
        val clone = changed.copy(provider = MiMoSpeech, mimo = MiMoSettings(mode = MiMoMode.CLONE))
        val applied = clone.speechRates().apply(listOf("3.2"))
        assertEquals(changed.prices.flash, applied.prices.flash)
        assertEquals(mapOf(MiMoMode.CLONE.id to 3.2), applied.prices.rates)
        assertEquals("0", applied.sampleRates(SampleSource.MIMO)!!.fields.single().value)
        assertEquals(changed.prices, applied.speechRates().apply(listOf("0")).prices)
    }

    @Test fun independentModelChargesAndCompatibility() {
        val m = MiMoSettings()
        val rates = PriceBook(rates = mapOf(m.mode.id to 1.7, m.textModel + ".input" to 9.0,
            "hub.$BREEZE_MODEL" to 2.65))
        assertEquals(rates, PriceBook.decode(rates.encode()))
        val cfg = Options(textApi = TextApi.MIMO, provider = MiMoSpeech, prices = rates)
        assertEquals("9", cfg.chat.input)
        assertEquals("3", cfg.copy(mimo = m.copy(textModel = "mimo-v2.6-pro")).chat.input)
        assertEquals(1.7, cfg.speechCharge(10000).high, .0001)
        assertEquals(0.0, cfg.copy(mimo = m.copy(mode = MiMoMode.CLONE)).speechCharge(10000).high, .0001)
        assertEquals(2.65, cfg.copy(provider = HubSpeech).speechCharge(10000).high, .0001)
        val f = FishSettings(model = FishModel.S3, exchange = "7.1",
            rates = mapOf(FishModel.S3.id to 11.0, FISH_DESIGN_MODEL to .03))
        assertEquals(f, FishSettings.decode(f.encode(), ""))
        assertEquals(78.1, f.charge(1000000).high, .0001)
        assertEquals(.213, f.designCharge().high, .0001)
        assertEquals(0.0, f.copy(model = FishModel.S3_FREE).charge(1000000).high, .0001)
        assertTrue(runCatching { PriceBook(rates = mapOf("x" to -1.0)) }.isFailure)
    }
}
