package mihon.translation

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Bounded, model-free geometry for a diagnostic two-row dark label with one larger component group.
 *
 * The caller lends an opaque analysis raster; it is never changed or retained. The returned Plan
 * owns only its core-assignment array and must be cleared after observation. Bright-core coverage
 * is deliberately not a claim about glyphs, antialias pixels, digits, reading order or OCR quality.
 * No production OCR path calls this planner.
 */
internal object ReaderOcrRowSplitPlanner {
    const val MAX_WIDTH = 4096
    const val MAX_HEIGHT = 256
    const val MAX_PIXELS = 262144
    const val MAX_COMPONENTS = 512

    private const val BRIGHT_THRESHOLD = 192
    private const val DARK_THRESHOLD = 128
    private const val OUTER_BACKGROUND_FRAME = 2
    private const val CONTEXT_RING = 2

    enum class Variant { INK_BOX, HORIZONTAL_CELL }

    enum class Kind { TEXT_ROW0, TEXT_ROW1, LARGE_COMPONENT }

    enum class Reason {
        PLANNED,
        INVALID_DIMENSIONS,
        PIXEL_COUNT_MISMATCH,
        UNSUPPORTED_PARENT_DIRECTION,
        NON_OPAQUE_INPUT,
        INSUFFICIENT_DARK_BACKGROUND,
        UNKNOWN_BOUNDARY_INK,
        NO_INTERIOR_BRIGHT_CORE,
        CORE_NEAR_BOUNDARY,
        TOO_MANY_COMPONENTS,
        NO_LARGE_COMPONENT,
        AMBIGUOUS_LARGE_COMPONENTS,
        NO_CLEAR_TWO_ROWS,
        ROW_BRIDGE_OR_OVERLAP,
        AMBIGUOUS_COMPONENT_ASSIGNMENT,
        NON_HORIZONTAL_TEXT_ROWS,
        LARGE_GROUP_NOT_SEPARATE,
        CELL_OVERLAP,
        HORIZONTAL_CELL_UNAVAILABLE,
        CORE_COVERAGE_MISMATCH,
    }

    data class Bounds(val left: Int, val top: Int, val rightExclusive: Int, val bottomExclusive: Int) {
        val width: Int get() = rightExclusive - left
        val height: Int get() = bottomExclusive - top

        fun contains(x: Int, y: Int): Boolean =
            x >= left && x < rightExclusive && y >= top && y < bottomExclusive

        internal fun contains(other: Bounds): Boolean =
            other.left >= left && other.top >= top &&
                other.rightExclusive <= rightExclusive && other.bottomExclusive <= bottomExclusive

        internal fun overlaps(other: Bounds): Boolean =
            left < other.rightExclusive && rightExclusive > other.left &&
                top < other.bottomExclusive && bottomExclusive > other.top
    }

    data class Group(
        val id: Int,
        val kind: Kind,
        val inkBounds: Bounds,
        val cellBounds: Bounds,
        val corePixelCount: Int,
    )

    class Plan internal constructor(
        val width: Int,
        val height: Int,
        val variant: Variant,
        val reason: Reason,
        val groups: List<Group>,
        /** -1: not defined core; -2: unassigned core after abstention; 0/1/2: group ID. */
        val coreAssignment: IntArray,
        val definedCorePixels: Int,
        val assignedCorePixels: Int,
        val componentCount: Int,
        val tallComponentCount: Int,
        val medianComponentHeight: Float,
        val darkPixels: Int,
        val boundaryConnectedBrightPixels: Int,
        val deepBoundaryConnectedBrightPixels: Int,
        val rowGapMergeLimitPixels: Int,
        val mergedSmallGaps: Int,
        val rowSeparationPixels: Int,
        /** Only extension beyond the initial context ring is counted as checked dark background. */
        val horizontalExpandedBackgroundPixels: Int,
    ) {
        val planned: Boolean get() = reason == Reason.PLANNED
        val definedCoreCoverageExact: Boolean
            get() = planned && assignedCorePixels == definedCorePixels &&
                groups.sumOf { it.corePixelCount } == definedCorePixels &&
                coreAssignment.count { it >= 0 } == definedCorePixels

        /** Clears this result's owned assignment; never clears the caller's raster. */
        fun clear() {
            coreAssignment.fill(-1)
        }
    }

    private data class Component(val id: Int, val bounds: Bounds, val pixels: Int)

    data class ComponentMetric(val id: Int, val bounds: Bounds, val corePixels: Int)

    data class HeightMetrics(
        val sortedHeights: List<Int>,
        val median: Float,
        val q3Index: Int,
        val q3: Int,
        val upperClusterSplitIndex: Int?,
        val bodyHeight: Float,
        val maximum: Int,
        val tallMinimum: Int,
        val tallIds: List<Int>,
    )

    data class TallPairMetric(
        val firstId: Int,
        val secondId: Int,
        val verticalOverlap: Int,
        val horizontalGap: Int,
        val minimumHeight: Int,
        val maximumHeight: Int,
        val insufficientVerticalOverlap: Boolean,
        val excessiveHorizontalGap: Boolean,
    )

    data class SeparationMetric(
        val large: Bounds,
        val firstRow: Bounds,
        val secondRow: Bounds,
        val firstRowCenter: Int,
        val secondRowCenter: Int,
        val horizontallySeparate: Boolean,
        val overlapsFirstRowBand: Boolean,
        val overlapsSecondRowBand: Boolean,
    )

    /** Optional owned observations. A null sink makes no diagnostic copies or collections. */
    class Diagnostics {
        private val observedComponents = ArrayList<ComponentMetric>()
        private var begun = false
        val components: List<ComponentMetric> get() = observedComponents
        var componentOf: IntArray = IntArray(0)
            private set
        var componentsComplete = false
            private set
        var heights: HeightMetrics? = null
            private set
        var rejectedPair: TallPairMetric? = null
            private set
        var separation: SeparationMetric? = null
            private set
        var finalReason: Reason? = null
            private set
        var rejectionDetail: String? = null
            private set
        var cleared = false
            private set

        internal fun begin() {
            check(!begun && !cleared) { "ONE_DIAGNOSTIC_SINK_PER_PLAN_REQUIRED" }
            begun = true
        }

        internal fun component(
            id: Int,
            bounds: Bounds,
            corePixels: Int,
        ) {
            check(begun && !cleared && observedComponents.size < MAX_COMPONENTS)
            check(id == observedComponents.size && corePixels > 0)
            observedComponents += ComponentMetric(id, bounds, corePixels)
        }

        internal fun heightMetrics(
            sortedHeights: List<Int>,
            median: Float,
            upperClusterSplitIndex: Int?,
            bodyHeight: Float,
            tallMinimum: Int,
            tallIds: List<Int>,
        ) {
            check(sortedHeights.isNotEmpty() && sortedHeights.size == observedComponents.size)
            val q3Index = (sortedHeights.size - 1) * 3 / 4
            heights = HeightMetrics(
                sortedHeights.toList(),
                median,
                q3Index,
                sortedHeights[q3Index],
                upperClusterSplitIndex,
                bodyHeight,
                sortedHeights.last(),
                tallMinimum,
                tallIds.toList(),
            )
            componentsComplete = true
        }

        internal fun rejectedTallCount() {
            rejectionDetail = "TALL_COUNT_EXCEEDS_FOUR"
        }

        internal fun rejectedTallPair(
            firstId: Int,
            secondId: Int,
            overlap: Int,
            xGap: Int,
            minimumHeight: Int,
            maximumHeight: Int,
        ) {
            val vertical = overlap * 2 < minimumHeight
            val horizontal = xGap > maximumHeight
            check(vertical || horizontal)
            rejectedPair = TallPairMetric(
                firstId,
                secondId,
                overlap,
                xGap,
                minimumHeight,
                maximumHeight,
                vertical,
                horizontal,
            )
            rejectionDetail = when {
                vertical && horizontal -> "TALL_PAIR_VERTICAL_OVERLAP_AND_HORIZONTAL_GAP"
                vertical -> "TALL_PAIR_INSUFFICIENT_VERTICAL_OVERLAP"
                else -> "TALL_PAIR_EXCESSIVE_HORIZONTAL_GAP"
            }
        }

        internal fun rejectedSeparation(
            large: Bounds,
            firstRow: Bounds,
            secondRow: Bounds,
        ) {
            val firstCenter = (firstRow.top + firstRow.bottomExclusive - 1) / 2
            val secondCenter = (secondRow.top + secondRow.bottomExclusive - 1) / 2
            val horizontal = large.rightExclusive < min(firstRow.left, secondRow.left) ||
                large.left > max(firstRow.rightExclusive, secondRow.rightExclusive)
            val firstOverlap = large.top < firstRow.bottomExclusive && large.bottomExclusive > firstRow.top
            val secondOverlap = large.top < secondRow.bottomExclusive && large.bottomExclusive > secondRow.top
            separation = SeparationMetric(
                large,
                firstRow,
                secondRow,
                firstCenter,
                secondCenter,
                horizontal,
                firstOverlap,
                secondOverlap,
            )
            rejectionDetail = "LARGE_GROUP_SEPARATION_PREDICATES_FAILED"
        }

        internal fun finish(reason: Reason, membership: IntArray? = null) {
            check(begun && !cleared)
            componentOf.fill(-1)
            componentOf = membership?.copyOf() ?: IntArray(0)
            val previousReason = finalReason
            finalReason = reason
            if (rejectionDetail == null || rejectionDetail == previousReason?.name) rejectionDetail = reason.name
        }

        /** Clears only the diagnostic sink's owned arrays and observations. */
        fun clear() {
            componentOf.fill(-1)
            componentOf = IntArray(0)
            observedComponents.clear()
            heights = null
            rejectedPair = null
            separation = null
            finalReason = null
            rejectionDetail = null
            componentsComplete = false
            cleared = true
        }
    }

    fun plan(
        argb: IntArray,
        width: Int,
        height: Int,
        variant: Variant = Variant.INK_BOX,
        parentDirection: String = "h",
        diagnostics: Diagnostics? = null,
    ): Plan {
        diagnostics?.begin()
        fun unavailable(reason: Reason): Plan {
            diagnostics?.finish(reason)
            return Plan(
                width, height, variant, reason, emptyList(), IntArray(0), 0, 0, 0, 0, 0f,
                0, 0, 0, 0, 0, 0, 0,
            )
        }
        if (width !in 4..MAX_WIDTH || height !in 8..MAX_HEIGHT ||
            width.toLong() * height > MAX_PIXELS
        ) {
            return unavailable(Reason.INVALID_DIMENSIONS)
        }
        val area = width * height
        if (argb.size != area) return unavailable(Reason.PIXEL_COUNT_MISMATCH)
        if (parentDirection != "h") return unavailable(Reason.UNSUPPORTED_PARENT_DIRECTION)

        val bright = BooleanArray(area)
        val boundary = BooleanArray(area)
        val componentOf = IntArray(area) { -1 }
        val queue = IntArray(area)
        val assignments = IntArray(area) { -1 }
        var defined = 0
        var dark = 0
        var boundaryCount = 0
        var deepBoundaryCount = 0
        var componentCount = 0
        var tallCount = 0
        var medianHeight = 0f
        var gapLimit = 0
        var mergedGaps = 0
        var rowGap = 0
        var expandedBackground = 0

        fun result(reason: Reason, groups: List<Group> = emptyList()): Plan {
            if (reason != Reason.PLANNED) {
                for (index in assignments.indices) if (assignments[index] >= 0) assignments[index] = -2
            }
            diagnostics?.finish(reason, componentOf)
            return Plan(
                width, height, variant, reason, groups, assignments, defined,
                if (reason == Reason.PLANNED) assignments.count { it >= 0 } else 0,
                componentCount, tallCount, medianHeight, dark, boundaryCount, deepBoundaryCount,
                gapLimit, mergedGaps, rowGap, expandedBackground,
            )
        }

        try {
            for (index in argb.indices) {
                val pixel = argb[index]
                if (pixel ushr 24 != 255) return result(Reason.NON_OPAQUE_INPUT)
                val red = pixel ushr 16 and 255
                val green = pixel ushr 8 and 255
                val blue = pixel and 255
                bright[index] = min(red, min(green, blue)) > BRIGHT_THRESHOLD
                if (max(red, max(green, blue)) < DARK_THRESHOLD) dark++
            }

            var head = 0
            var tail = 0
            fun enqueueBoundary(index: Int) {
                if (bright[index] && !boundary[index]) {
                    boundary[index] = true
                    queue[tail++] = index
                }
            }
            for (x in 0 until width) {
                enqueueBoundary(x)
                enqueueBoundary((height - 1) * width + x)
            }
            for (y in 1 until height - 1) {
                enqueueBoundary(y * width)
                enqueueBoundary(y * width + width - 1)
            }
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                if (x > 0) enqueueBoundary(index - 1)
                if (x + 1 < width) enqueueBoundary(index + 1)
                if (y > 0) enqueueBoundary(index - width)
                if (y + 1 < height) enqueueBoundary(index + width)
            }
            for (index in 0 until area) {
                if (boundary[index]) {
                    boundaryCount++
                    val x = index % width
                    val y = index / width
                    if (min(min(x, width - 1 - x), min(y, height - 1 - y)) >= OUTER_BACKGROUND_FRAME) {
                        deepBoundaryCount++
                    }
                } else if (bright[index]) {
                    assignments[index] = -2
                    defined++
                }
            }
            if (dark.toLong() * 100 < area.toLong() * 55) return result(Reason.INSUFFICIENT_DARK_BACKGROUND)
            // This rejects an unknown boundary-connected shape, not a proven clipped glyph.
            if (deepBoundaryCount > 0) return result(Reason.UNKNOWN_BOUNDARY_INK)
            if (defined == 0) return result(Reason.NO_INTERIOR_BRIGHT_CORE)

            val components = ArrayList<Component>()
            for (seed in 0 until area) {
                if (assignments[seed] != -2 || componentOf[seed] >= 0) continue
                if (components.size >= MAX_COMPONENTS) return result(Reason.TOO_MANY_COMPONENTS)
                val id = components.size
                head = 0
                tail = 1
                queue[0] = seed
                componentOf[seed] = id
                var left = seed % width
                var right = left + 1
                var top = seed / width
                var bottom = top + 1
                while (head < tail) {
                    val index = queue[head++]
                    val x = index % width
                    val y = index / width
                    left = min(left, x)
                    right = max(right, x + 1)
                    top = min(top, y)
                    bottom = max(bottom, y + 1)
                    for (ny in max(0, y - 1)..min(height - 1, y + 1)) {
                        for (nx in max(0, x - 1)..min(width - 1, x + 1)) {
                            val next = ny * width + nx
                            if (assignments[next] == -2 && componentOf[next] < 0) {
                                componentOf[next] = id
                                queue[tail++] = next
                            }
                        }
                    }
                }
                val bounds = Bounds(left, top, right, bottom)
                components += Component(id, bounds, tail)
                diagnostics?.component(id, bounds, tail)
                componentCount = components.size
                if (left <= 1 || top <= 1 || right >= width - 1 || bottom >= height - 1) {
                    return result(Reason.CORE_NEAR_BOUNDARY)
                }
            }
            val heights = components.map { it.bounds.height }.sorted()
            medianHeight = if (heights.size % 2 == 0) {
                (heights[heights.size / 2 - 1] + heights[heights.size / 2]) / 2f
            } else {
                heights[heights.size / 2].toFloat()
            }
            // Bright-core fragments skew percentiles; a separated upper cluster is independent of fragment count.
            val upperClusterSplitIndex = (1 until heights.size).lastOrNull { index ->
                heights.size - index <= 4 && heights[index] >= ceil(heights[index - 1] * 1.75f).toInt()
            }
            val bodyHeight = upperClusterSplitIndex?.let { heights[it - 1].toFloat() }
                ?: max(medianHeight, heights[(heights.size - 1) * 3 / 4].toFloat())
            val tallMinimum = ceil(bodyHeight * 1.75f).toInt()
            val tall = components.filter { it.bounds.height >= tallMinimum }
            tallCount = tall.size
            diagnostics?.heightMetrics(
                heights,
                medianHeight,
                upperClusterSplitIndex,
                bodyHeight,
                tallMinimum,
                tall.map { it.id },
            )
            if (tall.isEmpty()) return result(Reason.NO_LARGE_COMPONENT)
            if (tall.size > 4) {
                diagnostics?.rejectedTallCount()
                return result(Reason.AMBIGUOUS_LARGE_COMPONENTS)
            }
            for (first in tall.indices) {
                for (second in first + 1 until tall.size) {
                    val a = tall[first].bounds
                    val b = tall[second].bounds
                    val overlap = min(a.bottomExclusive, b.bottomExclusive) - max(a.top, b.top)
                    val xGap = max(a.left, b.left) - min(a.rightExclusive, b.rightExclusive)
                    if (overlap * 2 < min(a.height, b.height) || xGap > max(a.height, b.height)) {
                        diagnostics?.rejectedTallPair(
                            tall[first].id,
                            tall[second].id,
                            overlap,
                            xGap,
                            min(a.height, b.height),
                            max(a.height, b.height),
                        )
                        return result(Reason.AMBIGUOUS_LARGE_COMPONENTS)
                    }
                }
            }
            val tallIds = tall.map { it.id }.toSet()
            val text = components.filter { it.id !in tallIds }
            if (text.isEmpty()) return result(Reason.NO_CLEAR_TWO_ROWS)
            val occupied = BooleanArray(height)
            for (component in text) {
                for (y in component.bounds.top until component.bounds.bottomExclusive) occupied[y] = true
            }
            val runs = ArrayList<Bounds>()
            var y = 0
            while (y < height) {
                if (!occupied[y]) {
                    y++
                    continue
                }
                val start = y
                while (y < height && occupied[y]) y++
                runs += Bounds(0, start, width, y)
            }
            occupied.fill(false)
            gapLimit = max(1, bodyHeight.toInt() / 4)
            val bands = ArrayList<Bounds>()
            for (run in runs) {
                val previous = bands.lastOrNull()
                if (previous != null && run.top - previous.bottomExclusive <= gapLimit) {
                    bands[bands.lastIndex] = previous.copy(bottomExclusive = run.bottomExclusive)
                    mergedGaps++
                } else {
                    bands += run
                }
            }
            if (bands.size != 2) return result(Reason.NO_CLEAR_TWO_ROWS)
            rowGap = bands[1].top - bands[0].bottomExclusive
            if (rowGap < max(2, ceil(bodyHeight * 0.3f).toInt())) return result(Reason.ROW_BRIDGE_OR_OVERLAP)

            val groupOf = IntArray(components.size) { -1 }
            try {
                for (component in tall) groupOf[component.id] = 2
                for (component in text) {
                    val matches = bands.indices.filter { band -> bands[band].contains(component.bounds) }
                    if (matches.size != 1) return result(Reason.AMBIGUOUS_COMPONENT_ASSIGNMENT)
                    groupOf[component.id] = matches.single()
                }
                val grouped = (0..2).map { id -> components.filter { groupOf[it.id] == id } }
                if (grouped.any { it.isEmpty() }) return result(Reason.AMBIGUOUS_COMPONENT_ASSIGNMENT)
                val ink = grouped.map { union(it.map(Component::bounds)) }
                if ((0..1).any { ink[it].width < ink[it].height * 2 }) {
                    return result(Reason.NON_HORIZONTAL_TEXT_ROWS)
                }
                val large = ink[2]
                // A baseline-aligned badge can overlap both rows without reaching the first row's center.
                if (!(
                        large.rightExclusive < min(ink[0].left, ink[1].left) ||
                            large.left > max(ink[0].rightExclusive, ink[1].rightExclusive)
                        ) ||
                    (0..1).any { large.top >= ink[it].bottomExclusive || large.bottomExclusive <= ink[it].top }
                ) {
                    diagnostics?.rejectedSeparation(large, ink[0], ink[1])
                    return result(Reason.LARGE_GROUP_NOT_SEPARATE)
                }
                if (ink.indices.any { a -> (a + 1 until ink.size).any { b -> ink[a].overlaps(ink[b]) } }) {
                    return result(Reason.CELL_OVERLAP)
                }

                val cells = if (variant == Variant.INK_BOX) ink.toMutableList() else contextCells(ink, width, height)
                if (cells == null) return result(Reason.CELL_OVERLAP)
                if (variant == Variant.HORIZONTAL_CELL) {
                    for (id in cells.indices) {
                        var cell = cells[id]
                        var leftAllowed = true
                        var rightAllowed = true
                        var preferLeft = true
                        while (cell.width <= cell.height) {
                            var extended = false
                            for (side in if (preferLeft) listOf(-1, 1) else listOf(1, -1)) {
                                if ((side < 0 && !leftAllowed) || (side > 0 && !rightAllowed)) continue
                                val candidate = if (side < 0) {
                                    cell.copy(left = cell.left - 1)
                                } else {
                                    cell.copy(rightExclusive = cell.rightExclusive + 1)
                                }
                                val column = if (side < 0) candidate.left else candidate.rightExclusive - 1
                                val allowed = candidate.left >= 1 && candidate.rightExclusive <= width - 1 &&
                                    cells.indices.none { other -> other != id && candidate.overlaps(cells[other]) } &&
                                    (cell.top until cell.bottomExclusive).all { row ->
                                        val pixel = argb[row * width + column]
                                        val channelMaximum = max(
                                            pixel ushr 16 and 255,
                                            max(pixel ushr 8 and 255, pixel and 255),
                                        )
                                        channelMaximum < DARK_THRESHOLD
                                    }
                                if (allowed) {
                                    expandedBackground += cell.height
                                    cell = candidate
                                    cells[id] = candidate
                                    extended = true
                                    preferLeft = side > 0
                                    break
                                }
                                if (side < 0) leftAllowed = false else rightAllowed = false
                            }
                            if (!extended) return result(Reason.HORIZONTAL_CELL_UNAVAILABLE)
                        }
                    }
                }
                if (cells.indices.any { a -> (a + 1 until cells.size).any { b -> cells[a].overlaps(cells[b]) } }) {
                    return result(Reason.CELL_OVERLAP)
                }
                for (index in assignments.indices) {
                    val id = componentOf[index]
                    if (id >= 0) {
                        val group = groupOf[id]
                        if (group !in 0..2 || !cells[group].contains(index % width, index / width)) {
                            return result(Reason.CORE_COVERAGE_MISMATCH)
                        }
                        assignments[index] = group
                    }
                }
                val kinds = listOf(Kind.TEXT_ROW0, Kind.TEXT_ROW1, Kind.LARGE_COMPONENT)
                val groups = (0..2).map { id ->
                    Group(id, kinds[id], ink[id], cells[id], grouped[id].sumOf(Component::pixels))
                }
                val planned = result(Reason.PLANNED, groups)
                if (!planned.definedCoreCoverageExact) return result(Reason.CORE_COVERAGE_MISMATCH)
                return planned
            } finally {
                groupOf.fill(-1)
            }
        } finally {
            bright.fill(false)
            boundary.fill(false)
            componentOf.fill(-1)
            queue.fill(0)
        }
    }

    private fun union(bounds: List<Bounds>) = Bounds(
        bounds.minOf { it.left },
        bounds.minOf { it.top },
        bounds.maxOf { it.rightExclusive },
        bounds.maxOf { it.bottomExclusive },
    )

    /** Allocate the gap between disjoint core boxes; a context ring never crosses another cell. */
    private fun contextCells(ink: List<Bounds>, width: Int, height: Int): MutableList<Bounds>? {
        val cells = ink.map { bounds ->
            Bounds(
                max(1, bounds.left - CONTEXT_RING),
                max(1, bounds.top - CONTEXT_RING),
                min(width - 1, bounds.rightExclusive + CONTEXT_RING),
                min(height - 1, bounds.bottomExclusive + CONTEXT_RING),
            )
        }.toMutableList()
        for (a in ink.indices) {
            for (b in a + 1 until ink.size) {
                if (!cells[a].overlaps(cells[b])) continue
                val xGap = max(ink[a].left, ink[b].left) - min(ink[a].rightExclusive, ink[b].rightExclusive)
                val yGap = max(ink[a].top, ink[b].top) - min(ink[a].bottomExclusive, ink[b].bottomExclusive)
                if (xGap < 0 && yGap < 0) return null
                if (xGap >= yGap) {
                    val left = if (ink[a].left < ink[b].left) a else b
                    val right = if (left == a) b else a
                    val cut = (ink[left].rightExclusive + ink[right].left) / 2
                    cells[left] = cells[left].copy(rightExclusive = min(cells[left].rightExclusive, cut))
                    cells[right] = cells[right].copy(left = max(cells[right].left, cut))
                } else {
                    val top = if (ink[a].top < ink[b].top) a else b
                    val bottom = if (top == a) b else a
                    val cut = (ink[top].bottomExclusive + ink[bottom].top) / 2
                    cells[top] = cells[top].copy(bottomExclusive = min(cells[top].bottomExclusive, cut))
                    cells[bottom] = cells[bottom].copy(top = max(cells[bottom].top, cut))
                }
            }
        }
        if (cells.indices.any {
                !cells[it].contains(ink[it]) || cells[it].width <= 0 || cells[it].height <= 0
            }
        ) {
            return null
        }
        return cells
    }
}
