package eu.kanade.tachiyomi.ui.translation

import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import io.kotest.matchers.shouldBe
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR

/** Shared production resource resolver; no Context, network or copied UI mapping. */
class TranslationFailureMessageTest {
    @Test
    fun unsupportedGlossaryHasLocalizedActionableMessage() {
        translationFailureMessage(TranslationFailureCode.GLOSSARY_CONTEXT_UNAVAILABLE) shouldBe
            MR.strings.translation_failure_glossary_context_unavailable
    }

    @Test
    fun `output limit uses its predefined notice rather than invalid response or timeout guidance`() {
        val code = TranslationFailureCode.fromProcessingFailure(
            ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.OUTPUT_LIMIT),
        )
        code shouldBe TranslationFailureCode.SERVER_OUTPUT_LIMIT
        TranslationFailureCode.fromWire("server_output_limit") shouldBe code
        translationFailureMessage(code) shouldBe MR.strings.translation_failure_server_output_limit
        val otherCauses = listOf(
            TranslationFailureCode.SERVER_RESPONSE,
            TranslationFailureCode.SERVER_TIMEOUT,
            TranslationFailureCode.UNKNOWN,
        )
        for (other in otherCauses) {
            (translationFailureMessage(code) == translationFailureMessage(other)) shouldBe false
        }
        TranslationFailureCode.fromProcessingFailure(
            ProcessingFailure(ProcessingStage.OCR, FailureKind.OUTPUT_LIMIT),
        ) shouldBe
            TranslationFailureCode.OCR
    }

    @Test
    fun `local provider configuration uses its predefined notice rather than a transport or model error`() {
        val code = TranslationFailureCode.fromWire("provider_configuration")
        code shouldBe TranslationFailureCode.PROVIDER_CONFIGURATION
        translationFailureMessage(code) shouldBe MR.strings.translation_failure_provider_configuration
        val otherCauses = listOf(
            TranslationFailureCode.UNKNOWN,
            TranslationFailureCode.SERVER_REQUEST,
            TranslationFailureCode.SERVER_CONNECTION,
            TranslationFailureCode.MODEL_UNAVAILABLE,
        )
        for (other in otherCauses) {
            (translationFailureMessage(code) == translationFailureMessage(other)) shouldBe false
        }
    }

    @Test
    fun `typed timeout uses the predefined timeout notice and other causes remain distinct`() {
        translationFailureMessage(TranslationFailureCode.SERVER_TIMEOUT) shouldBe
            MR.strings.translation_failure_server_timeout
        translationFailureMessage(TranslationFailureCode.SERVER_DNS) shouldBe MR.strings.translation_failure_server_dns
        translationFailureMessage(TranslationFailureCode.STORAGE) shouldBe MR.strings.translation_failure_storage
        (
            translationFailureMessage(TranslationFailureCode.SERVER_TIMEOUT) ==
                translationFailureMessage(TranslationFailureCode.UNKNOWN)
            ) shouldBe false
    }

    @Test
    fun `missing and unknown metadata use the existing safe unknown message`() {
        translationFailureMessage(null) shouldBe MR.strings.translation_failure_unknown
        translationFailureMessage(TranslationFailureCode.UNKNOWN) shouldBe MR.strings.translation_failure_unknown
    }

    @Test
    fun `a non translation timeout kind does not become a server timeout notice`() {
        val failure = ProcessingFailure(ProcessingStage.OCR, FailureKind.TIMEOUT)
        val code = TranslationFailureCode.fromProcessingFailure(failure)
        code shouldBe TranslationFailureCode.OCR
        translationFailureMessage(code) shouldBe MR.strings.translation_failure_ocr
        (translationFailureMessage(code) == MR.strings.translation_failure_server_timeout) shouldBe false
    }
}
