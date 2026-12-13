package mihon.translation

import kotlin.math.max
import kotlin.math.min

/** Order only: one horizontal row column and an optional taller side block; no coverage claim. */
internal object PaddleCaptionOrder {
    enum class Direction { HORIZONTAL_LTR }
    enum class Reason {
        ACCEPTED,
        INVALID_DIMENSIONS,
        TOO_FEW_ITEMS,
        TOO_MANY_ITEMS,
        INVALID_IDS,
        INVALID_BOUNDS,
        CORE_OVERLAP,
        AMBIGUOUS_COLUMN_BRIDGE,
        NO_MULTILINE_BODY,
        MULTIPLE_BODY_COLUMNS,
        NON_HORIZONTAL_BODY,
        MULTIPLE_SIDE_BLOCKS,
        BLOCK_X_OVERLAP,
        SIDE_NOT_TALL,
        SIDE_NOT_SPANNING_MULTIPLE_ROWS,
    }

    data class Item(val id: Int, val core: PaddleDetectorPostprocess.Bounds)

    data class Plan(
        val reason: Reason,
        /** Left-to-right blocks; the body block contains top-to-bottom local item IDs. */
        val blockOrder: List<List<Int>> = emptyList(),
        /** Body row IDs only, excluding the optional side block. */
        val rowOrder: List<Int> = emptyList(),
        val direction: Direction = Direction.HORIZONTAL_LTR,
    ) {
        val accepted: Boolean get() = reason == Reason.ACCEPTED
        val order: List<Int> get() = blockOrder.flatten()
    }

    fun plan(items: List<Item>, width: Int, height: Int): Plan {
        fun reject(reason: Reason) = Plan(reason)
        if (width !in 1..4096 || height !in 1..4096) return reject(Reason.INVALID_DIMENSIONS)
        if (items.size > 64) return reject(Reason.TOO_MANY_ITEMS)
        if (items.size < 2) return reject(Reason.TOO_FEW_ITEMS)
        if (items.any { it.id < 0 } || items.map { it.id }.toSet().size != items.size) {
            return reject(Reason.INVALID_IDS)
        }
        if (items.any {
                val box = it.core
                box.x0 < 0 || box.y0 < 0 || box.x1 > width || box.y1 > height ||
                    box.x0 >= box.x1 || box.y0 >= box.y1
            }
        ) {
            return reject(Reason.INVALID_BOUNDS)
        }
        for (a in items.indices) {
            for (b in a + 1 until items.size) {
                if (overlapX(items[a].core, items[b].core) > 0 &&
                    overlapY(items[a].core, items[b].core) > 0
                ) {
                    return reject(Reason.CORE_OVERLAP)
                }
            }
        }
        val parents = IntArray(items.size) { it }
        try {
            fun find(index: Int): Int {
                var root = index
                while (parents[root] != root) root = parents[root]
                var cursor = index
                while (parents[cursor] != cursor) {
                    val next = parents[cursor]
                    parents[cursor] = root
                    cursor = next
                }
                return root
            }
            for (a in items.indices) {
                for (b in a + 1 until items.size) {
                    val first = items[a].core
                    val second = items[b].core
                    if (overlapX(first, second) * 2L >= min(first.width, second.width)) {
                        parents[find(a)] = find(b)
                    }
                }
            }
            val columns = items.indices.groupBy(::find).values.map { indices -> indices.map(items::get) }
            for (column in columns) {
                val commonWidth = column.minOf { it.core.x1 } - column.maxOf { it.core.x0 }
                if (commonWidth * 2L < column.minOf { it.core.width }) {
                    return reject(Reason.AMBIGUOUS_COLUMN_BRIDGE)
                }
            }
            val bodies = columns.filter { it.size >= 2 }
            if (bodies.isEmpty()) return reject(Reason.NO_MULTILINE_BODY)
            if (bodies.size != 1) return reject(Reason.MULTIPLE_BODY_COLUMNS)
            val rows = bodies.single().sortedBy { it.core.y0 }
            if (rows.any { it.core.width.toLong() < it.core.height * 2L }) {
                return reject(Reason.NON_HORIZONTAL_BODY)
            }
            val sideColumns = columns.filter { it !== bodies.single() }
            if (sideColumns.size > 1) return reject(Reason.MULTIPLE_SIDE_BLOCKS)
            val rowOrder = rows.map { it.id }
            if (sideColumns.isEmpty()) return Plan(Reason.ACCEPTED, listOf(rowOrder), rowOrder)
            val side = sideColumns.single().single()
            val bodyLeft = rows.minOf { it.core.x0 }
            val bodyRight = rows.maxOf { it.core.x1 }
            val sideIsLeft = side.core.x1 <= bodyLeft
            val sideIsRight = side.core.x0 >= bodyRight
            if (!sideIsLeft && !sideIsRight) return reject(Reason.BLOCK_X_OVERLAP)
            val heights = rows.map { it.core.height }.sorted()
            val middle = heights.size / 2
            val medianTimesTwo = if (heights.size % 2 == 0) {
                heights[middle - 1] + heights[middle]
            } else {
                heights[middle] * 2
            }
            if (side.core.height * 4L < medianTimesTwo * 3L) return reject(Reason.SIDE_NOT_TALL)
            // Edge-only contact is insufficient: the side must overlap at least half of two rows.
            if (rows.count { overlapY(side.core, it.core) * 2L >= it.core.height } < 2) {
                return reject(Reason.SIDE_NOT_SPANNING_MULTIPLE_ROWS)
            }
            val sideOrder = listOf(side.id)
            val blocks = if (sideIsLeft) listOf(sideOrder, rowOrder) else listOf(rowOrder, sideOrder)
            return Plan(Reason.ACCEPTED, blocks, rowOrder)
        } finally {
            parents.fill(-1)
        }
    }

    private fun overlapX(a: PaddleDetectorPostprocess.Bounds, b: PaddleDetectorPostprocess.Bounds): Int =
        min(a.x1, b.x1) - max(a.x0, b.x0)

    private fun overlapY(a: PaddleDetectorPostprocess.Bounds, b: PaddleDetectorPostprocess.Bounds): Int =
        min(a.y1, b.y1) - max(a.y0, b.y0)
}
