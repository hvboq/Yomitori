package mihon.translation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shape controls exercise planner branches; the separate Canvas alpha controls assess real glyphs. */
class ReaderOcrRowComponentPlannerTest {
    @Test
    fun polarityAndSupportOwnershipDoNotChangeTheLentPixels() {
        val dark = drawing()
        val light = IntArray(dark.size) { dark[it] xor 0x00ffffff }
        val original = dark.clone()
        val normal = ReaderOcrRowComponentPlanner.plan(dark, WIDTH, HEIGHT)
        val inverse = ReaderOcrRowComponentPlanner.plan(light, WIDTH, HEIGHT)
        try {
            assertTrue(normal.reason.toString(), normal.planned)
            assertTrue(inverse.reason.toString(), inverse.planned)
            assertTrue(normal.observedCoverageExact)
            assertTrue(inverse.observedCoverageExact)
            assertEquals(ReaderOcrRowComponentPlanner.Polarity.LIGHT_ON_DARK, normal.polarity)
            assertEquals(ReaderOcrRowComponentPlanner.Polarity.DARK_ON_LIGHT, inverse.polarity)
            assertEquals(normal.groups, inverse.groups)
            assertArrayEquals(normal.supportAssignment, inverse.supportAssignment)
            assertArrayEquals(original, dark)
            assertEquals(listOf(0, 1, 2), normal.groups.map { it.id })
            assertEquals(listOf("ROW", "ROW", "SIDE"), normal.groups.map { it.kind.toString() })
        } finally {
            normal.clear()
            inverse.clear()
            assertTrue(normal.supportAssignment.all { it == -1 })
            assertArrayEquals(original, dark)
            dark.fill(0)
            light.fill(0)
            original.fill(0)
        }
    }

    @Test
    fun enclosingFrameIsCountedButOneSidedInkIsRejected() {
        val framed = drawing()
        for (x in 0 until WIDTH) {
            framed[x] = WHITE
            framed[(HEIGHT - 1) * WIDTH + x] = WHITE
        }
        for (y in 0 until HEIGHT) {
            framed[y * WIDTH] = WHITE
            framed[y * WIDTH + WIDTH - 1] = WHITE
        }
        val clipped = drawing().apply { rectangle(this, 0, 15, 6, 25, WHITE) }
        val framePlan = ReaderOcrRowComponentPlanner.plan(framed, WIDTH, HEIGHT)
        val clippedPlan = ReaderOcrRowComponentPlanner.plan(clipped, WIDTH, HEIGHT)
        try {
            assertTrue(framePlan.reason.toString(), framePlan.observedCoverageExact)
            assertEquals(2 * WIDTH + 2 * HEIGHT - 4, framePlan.borderBackgroundPixels)
            assertEquals(ReaderOcrRowComponentPlanner.Reason.CLIPPED_COMPONENT, clippedPlan.reason)
            assertFalse(clippedPlan.planned)
        } finally {
            framePlan.clear()
            clippedPlan.clear()
            framed.fill(0)
            clipped.fill(0)
        }
    }

    @Test
    fun weakUnseededContentAndConnectedRowsAreNeverDropped() {
        val weak = drawing().apply { this[53 * WIDTH + 150] = 0xff202020.toInt() }
        val bridge = drawing().apply { rectangle(this, 63, 20, 66, 36, WHITE) }
        val weakPlan = ReaderOcrRowComponentPlanner.plan(weak, WIDTH, HEIGHT)
        val bridgePlan = ReaderOcrRowComponentPlanner.plan(bridge, WIDTH, HEIGHT)
        try {
            assertEquals(ReaderOcrRowComponentPlanner.Reason.UNSEEDED_SUPPORT, weakPlan.reason)
            assertFalse(weakPlan.planned)
            assertFalse(bridgePlan.planned)
            assertEquals(ReaderOcrRowComponentPlanner.Reason.NO_SEPARATE_ROWS_AND_SIDE, bridgePlan.reason)
        } finally {
            weakPlan.clear()
            bridgePlan.clear()
            weak.fill(0)
            bridge.fill(0)
        }
    }

    @Test
    fun capacitiesAndOpaqueAnalysisContractAreCheckedBeforePlanning() {
        val huge = ReaderOcrRowComponentPlanner.plan(IntArray(0), Int.MAX_VALUE, Int.MAX_VALUE)
        val mismatch = ReaderOcrRowComponentPlanner.plan(IntArray(0), WIDTH, HEIGHT)
        val transparent = drawing().apply { this[0] = 0 }
        val alpha = ReaderOcrRowComponentPlanner.plan(transparent, WIDTH, HEIGHT)
        try {
            assertEquals(ReaderOcrRowComponentPlanner.Reason.INVALID_DIMENSIONS, huge.reason)
            assertEquals(ReaderOcrRowComponentPlanner.Reason.PIXEL_COUNT_MISMATCH, mismatch.reason)
            assertEquals(ReaderOcrRowComponentPlanner.Reason.NON_OPAQUE_INPUT, alpha.reason)
            assertEquals(0, huge.supportAssignment.size)
            assertEquals(0, mismatch.supportAssignment.size)
            assertEquals(0, alpha.supportAssignment.size)
        } finally {
            huge.clear()
            mismatch.clear()
            alpha.clear()
            transparent.fill(0)
        }
    }

    private fun drawing(): IntArray = IntArray(WIDTH * HEIGHT) { 0xff000000.toInt() }.apply {
        for (x in 60 until 132 step 12) {
            rectangle(this, x, 12, x + 7, 22, WHITE)
            rectangle(this, x, 34, x + 7, 44, WHITE)
        }
        rectangle(this, 12, 12, 22, 44, WHITE)
    }

    private fun rectangle(pixels: IntArray, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        for (y in y0 until y1) for (x in x0 until x1) pixels[y * WIDTH + x] = color
    }

    private companion object {
        const val WIDTH = 180
        const val HEIGHT = 64
        val WHITE = 0xffffffff.toInt()
    }
}
