package mihon.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaddleCaptionOrderTest {
    @Test
    fun sideBlocksStayOutsideTheTopToBottomBodyRowsOnEitherSide() {
        val rows = listOf(item(9, 100, 30, 240, 50), item(4, 100, 80, 240, 100))
        val left = PaddleCaptionOrder.plan(rows + item(17, 20, 20, 55, 115), 320, 150)
        val right = PaddleCaptionOrder.plan(rows + item(17, 260, 20, 295, 115), 320, 150)
        assertTrue(left.reason.toString(), left.accepted)
        assertTrue(right.reason.toString(), right.accepted)
        assertEquals(PaddleCaptionOrder.Direction.HORIZONTAL_LTR, left.direction)
        assertEquals(listOf(listOf(17), listOf(9, 4)), left.blockOrder)
        assertEquals(listOf(listOf(9, 4), listOf(17)), right.blockOrder)
        assertEquals(listOf(9, 4), left.rowOrder)
        assertEquals(listOf(9, 4), right.rowOrder)
        assertEquals(listOf(17, 9, 4), left.order)
        assertEquals(listOf(9, 4, 17), right.order)
    }

    @Test
    fun inputPermutationIntegerScaleAndTranslationPreserveTheLocalIdOrder() {
        val original = listOf(
            item(9, 100, 30, 240, 50),
            item(4, 100, 80, 240, 100),
            item(17, 20, 20, 55, 115),
        )
        val permutations = listOf(
            listOf(0, 1, 2),
            listOf(0, 2, 1),
            listOf(1, 0, 2),
            listOf(1, 2, 0),
            listOf(2, 0, 1),
            listOf(2, 1, 0),
        )
        for (scale in listOf(1, 2, 3)) {
            for (permutation in permutations) {
                val moved = permutation.map { index ->
                    val value = original[index]
                    val box = value.core
                    item(
                        value.id,
                        box.x0 * scale + 7,
                        box.y0 * scale + 11,
                        box.x1 * scale + 7,
                        box.y1 * scale + 11,
                    )
                }
                val before = moved.toList()
                val plan = PaddleCaptionOrder.plan(moved, 320 * scale + 7, 150 * scale + 11)
                assertTrue(plan.reason.toString(), plan.accepted)
                assertEquals(listOf(17, 9, 4), plan.order)
                assertEquals(before, moved)
            }
        }
    }

    @Test
    fun oneColumnNeedsNoSideAndCanContainMoreThanTwoRows() {
        val rows = listOf(
            item(2, 30, 50, 200, 65),
            item(9, 35, 90, 205, 105),
            item(4, 25, 10, 195, 25),
        )
        val plan = PaddleCaptionOrder.plan(rows, 240, 130)
        assertTrue(plan.reason.toString(), plan.accepted)
        assertEquals(listOf(listOf(4, 2, 9)), plan.blockOrder)
        assertEquals(listOf(4, 2, 9), plan.rowOrder)
        assertEquals(plan.rowOrder, plan.order)
    }

    @Test
    fun sameRowWordsTwoColumnTablesTransitiveBridgesAndOverlappingCoresAreRejected() {
        reject(
            listOf(item(1, 10, 10, 60, 20), item(2, 80, 10, 130, 20)),
            PaddleCaptionOrder.Reason.NO_MULTILINE_BODY,
        )
        reject(
            listOf(
                item(1, 10, 10, 80, 20),
                item(2, 10, 40, 80, 50),
                item(3, 120, 10, 190, 20),
                item(4, 120, 40, 190, 50),
            ),
            PaddleCaptionOrder.Reason.MULTIPLE_BODY_COLUMNS,
        )
        reject(
            listOf(
                item(1, 0, 10, 100, 20),
                item(2, 40, 40, 140, 50),
                item(3, 80, 70, 180, 80),
            ),
            PaddleCaptionOrder.Reason.AMBIGUOUS_COLUMN_BRIDGE,
        )
        reject(
            listOf(item(1, 100, 30, 240, 50), item(2, 100, 40, 240, 60)),
            PaddleCaptionOrder.Reason.CORE_OVERLAP,
        )
        reject(
            listOf(item(1, 10, 10, 20, 50), item(2, 10, 60, 20, 100)),
            PaddleCaptionOrder.Reason.NON_HORIZONTAL_BODY,
        )
    }

    @Test
    fun similarHeightSingletonMultipleSidesAndEdgeSkimmingDoNotBecomeSideBlocks() {
        val rows = listOf(item(9, 100, 30, 240, 50), item(4, 100, 80, 240, 100))
        reject(rows + item(17, 20, 20, 55, 40), PaddleCaptionOrder.Reason.SIDE_NOT_TALL)
        reject(
            rows + item(17, 20, 5, 55, 45),
            PaddleCaptionOrder.Reason.SIDE_NOT_SPANNING_MULTIPLE_ROWS,
        )
        reject(
            rows + item(17, 20, 49, 55, 81),
            PaddleCaptionOrder.Reason.SIDE_NOT_SPANNING_MULTIPLE_ROWS,
        )
        reject(
            rows + item(17, 20, 20, 55, 115) + item(18, 260, 20, 295, 115),
            PaddleCaptionOrder.Reason.MULTIPLE_SIDE_BLOCKS,
        )
        val adjacentRows = listOf(item(9, 100, 30, 240, 50), item(4, 100, 50, 240, 70))
        val atLimit = PaddleCaptionOrder.plan(adjacentRows + item(17, 20, 35, 55, 65), 320, 150)
        assertTrue(atLimit.reason.toString(), atLimit.accepted)
        reject(adjacentRows + item(17, 20, 35, 55, 64), PaddleCaptionOrder.Reason.SIDE_NOT_TALL)
    }

    @Test
    fun dimensionsIdsBoundsAndTheSixtyFourItemBudgetAreExplicit() {
        val rows = listOf(item(9, 100, 30, 240, 50), item(4, 100, 80, 240, 100))
        assertEquals(PaddleCaptionOrder.Reason.INVALID_DIMENSIONS, PaddleCaptionOrder.plan(rows, 0, 150).reason)
        assertEquals(PaddleCaptionOrder.Reason.INVALID_DIMENSIONS, PaddleCaptionOrder.plan(rows, 320, 4097).reason)
        reject(emptyList(), PaddleCaptionOrder.Reason.TOO_FEW_ITEMS)
        reject(rows.take(1), PaddleCaptionOrder.Reason.TOO_FEW_ITEMS)
        reject(listOf(rows[0], rows[1].copy(id = 9)), PaddleCaptionOrder.Reason.INVALID_IDS)
        reject(listOf(rows[0], rows[1].copy(id = -1)), PaddleCaptionOrder.Reason.INVALID_IDS)
        reject(listOf(rows[0], item(4, 100, 80, 100, 100)), PaddleCaptionOrder.Reason.INVALID_BOUNDS)
        reject(listOf(rows[0], item(4, -1, 80, 240, 100)), PaddleCaptionOrder.Reason.INVALID_BOUNDS)
        reject(listOf(rows[0], item(4, 100, 80, 321, 100)), PaddleCaptionOrder.Reason.INVALID_BOUNDS)
        val many = List(64) { item(it, 10, it * 4 + 1, 210, it * 4 + 3) }
        val accepted = PaddleCaptionOrder.plan(many.reversed(), 240, 300)
        assertTrue(accepted.reason.toString(), accepted.accepted)
        assertEquals((0 until 64).toList(), accepted.order)
        val rejected = PaddleCaptionOrder.plan(many + item(64, 10, 290, 210, 292), 240, 300)
        assertEquals(PaddleCaptionOrder.Reason.TOO_MANY_ITEMS, rejected.reason)
        assertTrue(rejected.order.isEmpty())
    }

    private fun reject(items: List<PaddleCaptionOrder.Item>, reason: PaddleCaptionOrder.Reason) {
        val plan = PaddleCaptionOrder.plan(items, 320, 150)
        assertFalse(plan.accepted)
        assertEquals(reason, plan.reason)
        assertTrue(plan.order.isEmpty())
    }

    private fun item(id: Int, x0: Int, y0: Int, x1: Int, y1: Int) = PaddleCaptionOrder.Item(
        id,
        PaddleDetectorPostprocess.Bounds(x0, y0, x1, y1),
    )
}
