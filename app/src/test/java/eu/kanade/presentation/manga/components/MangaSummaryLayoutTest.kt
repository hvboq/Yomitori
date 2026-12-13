package eu.kanade.presentation.manga.components

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MangaSummaryLayoutTest {

    @Test
    fun `overflowing 4-line Hitomi metadata at fontScale 1_3 never overlaps chevron`() {
        val collapsed = computeMangaSummaryLayout(
            shrunkHeightPx = 223,
            actualHeightPx = 298,
            chevronTopSpacingPx = 12,
            chevronHeightPx = 72,
            maxFadeHeightPx = 36,
            animProgress = 0f,
        )
        collapsed.textClipHeightPx shouldBe 223
        collapsed.chevronTopPx shouldBe 235
        collapsed.chevronTopPx shouldBeGreaterThanOrEqual collapsed.textClipHeightPx + 12
        collapsed.showFade shouldBe true
        collapsed.fadeHeightPx shouldBe 36
        collapsed.totalHeightPx shouldBe 307

        val expanded = computeMangaSummaryLayout(
            shrunkHeightPx = 223,
            actualHeightPx = 298,
            chevronTopSpacingPx = 12,
            chevronHeightPx = 72,
            maxFadeHeightPx = 36,
            animProgress = 1f,
        )
        expanded.textClipHeightPx shouldBe 298
        expanded.chevronTopPx shouldBe 310
        expanded.showFade shouldBe false
        expanded.fadeHeightPx shouldBe 0
        expanded.totalHeightPx shouldBe 382
        (expanded.totalHeightPx > collapsed.totalHeightPx) shouldBe true
    }

    @Test
    fun `short single-line description never shrinks on expand and stays separated from chevron`() {
        val collapsed = computeMangaSummaryLayout(
            shrunkHeightPx = 223,
            actualHeightPx = 81,
            chevronTopSpacingPx = 12,
            chevronHeightPx = 72,
            maxFadeHeightPx = 36,
            animProgress = 0f,
        )
        val expanded = computeMangaSummaryLayout(
            shrunkHeightPx = 223,
            actualHeightPx = 81,
            chevronTopSpacingPx = 12,
            chevronHeightPx = 72,
            maxFadeHeightPx = 36,
            animProgress = 1f,
        )

        collapsed.textClipHeightPx shouldBe 81
        collapsed.showFade shouldBe false
        collapsed.fadeHeightPx shouldBe 0
        collapsed.chevronTopPx shouldBe 93
        collapsed.totalHeightPx shouldBe 165

        expanded shouldBe collapsed
    }

    @Test
    fun `mid-animation maintains chevron separation invariant and fades overflowing text`() {
        val mid = computeMangaSummaryLayout(
            shrunkHeightPx = 223,
            actualHeightPx = 298,
            chevronTopSpacingPx = 12,
            chevronHeightPx = 72,
            maxFadeHeightPx = 36,
            animProgress = 0.5f,
        )
        mid.textClipHeightPx shouldBe 261
        mid.chevronTopPx shouldBe 273
        mid.chevronTopPx shouldBeGreaterThanOrEqual mid.textClipHeightPx + 12
        mid.showFade shouldBe true
        mid.fadeHeightPx shouldBe 36
        mid.totalHeightPx shouldBe 345
    }

    @Test
    fun `zero and negative inputs clamp safely without negative heights`() {
        val negative = computeMangaSummaryLayout(
            shrunkHeightPx = -10,
            actualHeightPx = -5,
            chevronTopSpacingPx = -4,
            chevronHeightPx = -24,
            maxFadeHeightPx = -12,
            animProgress = -0.5f,
        )
        negative.textClipHeightPx shouldBe 0
        negative.fadeHeightPx shouldBe 0
        negative.showFade shouldBe false
        negative.chevronTopPx shouldBe 0
        negative.totalHeightPx shouldBe 0

        val clampedUpper = computeMangaSummaryLayout(
            shrunkHeightPx = 100,
            actualHeightPx = 200,
            chevronTopSpacingPx = 8,
            chevronHeightPx = 48,
            maxFadeHeightPx = 24,
            animProgress = 1.5f,
        )
        clampedUpper.textClipHeightPx shouldBe 200
        clampedUpper.showFade shouldBe false
        clampedUpper.fadeHeightPx shouldBe 0
        clampedUpper.chevronTopPx shouldBe 208
        clampedUpper.totalHeightPx shouldBe 256
    }
}
