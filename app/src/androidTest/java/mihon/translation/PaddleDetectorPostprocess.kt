package mihon.translation

import kotlin.math.max
import kotlin.math.min

/** Custom axis-aligned DB-like approximation, not Paddle's official contour/unclip postprocessor. */
internal object PaddleDetectorPostprocess {
    const val MAX_MAP_DIMENSION = 1184
    const val MAX_MAP_PIXELS = MAX_MAP_DIMENSION * MAX_MAP_DIMENSION
    const val MAX_SOURCE_DIMENSION = 4096
    const val MAX_CANDIDATES = 1000

    data class Bounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val width: Int get() = x1 - x0
        val height: Int get() = y1 - y0
    }

    data class Candidate(
        val localIndex: Int,
        val score: Float,
        val supportPixels: Int,
        val rawMapBounds: Bounds,
        val expandedMapBounds: Bounds,
        val sourceCore: Bounds,
        val sourceExpanded: Bounds,
    )

    data class Result(
        val candidates: List<Candidate>,
        val componentCount: Int,
        val thresholdSupportPixels: Int,
        val rejectedSmallComponents: Int,
        val rejectedLowConfidenceComponents: Int,
    )

    /** Borrows a finite probability map; work buffers are owned and cleared before return or failure. */
    fun process(
        probabilities: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Result {
        require(mapWidth in 1..MAX_MAP_DIMENSION && mapHeight in 1..MAX_MAP_DIMENSION)
        val pixels = mapWidth.toLong() * mapHeight
        require(pixels <= MAX_MAP_PIXELS && pixels == probabilities.size.toLong())
        require(sourceWidth in 1..MAX_SOURCE_DIMENSION && sourceHeight in 1..MAX_SOURCE_DIMENSION)
        var support = 0
        for (value in probabilities) {
            require(value.isFinite() && value in 0f..1f) { "FINITE_UNIT_PROBABILITY_MAP_REQUIRED" }
            if (value >= 0.2f) support++
        }
        val visited = BooleanArray(pixels.toInt())
        var ownedQueue: IntArray? = null
        try {
            val queue = IntArray(pixels.toInt()).also { ownedQueue = it }
            val candidates = ArrayList<Candidate>()
            var components = 0
            var rejectedSmall = 0
            var rejectedConfidence = 0
            for (start in probabilities.indices) {
                if (visited[start] || probabilities[start] < 0.2f) continue
                components++
                var head = 0
                var tail = 1
                queue[0] = start
                visited[start] = true
                var x0 = start % mapWidth
                var x1 = x0 + 1
                var y0 = start / mapWidth
                var y1 = y0 + 1
                var scoreSum = 0.0
                while (head < tail) {
                    val pixel = queue[head++]
                    val x = pixel % mapWidth
                    val y = pixel / mapWidth
                    x0 = min(x0, x)
                    x1 = max(x1, x + 1)
                    y0 = min(y0, y)
                    y1 = max(y1, y + 1)
                    scoreSum += probabilities[pixel]
                    for (ny in max(0, y - 1)..min(mapHeight - 1, y + 1)) {
                        for (nx in max(0, x - 1)..min(mapWidth - 1, x + 1)) {
                            val neighbor = ny * mapWidth + nx
                            if (!visited[neighbor] && probabilities[neighbor] >= 0.2f) {
                                visited[neighbor] = true
                                queue[tail++] = neighbor
                            }
                        }
                    }
                }
                val core = Bounds(x0, y0, x1, y1)
                val score = (scoreSum / tail).toFloat()
                if (core.width < 3 || core.height < 3 || tail < 6) {
                    rejectedSmall++
                    continue
                }
                if (score < 0.45f) {
                    rejectedConfidence++
                    continue
                }
                check(candidates.size < MAX_CANDIDATES) { "TOO_MANY_ACCEPTED_DETECTOR_COMPONENTS" }
                // Preserve the prototype's Double score accumulation and Float padding arithmetic.
                val padding = max(
                    2,
                    (core.width.toFloat() * core.height * 1.4f / (2 * (core.width + core.height))).toInt(),
                )
                val expanded = Bounds(
                    max(0, x0 - padding),
                    max(0, y0 - padding),
                    min(mapWidth, x1 + padding),
                    min(mapHeight, y1 + padding),
                )
                candidates += Candidate(
                    candidates.size,
                    score,
                    tail,
                    core,
                    expanded,
                    restore(core, mapWidth, mapHeight, sourceWidth, sourceHeight),
                    restore(expanded, mapWidth, mapHeight, sourceWidth, sourceHeight),
                )
            }
            return Result(candidates.toList(), components, support, rejectedSmall, rejectedConfidence)
        } finally {
            visited.fill(false)
            ownedQueue?.fill(0)
        }
    }

    private fun restore(box: Bounds, mapW: Int, mapH: Int, sourceW: Int, sourceH: Int): Bounds = Bounds(
        (box.x0.toLong() * sourceW / mapW).toInt(),
        (box.y0.toLong() * sourceH / mapH).toInt(),
        ((box.x1.toLong() * sourceW + mapW - 1) / mapW).toInt(),
        ((box.y1.toLong() * sourceH + mapH - 1) / mapH).toInt(),
    )
}
