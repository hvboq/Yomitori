package mihon.translation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PaddleDetectorPostprocessTest {
    @Test
    fun nonuniformSourceRestorationRoundsOutwardAndKeepsOverlappingExpandedCandidates() {
        val map = FloatArray(10 * 8)
        fill(map, 10, 2, 1, 5, 4, 0.8f)
        fill(map, 10, 7, 5, 10, 8, 0.8f)
        val before = map.clone()
        val result = PaddleDetectorPostprocess.process(map, 10, 8, 23, 19)
        assertArrayEquals(before, map, 0f)
        assertEquals(2, result.componentCount)
        assertEquals(18, result.thresholdSupportPixels)
        assertEquals(listOf(0, 1), result.candidates.map { it.localIndex })
        val first = result.candidates[0]
        assertEquals(bounds(2, 1, 5, 4), first.rawMapBounds)
        assertEquals(bounds(0, 0, 7, 6), first.expandedMapBounds)
        assertEquals(bounds(4, 2, 12, 10), first.sourceCore)
        assertEquals(bounds(0, 0, 17, 15), first.sourceExpanded)
        val second = result.candidates[1]
        assertEquals(bounds(7, 5, 10, 8), second.rawMapBounds)
        assertEquals(bounds(5, 3, 10, 8), second.expandedMapBounds)
        assertEquals(bounds(16, 11, 23, 19), second.sourceCore)
        assertEquals(bounds(11, 7, 23, 19), second.sourceExpanded)
        val whole = PaddleDetectorPostprocess.process(FloatArray(9) { 1f }, 3, 3, 23, 19).candidates.single()
        assertEquals(bounds(0, 0, 23, 19), whole.sourceCore)
        assertEquals(whole.sourceCore, whole.sourceExpanded)
    }

    @Test
    fun diagonalNeighborsJoinWhileSmallAreaAndLowConfidenceComponentsAreCountedSeparately() {
        val map = FloatArray(14 * 14)
        for ((x, y) in listOf(1 to 1, 2 to 1, 3 to 2, 1 to 3, 2 to 3, 3 to 3)) {
            map[y * 14 + x] = 0.7f
        }
        fill(map, 14, 8, 1, 10, 4, 0.9f)
        for ((x, y) in listOf(1 to 8, 3 to 8, 2 to 9, 1 to 10, 3 to 10)) {
            map[y * 14 + x] = 0.9f
        }
        fill(map, 14, 8, 8, 11, 11, 0.2f)
        val result = PaddleDetectorPostprocess.process(map, 14, 14, 140, 140)
        assertEquals(4, result.componentCount)
        assertEquals(26, result.thresholdSupportPixels)
        assertEquals(2, result.rejectedSmallComponents)
        assertEquals(1, result.rejectedLowConfidenceComponents)
        val accepted = result.candidates.single()
        assertEquals(6, accepted.supportPixels)
        assertEquals(bounds(1, 1, 4, 4), accepted.rawMapBounds)
        assertEquals(0.7f, accepted.score, 0f)
    }

    @Test
    fun confidenceAtThresholdUsesDoubleAccumulationAndPaddingRemainsInMapCoordinates() {
        val map = FloatArray(20 * 20)
        fill(map, 20, 3, 4, 13, 14, 0.45f)
        val candidate = PaddleDetectorPostprocess.process(map, 20, 20, 37, 31).candidates.single()
        assertEquals(0.45f.toRawBits(), candidate.score.toRawBits())
        assertEquals(100, candidate.supportPixels)
        assertEquals(bounds(0, 1, 16, 17), candidate.expandedMapBounds)
        assertEquals(bounds(5, 6, 25, 22), candidate.sourceCore)
        assertEquals(bounds(0, 1, 30, 27), candidate.sourceExpanded)
    }

    @Test
    fun invalidShapeCapacityAndEveryInvalidProbabilityFailWithoutChangingTheInput() {
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -0.1f, 1.1f)) {
            val map = FloatArray(9) { 0.8f }.apply { this[8] = invalid }
            val bits = map.map { it.toRawBits() }.toIntArray()
            assertThrows(IllegalArgumentException::class.java) {
                PaddleDetectorPostprocess.process(map, 3, 3, 9, 9)
            }
            assertArrayEquals(bits, map.map { it.toRawBits() }.toIntArray())
        }
        for ((w, h) in listOf(0 to 3, 1185 to 3, Int.MAX_VALUE to Int.MAX_VALUE, 3 to 3)) {
            assertThrows(IllegalArgumentException::class.java) {
                PaddleDetectorPostprocess.process(FloatArray(0), w, h, 9, 9)
            }
        }
        for ((w, h) in listOf(0 to 9, 9 to 4097)) {
            assertThrows(IllegalArgumentException::class.java) {
                PaddleDetectorPostprocess.process(FloatArray(9), 3, 3, w, h)
            }
        }
    }

    @Test
    fun allOneThousandAcceptedComponentsRemainAndTheNextFailsRatherThanTruncating() {
        val map = FloatArray(160 * 160)
        for (index in 0 until 1000) {
            val x = index % 32 * 5 + 1
            val y = index / 32 * 5 + 1
            fill(map, 160, x, y, x + 3, y + 3, 0.9f)
        }
        val result = PaddleDetectorPostprocess.process(map, 160, 160, 320, 320)
        assertEquals(1000, result.componentCount)
        assertEquals(1000, result.candidates.size)
        assertEquals((0 until 1000).toList(), result.candidates.map { it.localIndex })
        fill(map, 160, 41, 156, 44, 159, 0.9f)
        val before = map.clone()
        assertThrows(IllegalStateException::class.java) {
            PaddleDetectorPostprocess.process(map, 160, 160, 320, 320)
        }
        assertArrayEquals(before, map, 0f)
    }

    @Test
    fun rejectedComponentsDoNotConsumeTheAcceptedCandidateBudget() {
        val map = FloatArray(80 * 80)
        for (y in 0 until 80 step 2) for (x in 0 until 80 step 2) map[y * 80 + x] = 0.9f
        val result = PaddleDetectorPostprocess.process(map, 80, 80, 80, 80)
        assertEquals(1600, result.componentCount)
        assertEquals(1600, result.rejectedSmallComponents)
        assertEquals(1600, result.thresholdSupportPixels)
        assertEquals(0, result.candidates.size)
    }

    private fun bounds(x0: Int, y0: Int, x1: Int, y1: Int) = PaddleDetectorPostprocess.Bounds(x0, y0, x1, y1)

    private fun fill(map: FloatArray, width: Int, x0: Int, y0: Int, x1: Int, y1: Int, value: Float) {
        for (y in y0 until y1) for (x in x0 until x1) map[y * width + x] = value
    }
}
