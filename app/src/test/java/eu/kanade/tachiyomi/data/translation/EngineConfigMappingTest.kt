package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.HorizontalOcrContextPolicy
import li.joye.yakuyomi.engine.InpaintRuntimeMethod
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.RenderRuntimeColorMode
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TranslationPromptOptions
import li.joye.yakuyomi.engine.configurationDiagnostics
import li.joye.yakuyomi.engine.promptoptions.fromTranslator
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import java.lang.reflect.Field

/**
 * 偏好 → 引擎設定的純映射（[EngineConfigMapping]）：重繪（[PageTranslator.reRenderChapter]／reRenderPage）拿的去字／排版設定
 * 要和翻譯（常駐引擎 [EngineConfigMapping.buildEngineConfig]）那份一模一樣；常駐引擎的重建簽章要涵蓋 buildEngineConfig 讀到的
 * 每一個 pref。以前重繪自己內聯一份、漏了去字解析度／遮罩膨脹／縱中橫，簽章也曾一次漏 13 個。
 */
@OptIn(EngineRuntimeDiagnosticsApi::class)
class EngineConfigMappingTest {
    @Test
    fun glossaryEditsLeaveConstructionFieldsUnchanged() {
        val preferences = prefs()
        val before = EngineConfigMapping.signatureFields(preferences)
        val config = EngineConfigMapping.buildEngineConfig(preferences, "auto_whole")
        val contexts = listOf("", "style", "edited").map {
            li.joye.yakuyomi.engine.TranslationContext.fromTranslator(
                config.translator,
                TranslationPromptOptions(styleNote = it),
            )
        }
        contexts.distinct().size shouldBe 3
        EngineConfigMapping.signatureFields(preferences) shouldBe before
        EngineConfigMapping.buildEngineConfig(preferences, "auto_whole") shouldBe config
    }

    private fun prefs(setup: TranslationPreferences.() -> Unit = {}) =
        TranslationPreferences(InMemoryPreferenceStore()).apply(setup)

    /** 佇列／reader 會傳進來的去字法原始字串（含退役的 auto_tile 與空字串，映射一律當 aot）。 */
    private val methods = listOf("auto_whole", "boxfill", "auto_tile", "")

    @Test
    fun `reader and queue mappings enable the validated horizontal OCR context policy`() {
        val preferences = prefs()
        for (method in methods) {
            EngineConfigMapping.buildEngineConfig(preferences, method).ocr.horizontalContextPolicy shouldBe
                HorizontalOcrContextPolicy.GUARDED_32
        }
    }

    @Test
    fun `預設值：重繪拿到的就是引擎預設（768、24、16、縱中橫開）`() {
        val p = prefs()
        EngineConfigMapping.inpainterConfig(p, "auto_whole") shouldBe InpainterConfig(method = "aot")
        EngineConfigMapping.inpainterConfig(p, "boxfill") shouldBe InpainterConfig(method = "boxfill")
        EngineConfigMapping.renderConfig(p) shouldBe RenderConfig(orientation = TextOrientation.HORIZONTAL)
    }

    @Test
    fun `重繪帶上使用者的去字解析度、遮罩膨脹、縱中橫`() {
        val p = prefs {
            tileSize.set(1024)
            maskDilate.set(36)
            tateChuYoko.set(false)
            bboxPad.set("8")
        }
        val inpainter = EngineConfigMapping.inpainterConfig(p, "auto_whole")
        inpainter.method shouldBe "aot"
        inpainter.tileSize shouldBe 1024
        inpainter.maskDilate shouldBe 36f
        inpainter.bboxPad shouldBe 8
        EngineConfigMapping.renderConfig(p).tateChuYoko shouldBe false

        val small = prefs { tileSize.set(512) }
        EngineConfigMapping.inpainterConfig(small, "boxfill").tileSize shouldBe 512
    }

    @Test
    fun `重繪的去字與排版設定和翻譯那份逐欄相同`() {
        val setups = listOf<TranslationPreferences.() -> Unit>(
            {},
            {
                tileSize.set(512)
                maskDilate.set(10)
                bboxPad.set("40")
                tateChuYoko.set(false)
                orientation.set("horizontal")
                fontBorder.set(false)
                colorMode.set("mono")
                artStrokeRatio.set("0.3")
                fontSizeMax.set("80")
                fontSizeMin.set("12")
                colTrim.set("5")
                rowTrim.set("1")
                fontScale.set("1.1")
            },
            {
                tileSize.set(1024)
                maskDilate.set(40)
                orientation.set("vertical")
                provider.set("custom")
                apiBase.set("http://10.0.0.1:8080/v1")
            },
        )
        for (setup in setups) {
            val p = prefs(setup)
            for (m in methods) {
                val engine = EngineConfigMapping.buildEngineConfig(p, m)
                EngineConfigMapping.inpainterConfig(p, m) shouldBe engine.inpainter
                EngineConfigMapping.renderConfig(p) shouldBe engine.render
            }
        }
    }

    /**
     * 常駐引擎簽章裡的去字法用 [EngineConfigMapping.mapInpaintMethod] 映射後的值（TranslationEngineService.signatureMethod）：
     * 前提是 buildEngineConfig 只經由這個映射看去字法，映射後相同的原始字串建出來的設定要一模一樣。
     */
    @Test
    fun `去字法舊值與 auto_whole 建出同一份引擎設定，簽章可用映射後的值`() {
        for (p in listOf(prefs(), prefs { tileSize.set(1024) })) {
            val whole = EngineConfigMapping.buildEngineConfig(p, "auto_whole")
            for (legacy in listOf("auto_tile", "auto_aot", "lama_whole", "")) {
                EngineConfigMapping.mapInpaintMethod(legacy) shouldBe "aot"
                EngineConfigMapping.buildEngineConfig(p, legacy) shouldBe whole
            }
            EngineConfigMapping.mapInpaintMethod("boxfill") shouldBe "boxfill"
            (EngineConfigMapping.buildEngineConfig(p, "boxfill") == whole) shouldBe false
        }
    }

    @Test
    fun `超出值域的數值夾回、壞字串退回預設`() {
        fun inp(setup: TranslationPreferences.() -> Unit) =
            EngineConfigMapping.inpainterConfig(prefs(setup), "auto_whole")
        fun ren(setup: TranslationPreferences.() -> Unit) = EngineConfigMapping.renderConfig(prefs(setup))

        inp { tileSize.set(4096) }.tileSize shouldBe 1024
        inp { tileSize.set(100) }.tileSize shouldBe 512
        inp { maskDilate.set(2) }.maskDilate shouldBe 8f
        inp { maskDilate.set(99) }.maskDilate shouldBe 40f
        inp { bboxPad.set("abc") }.bboxPad shouldBe 16
        inp { bboxPad.set("500") }.bboxPad shouldBe 64
        inp { bboxPad.set("-3") }.bboxPad shouldBe 0

        ren { orientation.set("vertical") }.orientation shouldBe TextOrientation.VERTICAL
        ren { orientation.set("horizontal") }.orientation shouldBe TextOrientation.HORIZONTAL
        ren { orientation.set("weird") }.orientation shouldBe TextOrientation.AUTO
        ren { colorMode.set("mono") }.colorMode shouldBe "mono"
        ren { colorMode.set("other") }.colorMode shouldBe "auto"
        ren { fontScale.set("9") }.fontScale shouldBe 1.5f
        ren { colTrim.set("x") }.colTrim shouldBe 3
        ren { fontSizeMax.set("5") }.fontSizeMax shouldBe 20
        ren { fontSizeMin.set("100") }.fontSizeMin shouldBe 40
    }

    @Test
    fun `temperature defaults for NaN and clamps infinities without changing the preference`() {
        val cases = listOf(
            "NaN" to 0.3,
            "Infinity" to 1.0,
            "-Infinity" to 0.0,
            "invalid" to 0.3,
            "0.7" to 0.7,
            "3.0" to 1.0,
            "-2.0" to 0.0,
        )
        for ((stored, expected) in cases) {
            val preferences = prefs { temperature.set(stored) }
            EngineConfigMapping.buildEngineConfig(preferences, "boxfill").translator.temperature shouldBe expected
            preferences.temperature.get() shouldBe stored
        }
    }

    @Test
    fun `diagnostic configuration matches the ordinary native projection for defaults custom values and fallbacks`() {
        val configurations = listOf(
            prefs(),
            prefs { configureNonDefaultNativePreferences() },
            prefs {
                segThreshold.set("-4")
                dbnetSize.set(Int.MAX_VALUE)
                minProb.set("2")
                stripPad.set(-1)
                ocrConcurrency.set("64")
                bboxPad.set("invalid")
                tileSize.set(1)
                maskDilate.set(100)
                orientation.set("unknown")
                colorMode.set("unknown")
                artStrokeRatio.set("9")
                fontScale.set("invalid")
                fontSizeMax.set("invalid")
                fontSizeMin.set("100")
                colTrim.set("invalid")
                rowTrim.set("-1")
            },
            prefs { ocrConcurrency.set("invalid") },
        )
        for (preferences in configurations) {
            for (method in methods + "unknown-method") {
                EngineConfigMapping.diagnosticConfiguration(preferences, method) shouldBe
                    EngineConfigMapping.buildEngineConfig(preferences, method).configurationDiagnostics()
            }
        }
    }

    @Test
    fun `diagnostic configuration reflects nondefault detector OCR inpaint and render preferences`() {
        val preferences = prefs { configureNonDefaultNativePreferences() }
        val snapshot = EngineConfigMapping.diagnosticConfiguration(preferences, "boxfill")

        snapshot.detector.segThresholdBits shouldBe 0.375f.toRawBits()
        snapshot.detector.detectUnsharp shouldBe true
        snapshot.detector.dbnetInputSize shouldBe 1408
        snapshot.ocr.minProbBits shouldBe 0.8125f.toRawBits()
        snapshot.ocr.ignoreBubble shouldBe 24
        snapshot.ocr.stripPad shouldBe 9
        snapshot.ocr.useBicubic shouldBe false
        snapshot.ocr.ocrUnsharp shouldBe false
        snapshot.ocr.concurrent shouldBe true
        snapshot.ocr.concurrency shouldBe 3
        snapshot.ocr.horizontalContextPolicy shouldBe HorizontalOcrContextPolicy.GUARDED_32
        snapshot.inpainter.method shouldBe InpaintRuntimeMethod.BOXFILL
        snapshot.inpainter.bboxPad shouldBe 27
        snapshot.inpainter.tileSize shouldBe 512
        snapshot.inpainter.maskDilateBits shouldBe 38f.toRawBits()
        snapshot.render.orientation shouldBe TextOrientation.VERTICAL
        snapshot.render.fontBorder shouldBe false
        snapshot.render.colorMode shouldBe RenderRuntimeColorMode.MONO
        snapshot.render.artStrokeRatioBits shouldBe 0.3125f.toRawBits()
        snapshot.render.fontSizeMax shouldBe 97
        snapshot.render.fontSizeMin shouldBe 17
        snapshot.render.colTrim shouldBe 8
        snapshot.render.rowTrim shouldBe 6
        snapshot.render.fontScaleBits shouldBe 1.125f.toRawBits()
        snapshot.render.tateChuYoko shouldBe false
        EngineConfigMapping.diagnosticConfiguration(preferences, "auto_tile").inpainter.method shouldBe
            InpaintRuntimeMethod.AOT
    }

    @Test
    fun `NaN native preferences use the same defaults for translation rendering and diagnostics`() {
        val preferences = prefs {
            segThreshold.set("NaN")
            minProb.set("NaN")
            artStrokeRatio.set("NaN")
            fontScale.set("NaN")
        }
        val defaults = prefs()
        EngineConfigMapping.buildEngineConfig(preferences, "boxfill") shouldBe
            EngineConfigMapping.buildEngineConfig(defaults, "boxfill")
        EngineConfigMapping.renderConfig(preferences) shouldBe EngineConfigMapping.renderConfig(defaults)
        EngineConfigMapping.diagnosticConfiguration(preferences, "boxfill") shouldBe
            EngineConfigMapping.diagnosticConfiguration(defaults, "boxfill")
        listOf(preferences.segThreshold, preferences.minProb, preferences.artStrokeRatio, preferences.fontScale)
            .forEach { it.get() shouldBe "NaN" }
    }

    @Test
    fun `diagnostic float bits preserve parsed values including negative zero and subnormal`() {
        val values = listOf(
            "-0.0" to Int.MIN_VALUE,
            "1.4E-45" to 1,
            "0.33333334" to 0x3eaaaaab,
        )
        for ((raw, expectedBits) in values) {
            val preferences = prefs {
                segThreshold.set(raw)
                minProb.set(raw)
                artStrokeRatio.set(raw)
                fontScale.set(raw)
            }
            val ordinary = EngineConfigMapping.buildEngineConfig(preferences, "auto_whole")
            val diagnostic = EngineConfigMapping.diagnosticConfiguration(preferences, "auto_whole")
            diagnostic.detector.segThresholdBits shouldBe expectedBits
            diagnostic.ocr.minProbBits shouldBe expectedBits
            diagnostic.render.artStrokeRatioBits shouldBe expectedBits
            diagnostic.render.fontScaleBits shouldBe when (raw) {
                "-0.0", "1.4E-45" -> 0.3f.toRawBits()
                else -> expectedBits
            }
            diagnostic.detector.segThresholdBits shouldBe ordinary.detector.segThreshold.toRawBits()
            diagnostic.ocr.minProbBits shouldBe ordinary.ocr.minProb.toRawBits()
            diagnostic.render.artStrokeRatioBits shouldBe ordinary.render.artStrokeRatio.toRawBits()
            diagnostic.render.fontScaleBits shouldBe ordinary.render.fontScale.toRawBits()
            diagnostic.inpainter.maskDilateBits shouldBe ordinary.inpainter.maskDilate.toRawBits()
            diagnostic.render.expandWBits shouldBe ordinary.render.expandW.toRawBits()
            diagnostic.render.expandHBits shouldBe ordinary.render.expandH.toRawBits()
        }
    }

    @Test
    fun `diagnostic configuration reads only native preferences without credentials server model or prompt inputs`() {
        val store = DiagnosticPreferenceReadSpy()
        val preferences = TranslationPreferences(store).apply {
            configureNonDefaultNativePreferences()
            provider.set("custom")
            apiBase.set("https://translation.example.invalid/v1")
            model.set("fixture-model")
            sourceLangName.set("fixture-source-language")
            targetLangName.set("fixture-target-language")
            temperature.set("0.8")
            thinking.set(true)
        }
        // Complete setup/migration before observing diagnostic reads.
        preferences.apiKey.set("fixture-key")
        preferences.apiKeyFor("custom").set("fixture-provider-key")
        store.readKeys.clear()

        for (method in methods) {
            EngineConfigMapping.diagnosticConfiguration(preferences, method).ocr.concurrency shouldBe 3
        }
        // Exact keys also catch future prompt/preferences access, rather than only today's secrets.
        store.readKeys.toSet() shouldBe NATIVE_DIAGNOSTIC_KEYS
        store.bulkReads shouldBe 0

        // Prove the delegate observes the actual sensitive getters used by the ordinary path.
        store.readKeys.clear()
        EngineConfigMapping.buildEngineConfig(preferences, "auto_whole")
        preferences.apiKey.get() shouldBe "fixture-key"
        preferences.apiKeyFor("custom").get() shouldBe "fixture-provider-key"
        store.readKeys shouldContainAll listOf(
            "translation_provider", "translation_api_base", "translation_model",
            "translation_source_lang", "translation_target_lang", "translation_temperature", "translation_thinking",
            "translation_api_key_enc", "translation_api_key_enc__custom",
        )
    }

    private fun TranslationPreferences.configureNonDefaultNativePreferences() {
        segThreshold.set("0.375")
        detectUnsharp.set(true)
        dbnetSize.set(1408)
        minProb.set("0.8125")
        ignoreSfx.set(true)
        stripPad.set(9)
        useBicubic.set("bilinear")
        ocrUnsharp.set(false)
        ocrConcurrency.set("3")
        bboxPad.set("27")
        tileSize.set(512)
        maskDilate.set(38)
        orientation.set("vertical")
        fontBorder.set(false)
        colorMode.set("mono")
        artStrokeRatio.set("0.3125")
        fontSizeMax.set("97")
        fontSizeMin.set("17")
        colTrim.set("8")
        rowTrim.set("6")
        fontScale.set("1.125")
        tateChuYoko.set(false)
    }

    private class DiagnosticPreferenceReadSpy(
        private val backing: PreferenceStore = InMemoryPreferenceStore(),
    ) : PreferenceStore by backing {
        val readKeys = mutableListOf<String>()
        var bulkReads = 0
            private set

        private fun <T> track(preference: Preference<T>): Preference<T> = object : Preference<T> by preference {
            override fun get(): T {
                readKeys += preference.key()
                return preference.get()
            }

            override fun isSet(): Boolean {
                readKeys += preference.key()
                return preference.isSet()
            }

            override fun defaultValue(): T {
                readKeys += preference.key()
                return preference.defaultValue()
            }
        }

        override fun getString(key: String, defaultValue: String): Preference<String> =
            track(backing.getString(key, defaultValue))

        override fun getInt(key: String, defaultValue: Int): Preference<Int> = track(backing.getInt(key, defaultValue))

        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
            track(backing.getBoolean(key, defaultValue))

        override fun getLong(key: String, defaultValue: Long): Preference<Long> = track(
            backing.getLong(key, defaultValue),
        )

        override fun getFloat(key: String, defaultValue: Float): Preference<Float> = track(
            backing.getFloat(key, defaultValue),
        )

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            track(backing.getStringSet(key, defaultValue))

        override fun getAll(): Map<String, *> {
            bulkReads++
            return backing.getAll()
        }
    }

    /**
     * 把 [TranslationPreferences] 每個 pref 改成幾個候選值，各在兩種起點（預設；自訂供應商＋自填端點，讓 apiBase 也會影響設定）
     * 上比：只要 [EngineConfigMapping.buildEngineConfig] 因此變了，[EngineConfigMapping.signatureFields] 就一定要跟著變
     * （否則常駐引擎不重建、新設定不生效）；同時重繪那兩份設定要一直等於翻譯那份的同名欄位。
     * 以後在 buildEngineConfig 加讀新的 pref、忘了加進簽章，這個測試會點名。
     */
    @Test
    fun `每個會改到引擎設定的 pref 都在簽章裡，重繪設定一直跟翻譯那份相同`() {
        val baselines = listOf<TranslationPreferences.() -> Unit>(
            {},
            {
                provider.set("custom")
                apiBase.set("http://10.0.0.1:8080/v1")
            },
        )
        val affecting = mutableSetOf<String>()
        val missing = mutableListOf<String>()
        val mismatch = mutableListOf<String>()
        for (baseline in baselines) {
            val base = prefs(baseline)
            val baseSig = EngineConfigMapping.signatureFields(base)
            val baseCfg = methods.associateWith { EngineConfigMapping.buildEngineConfig(base, it) }
            for (field in prefFields) {
                for (value in candidates(prefOf(base, field).defaultValue())) {
                    val changed = prefs(baseline).also { prefOf(it, field).set(value) }
                    var configChanged = false
                    for (m in methods) {
                        val cfg = EngineConfigMapping.buildEngineConfig(changed, m)
                        if (cfg != baseCfg.getValue(m)) configChanged = true
                        if (EngineConfigMapping.inpainterConfig(changed, m) != cfg.inpainter ||
                            EngineConfigMapping.renderConfig(changed) != cfg.render
                        ) {
                            mismatch += "${field.name}=$value ($m)"
                        }
                    }
                    if (configChanged) {
                        affecting += field.name
                        if (EngineConfigMapping.signatureFields(changed) == baseSig) missing += "${field.name}=$value"
                    }
                }
            }
        }
        missing.shouldBeEmpty()
        mismatch.shouldBeEmpty()
        // 防止測試空轉：已知 buildEngineConfig 會讀的 pref 都要真的被改到、被檢查到。
        affecting shouldContainAll listOf(
            "provider", "model", "apiBase", "temperature", "thinking", "targetLangName", "sourceLangName",
            "segThreshold", "detectUnsharp", "dbnetSize",
            "minProb", "ignoreSfx", "stripPad", "useBicubic", "ocrUnsharp", "ocrConcurrency",
            "bboxPad", "tileSize", "maskDilate",
            "orientation", "fontBorder", "colorMode", "artStrokeRatio", "fontSizeMax", "fontSizeMin",
            "colTrim", "rowTrim", "fontScale", "tateChuYoko",
        )
    }

    private val prefFields: List<Field> = TranslationPreferences::class.java.declaredFields
        .filter { Preference::class.java.isAssignableFrom(it.type) }
        .onEach { it.isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun prefOf(p: TranslationPreferences, field: Field): Preference<Any> = field.get(p) as Preference<Any>

    private fun candidates(default: Any): List<Any> = when (default) {
        is Boolean -> listOf(!default)
        is Int -> listOf(default + 1, default - 1, 0, 512, 1024, 4096)
        is Long -> listOf(default + 1)
        is Float -> listOf(default + 1f)
        is String -> STRING_CANDIDATES
        is Set<*> -> listOf(setOf("1"))
        else -> emptyList()
    }.filter { it != default }

    private companion object {
        val NATIVE_DIAGNOSTIC_KEYS = setOf(
            "translation_seg_threshold", "translation_detect_unsharp", "translation_dbnet_size",
            "translation_min_prob", "translation_ignore_sfx", "translation_strip_pad", "translation_use_bicubic",
            "translation_ocr_unsharp", "translation_ocr_concurrency", "translation_bbox_pad", "translation_tile_size",
            "translation_mask_dilate", "translation_orientation", "translation_font_border", "translation_color_mode",
            "translation_art_stroke", "translation_font_size_max", "translation_font_size_min", "translation_col_trim",
            "translation_row_trim", "translation_font_scale", "translation_tate_chu_yoko",
        )

        /** 字串 pref 的候選值：數字（含會被夾回的）、各列舉值、供應商 id、網址、亂字串。 */
        val STRING_CANDIDATES = listOf(
            "0", "1", "2", "7", "0.05", "0.7", "vertical", "horizontal", "mono", "bilinear",
            "openai", "custom", "boxfill", "http://127.0.0.1:8080/v1", "zz-test",
        )
    }
}
