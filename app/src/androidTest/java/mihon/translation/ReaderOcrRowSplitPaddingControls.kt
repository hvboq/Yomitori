package mihon.translation

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Hand-drawn, complete bitmap glyphs; no Android renderer, model or OCR claims. */
internal object ReaderOcrRowSplitPaddingControls {
    private const val BLACK = -0x1000000
    private const val WHITE = -0x1
    private val glyphs = mapOf(
        'T' to listOf("11111", "00100", "00100", "00100", "00100", "00100", "00100"),
        'E' to listOf("11111", "10000", "10000", "11110", "10000", "10000", "11111"),
        'S' to listOf("01111", "10000", "10000", "01110", "00001", "00001", "11110"),
        'L' to listOf("10000", "10000", "10000", "10000", "10000", "10000", "11111"),
        'O' to listOf("01110", "10001", "10001", "10001", "10001", "10001", "01110"),
        'P' to listOf("11110", "10001", "10001", "11110", "10000", "10000", "10000"),
        '2' to listOf("01110", "10001", "00001", "00010", "00100", "01000", "11111"),
    )

    private data class Raster(val width: Int, val height: Int) {
        val pixels = IntArray(width * height) { BLACK }
        val masks = List(3) { BooleanArray(width * height) }
        var glyphCount = 0

        fun glyph(character: Char, left: Int, top: Int, scale: Int, semantic: Int) {
            val rows = checkNotNull(glyphs[character])
            check(rows.size == 7 && rows.all { it.length == 5 && it.all { value -> value in "01" } })
            check(left >= 3 && top >= 3 && left + 5 * scale <= width - 3 && top + 7 * scale <= height - 3)
            for (y in rows.indices) {
                for (x in rows[y].indices) {
                    if (rows[y][x] == '0') continue
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            val index = (top + y * scale + dy) * width + left + x * scale + dx
                            check(masks.none { it[index] })
                            pixels[index] = WHITE
                            masks[semantic][index] = true
                        }
                    }
                }
            }
            glyphCount++
        }

        fun word(text: String, left: Int, top: Int, semantic: Int) {
            text.forEachIndexed { index, character -> glyph(character, left + index * 7, top, 1, semantic) }
        }

        fun write(directory: Path, name: String) {
            val buffer = ByteBuffer.allocate(pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            pixels.forEach { buffer.putInt(it) }
            Files.write(directory.resolve("$name.argb32le.private"), buffer.array(), StandardOpenOption.CREATE_NEW)
            buffer.array().fill(0)
            for (semantic in masks.indices) {
                val bytes = ByteArray(pixels.size) { if (masks[semantic][it]) 1 else 0 }
                try {
                    Files.write(directory.resolve("$name.mask$semantic.private"), bytes, StandardOpenOption.CREATE_NEW)
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private data class Padded(val name: String, val dx: Int, val dy: Int, val raster: Raster)

    private fun base() = Raster(160, 64).apply {
        word("TEST", 70, 16, 0)
        word("LOOP", 70, 38, 1)
        glyph('2', 12, 12, 5, 2)
        check(glyphCount == 9)
    }

    private fun pad(base: Raster, name: String, left: Int, top: Int, right: Int, bottom: Int): Padded {
        check(listOf(left, top, right, bottom).all { it >= 0 })
        val raster = Raster(base.width + left + right, base.height + top + bottom)
        for (y in 0 until base.height) {
            for (x in 0 until base.width) {
                val from = y * base.width + x
                val to = (y + top) * raster.width + x + left
                raster.pixels[to] = base.pixels[from]
                for (semantic in base.masks.indices) raster.masks[semantic][to] = base.masks[semantic][from]
            }
        }
        raster.glyphCount = base.glyphCount
        return Padded(name, left, top, raster)
    }

    private fun sourceMappingExact(base: Raster, padded: Padded): Boolean {
        val raster = padded.raster
        for (y in 0 until raster.height) {
            for (x in 0 until raster.width) {
                val inside = x in padded.dx until padded.dx + base.width && y in padded.dy until padded.dy + base.height
                val from = if (inside) (y - padded.dy) * base.width + x - padded.dx else -1
                val to = y * raster.width + x
                if (raster.pixels[to] != if (inside) base.pixels[from] else BLACK) return false
                for (semantic in base.masks.indices) {
                    if (raster.masks[semantic][to] != (inside && base.masks[semantic][from])) return false
                }
            }
        }
        return raster.glyphCount == base.glyphCount
    }

    private fun oracleExact(plan: ReaderOcrRowSplitPlanner.Plan, raster: Raster): Boolean {
        if (!plan.planned || !plan.definedCoreCoverageExact || plan.groups.size != 3) return false
        val kinds = listOf(
            ReaderOcrRowSplitPlanner.Kind.TEXT_ROW0,
            ReaderOcrRowSplitPlanner.Kind.TEXT_ROW1,
            ReaderOcrRowSplitPlanner.Kind.LARGE_COMPONENT,
        )
        val expected = raster.masks.sumOf { mask -> mask.count { it } }
        if (plan.definedCorePixels != expected || plan.assignedCorePixels != expected) return false
        for (i in raster.pixels.indices) {
            val semantic = raster.masks.indexOfFirst { it[i] }
            val owners = plan.groups.filter { it.cellBounds.contains(i % raster.width, i / raster.width) }
            if (semantic < 0) {
                if (plan.coreAssignment[i] != -1) return false
            } else {
                val group = plan.groups.singleOrNull { it.kind == kinds[semantic] } ?: return false
                if (plan.coreAssignment[i] != group.id || owners.size != 1 || owners.single().id != group.id) {
                    return false
                }
            }
        }
        return plan.groups.all { group ->
            val semantic = kinds.indexOf(group.kind)
            semantic >= 0 && group.corePixelCount == raster.masks[semantic].count { it }
        }
    }

    private fun normalized(bounds: ReaderOcrRowSplitPlanner.Bounds, dx: Int, dy: Int) = bounds.copy(
        left = bounds.left - dx,
        rightExclusive = bounds.rightExclusive - dx,
        top = bounds.top - dy,
        bottomExclusive = bounds.bottomExclusive - dy,
    )

    private fun groupsExact(
        base: ReaderOcrRowSplitPlanner.Plan,
        other: ReaderOcrRowSplitPlanner.Plan,
        padded: Padded,
    ): Boolean =
        base.groups == other.groups.map { group ->
            group.copy(
                inkBounds = normalized(group.inkBounds, padded.dx, padded.dy),
                cellBounds = normalized(group.cellBounds, padded.dx, padded.dy),
            )
        }

    private fun assignmentExact(
        base: ReaderOcrRowSplitPlanner.Plan,
        other: ReaderOcrRowSplitPlanner.Plan,
        padded: Padded,
    ): Boolean {
        if (other.coreAssignment.size != other.width * other.height) return false
        for (y in 0 until other.height) {
            for (x in 0 until other.width) {
                val inside = x in padded.dx until padded.dx + base.width && y in padded.dy until padded.dy + base.height
                val expected = if (inside) base.coreAssignment[(y - padded.dy) * base.width + x - padded.dx] else -1
                if (other.coreAssignment[y * other.width + x] != expected) return false
            }
        }
        return true
    }

    @JvmStatic
    fun main(args: Array<String>) {
        check(args.size == 1)
        val directory = Path.of(args.single())
        check(Files.isDirectory(directory) && Files.list(directory).use { it.count() == 0L })
        val raster = base()
        val padded = listOf(
            pad(raster, "horizontal", 24, 0, 24, 0),
            pad(raster, "even", 16, 16, 16, 16),
            pad(raster, "asymmetric", 31, 37, 43, 29),
            pad(raster, "vertical", 0, 40, 0, 40),
            pad(raster, "bottom", 20, 0, 20, 96),
        )
        raster.write(directory, "base")
        for (item in padded) {
            check(sourceMappingExact(raster, item))
            item.raster.write(directory, item.name)
        }
        var passed = 0
        val failures = ArrayList<String>()
        val observations = ArrayList<String>()
        for (variant in ReaderOcrRowSplitPlanner.Variant.entries) {
            val before = raster.pixels.copyOf()
            val original = ReaderOcrRowSplitPlanner.plan(raster.pixels, raster.width, raster.height, variant)
            var invariant = oracleExact(original, raster)
            try {
                for (item in padded) {
                    val snapshot = item.raster.pixels.copyOf()
                    val plan = ReaderOcrRowSplitPlanner.plan(
                        item.raster.pixels,
                        item.raster.width,
                        item.raster.height,
                        variant,
                    )
                    try {
                        val sameDecision = original.planned == plan.planned && original.reason == plan.reason
                        val sameGroups = groupsExact(original, plan, item)
                        val sameAssignments = assignmentExact(original, plan, item)
                        val independentOracle = oracleExact(plan, item.raster)
                        val samePixels = snapshot.contentEquals(item.raster.pixels) &&
                            before.contentEquals(raster.pixels)
                        val same = original.planned && sameDecision && sameGroups && sameAssignments &&
                            independentOracle && samePixels
                        invariant = invariant && same
                        observations += "{\"variant\":\"${variant.name}\",\"case\":\"${item.name}\"," +
                            "\"baseReason\":\"${original.reason.name}\",\"paddedReason\":\"${plan.reason.name}\"," +
                            "\"decisionExact\":$sameDecision,\"normalizedGroupsExact\":$sameGroups," +
                            "\"allAssignmentsExact\":$sameAssignments,\"independentOracleExact\":$independentOracle," +
                            "\"callerPixelsUnchanged\":$samePixels,\"paddingInvariant\":$same}"
                    } finally {
                        plan.clear()
                        check(plan.coreAssignment.all { it == -1 })
                        snapshot.fill(0)
                    }
                }
            } finally {
                original.clear()
                check(original.coreAssignment.all { it == -1 })
                check(before.contentEquals(raster.pixels))
                before.fill(0)
            }
            if (invariant) passed++ else failures += "${variant.name.lowercase()}_complete_glyph_padding_invariance"
        }
        println(
            "{\"scope\":\"independent_complete_bitmap_glyph_padding_invariance\",\"passed\":$passed," +
                "\"failed\":${failures.size},\"failures\":[${failures.joinToString(",") { "\"$it\"" }}]," +
                "\"generatedRasters\":6,\"glyphsPerRaster\":9,\"paddingComparisons\":10," +
                "\"sourcePixelAndSemanticMaskTranslationExact\":true,\"androidExecutions\":0," +
                "\"modelCalls\":0,\"ocrGroundTruthClaimed\":false," +
                "\"observations\":[${observations.joinToString(",")}]}",
        )
        check(failures.isEmpty()) { "COMPLETE_GLYPH_PADDING_INVARIANCE_REQUIRED" }
    }
}
