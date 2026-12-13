package mihon.translation

import kotlin.math.max
import kotlin.math.min

/** Pixel-only diagnostic candidate; observed support coverage is not an independent glyph oracle. */
internal object ReaderOcrRowComponentPlanner {
    const val MAX_WIDTH = 4096
    const val MAX_HEIGHT = 256
    const val MAX_PIXELS = 262144
    private const val MAX_COMPONENTS = 512

    enum class Kind { ROW, SIDE }
    enum class Polarity { LIGHT_ON_DARK, DARK_ON_LIGHT }
    enum class Reason {
        PLANNED,
        INVALID_DIMENSIONS,
        PIXEL_COUNT_MISMATCH,
        NON_OPAQUE_INPUT,
        AMBIGUOUS_BACKGROUND,
        TOO_MANY_COMPONENTS,
        UNSEEDED_SUPPORT,
        CLIPPED_COMPONENT,
        NO_SEPARATE_ROWS_AND_SIDE,
        AMBIGUOUS_PARTITION,
        SUPPORT_COVERAGE_MISMATCH,
    }

    data class Bounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val width: Int get() = x1 - x0
        val height: Int get() = y1 - y0
        fun contains(x: Int, y: Int): Boolean = x in x0 until x1 && y in y0 until y1
        fun overlaps(other: Bounds): Boolean = x0 < other.x1 && x1 > other.x0 && y0 < other.y1 && y1 > other.y0
    }

    data class Group(
        val id: Int,
        val kind: Kind,
        val inkBounds: Bounds,
        val cropBounds: Bounds,
        val strongPixels: Int,
        val supportPixels: Int,
    )

    class Plan internal constructor(
        val width: Int,
        val height: Int,
        val reason: Reason,
        val polarity: Polarity?,
        val groups: List<Group>,
        /** -1 background/frame, -2 unassigned observed support, otherwise group id. */
        val supportAssignment: IntArray,
        val observedSupportPixels: Int,
        val assignedSupportPixels: Int,
        val strongPixels: Int,
        val componentCount: Int,
        val borderBackgroundPixels: Int,
        val medianBodyHeight: Float,
    ) {
        val planned: Boolean get() = reason == Reason.PLANNED
        val observedCoverageExact: Boolean
            get() = planned && observedSupportPixels > 0 && observedSupportPixels == assignedSupportPixels &&
                groups.sumOf { it.supportPixels } == observedSupportPixels &&
                supportAssignment.count { it >= 0 } == observedSupportPixels

        fun clear() = supportAssignment.fill(-1)
    }

    private data class Component(val id: Int, val bounds: Bounds, val pixels: Int, val strong: Int)
    private data class Partition(val members: List<List<Component>>, val crops: List<Bounds>, val bodyHeight: Float)

    /** Borrows an already-white-composited opaque analysis raster; never mutates or retains it. */
    fun plan(argb: IntArray, width: Int, height: Int): Plan {
        var polarity: Polarity? = null
        var observed = 0
        var strongCount = 0
        var componentCount = 0
        var framePixels = 0
        var assignment = IntArray(0)
        fun result(reason: Reason, groups: List<Group> = emptyList(), bodyHeight: Float = 0f): Plan = Plan(
            width, height, reason, polarity, groups, assignment, observed,
            assignment.count { it >= 0 }, strongCount, componentCount, framePixels, bodyHeight,
        )
        if (width !in 8..MAX_WIDTH || height !in 8..MAX_HEIGHT || width.toLong() * height > MAX_PIXELS) {
            return result(Reason.INVALID_DIMENSIONS)
        }
        val count = width * height
        if (argb.size != count) return result(Reason.PIXEL_COUNT_MISMATCH)
        if (argb.any { it ushr 24 != 255 }) return result(Reason.NON_OPAQUE_INPUT)
        val luminance = ByteArray(count)
        val histogram = IntArray(256)
        val labels = IntArray(count) { -1 }
        val queue = IntArray(count)
        assignment = IntArray(count) { -1 }
        try {
            for (i in argb.indices) {
                val pixel = argb[i]
                val value = (
                    (pixel ushr 16 and 255) * 77 + (pixel ushr 8 and 255) * 150 +
                        (pixel and 255) * 29 + 128
                    ) ushr 8
                luminance[i] = value.toByte()
                histogram[value]++
            }
            fun percentile(numerator: Int): Int {
                val rank = max(1, count * numerator / 100)
                var total = 0
                for (i in histogram.indices) {
                    total += histogram[i]
                    if (total >= rank) return i
                }
                return 255
            }
            val low = percentile(1)
            val high = percentile(99)
            val contrast = high - low
            if (contrast < 128) return result(Reason.AMBIGUOUS_BACKGROUND)
            val band = max(2, contrast / 8)
            val dark = histogram.take(low + band + 1).sum()
            val light = histogram.drop(high - band).sum()
            if (max(dark, light) * 2 <= count || dark == light) return result(Reason.AMBIGUOUS_BACKGROUND)
            polarity = if (dark > light) Polarity.LIGHT_ON_DARK else Polarity.DARK_ON_LIGHT
            val background = if (polarity == Polarity.LIGHT_ON_DARK) low else high
            val supportThreshold = max(2, contrast / 32)
            val strongThreshold = contrast / 2
            fun distance(i: Int): Int {
                val value = luminance[i].toInt() and 255
                return if (polarity == Polarity.LIGHT_ON_DARK) value - background else background - value
            }
            for (i in 0 until count) {
                if (distance(i) > supportThreshold) {
                    labels[i] = -2
                    assignment[i] = -2
                }
            }
            val components = ArrayList<Component>()
            for (start in 0 until count) {
                if (labels[start] != -2) continue
                if (components.size == MAX_COMPONENTS) return result(Reason.TOO_MANY_COMPONENTS)
                val id = components.size
                var head = 0
                var tail = 1
                queue[0] = start
                labels[start] = id
                var x0 = width
                var y0 = height
                var x1 = 0
                var y1 = 0
                var strong = 0
                while (head < tail) {
                    val index = queue[head++]
                    val x = index % width
                    val y = index / width
                    x0 = min(x0, x)
                    y0 = min(y0, y)
                    x1 = max(x1, x + 1)
                    y1 = max(y1, y + 1)
                    if (distance(index) >= strongThreshold) strong++
                    for (ny in max(0, y - 1)..min(height - 1, y + 1)) {
                        for (nx in max(0, x - 1)..min(width - 1, x + 1)) {
                            val next = ny * width + nx
                            if (labels[next] != -2) continue
                            labels[next] = id
                            queue[tail++] = next
                        }
                    }
                }
                val bounds = Bounds(x0, y0, x1, y1)
                componentCount++
                if (strong == 0) return result(Reason.UNSEEDED_SUPPORT)
                val touchesFrame = x0 == 0 || y0 == 0 || x1 == width || y1 == height
                if (touchesFrame) {
                    // An enclosing shallow ring is background evidence; a one-sided glyph is clipped.
                    val ringDepth = max(2, height / 8)
                    val enclosingRing = x0 == 0 && y0 == 0 && x1 == width && y1 == height &&
                        (0 until tail).all {
                            val x = queue[it] % width
                            val y = queue[it] / width
                            min(min(x, width - 1 - x), min(y, height - 1 - y)) < ringDepth
                        } && (0 until width).count { labels[it] == id } * 4 >= width * 3 &&
                        (0 until width).count { labels[(height - 1) * width + it] == id } * 4 >= width * 3 &&
                        (0 until height).count { labels[it * width] == id } * 4 >= height * 3 &&
                        (0 until height).count { labels[it * width + width - 1] == id } * 4 >= height * 3
                    if (!enclosingRing) return result(Reason.CLIPPED_COMPONENT)
                    for (i in 0 until tail) assignment[queue[i]] = -1
                    framePixels += tail
                } else {
                    components += Component(id, bounds, tail, strong)
                    observed += tail
                    strongCount += strong
                }
                // A removed enclosing ring still owns a distinct label id.
                if (touchesFrame) components += Component(id, bounds, 0, 0)
            }
            val ink = components.filter { it.pixels > 0 }
            val columns = BooleanArray(width)
            for (i in 0 until count) if (assignment[i] == -2) columns[i % width] = true
            val partitions = ArrayList<Partition>()
            var x = 0
            while (x < width) {
                if (columns[x]) {
                    x++
                    continue
                }
                val from = x
                while (x < width && !columns[x]) x++
                if (from == 0 || x == width || x - from < 2) continue
                val cut = (from + x) / 2
                val left = ink.filter { it.bounds.x1 <= cut }
                val right = ink.filter { it.bounds.x0 >= cut }
                if (left.size + right.size != ink.size) continue
                for (sideLeft in listOf(true, false)) {
                    val side = if (sideLeft) left else right
                    val body = if (sideLeft) right else left
                    partition(body, side, cut, sideLeft, width, height)?.let(partitions::add)
                }
            }
            if (partitions.isEmpty()) return result(Reason.NO_SEPARATE_ROWS_AND_SIDE)
            if (partitions.size != 1) return result(Reason.AMBIGUOUS_PARTITION)
            val chosen = partitions.single()
            val groupOf = IntArray(components.size) { -1 }
            try {
                val groups = chosen.members.mapIndexed { id, members ->
                    members.forEach { groupOf[it.id] = id }
                    Group(
                        id,
                        if (id < 2) Kind.ROW else Kind.SIDE,
                        union(members.map { it.bounds }),
                        chosen.crops[id],
                        members.sumOf { it.strong },
                        members.sumOf { it.pixels },
                    )
                }
                for (i in assignment.indices) {
                    if (assignment[i] != -2) continue
                    val id = groupOf[labels[i]]
                    if (id < 0 || !groups[id].cropBounds.contains(i % width, i / width) ||
                        groups.count { it.cropBounds.contains(i % width, i / width) } != 1
                    ) {
                        return result(Reason.SUPPORT_COVERAGE_MISMATCH)
                    }
                    assignment[i] = id
                }
                return result(Reason.PLANNED, groups, chosen.bodyHeight)
            } finally {
                groupOf.fill(-1)
            }
        } finally {
            luminance.fill(0)
            histogram.fill(0)
            labels.fill(-1)
            queue.fill(0)
        }
    }

    private fun partition(
        body: List<Component>,
        side: List<Component>,
        cut: Int,
        sideLeft: Boolean,
        width: Int,
        height: Int,
    ): Partition? {
        if (body.size < 6 || side.isEmpty() || side.size > 3) return null
        val projection = BooleanArray(height)
        body.forEach { component -> for (y in component.bounds.y0 until component.bounds.y1) projection[y] = true }
        val bands = ArrayList<IntRange>()
        var y = 0
        val joinGap = max(1, height / 20)
        while (y < height) {
            if (!projection[y]) {
                y++
                continue
            }
            val start = y
            var end = y + 1
            while (y < height) {
                if (projection[y]) end = y + 1
                if (y - end >= joinGap) break
                y++
            }
            bands += start until end
        }
        if (bands.size != 2) return null
        val rows = bands.map { band -> body.filter { it.bounds.y0 >= band.first && it.bounds.y1 <= band.last + 1 } }
        if (rows.sumOf { it.size } != body.size || rows.any { it.size < 3 }) return null
        val rowBounds = rows.map { union(it.map(Component::bounds)) }
        val smallHeight = rowBounds.minOf { it.height }
        val largeHeight = rowBounds.maxOf { it.height }
        if (smallHeight < 3 || largeHeight * 2 > smallHeight * 3 ||
            rowBounds.any { it.width < it.height * 2 }
        ) {
            return null
        }
        if (rowBounds[1].y0 - rowBounds[0].y1 < 2) return null
        if (min(rowBounds[0].x1, rowBounds[1].x1) - max(rowBounds[0].x0, rowBounds[1].x0) <
            rowBounds.minOf { it.width } / 2
        ) {
            return null
        }
        for ((id, row) in rows.withIndex()) {
            val ordered = row.map(Component::bounds).sortedBy { it.x0 }
            var right = ordered.first().x1
            for (box in ordered.drop(1)) {
                if (box.x0 - right > rowBounds[id].height * 2) return null
                right = max(right, box.x1)
            }
        }
        val sideBounds = union(side.map(Component::bounds))
        if (sideBounds.height * 2 < largeHeight * 3 || sideBounds.width > sideBounds.height * 2 ||
            side.any { it.bounds.height * 2 < largeHeight * 3 || it.bounds.width * 10 >= it.bounds.height * 9 } ||
            rowBounds.any { sideBounds.y0 >= it.y1 || sideBounds.y1 <= it.y0 }
        ) {
            return null
        }
        val sideOrdered = side.sortedBy { it.bounds.x0 }
        if (sideOrdered.zipWithNext().any { (a, b) -> b.bounds.x0 - a.bounds.x1 > largeHeight }) return null
        val bodyHeight = (smallHeight + largeHeight) / 2f
        val padding = max(2, (largeHeight + 3) / 4)
        val rowCut = (rowBounds[0].y1 + rowBounds[1].y0) / 2
        val bodyX0 = if (sideLeft) cut else 0
        val bodyX1 = if (sideLeft) width else cut
        val limits = listOf(
            Bounds(bodyX0, 0, bodyX1, rowCut),
            Bounds(bodyX0, rowCut, bodyX1, height),
            Bounds(if (sideLeft) 0 else cut, 0, if (sideLeft) cut else width, height),
        )
        val boxes = rowBounds + sideBounds
        val crops = boxes.mapIndexed { id, box ->
            val limit = limits[id]
            var x0 = max(limit.x0, box.x0 - padding)
            var x1 = min(limit.x1, box.x1 + padding)
            val y0 = max(limit.y0, box.y0 - padding)
            val y1 = min(limit.y1, box.y1 + padding)
            // Keep a checked separator pixel on every side of observed support.
            if (x0 >= box.x0 || x1 <= box.x1 || y0 >= box.y0 || y1 <= box.y1) return null
            while (x1 - x0 <= y1 - y0) {
                if (x0 > limit.x0 && (x1 == limit.x1 || box.x0 - x0 <= x1 - box.x1)) {
                    x0--
                } else if (x1 < limit.x1) {
                    x1++
                } else {
                    return null
                }
            }
            Bounds(x0, y0, x1, y1)
        }
        if (crops.indices.any { a -> (a + 1 until crops.size).any { b -> crops[a].overlaps(crops[b]) } }) return null
        return Partition(rows + listOf(side), crops, bodyHeight)
    }

    private fun union(boxes: List<Bounds>): Bounds = Bounds(
        boxes.minOf { it.x0 },
        boxes.minOf { it.y0 },
        boxes.maxOf { it.x1 },
        boxes.maxOf { it.y1 },
    )
}
