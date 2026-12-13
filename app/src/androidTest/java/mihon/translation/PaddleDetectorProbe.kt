package mihon.translation

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.InternalEngineApi
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Test-only detector. Custom resize is not an official complete DB pipeline. */
@OptIn(InternalEngineApi::class)
internal class PaddleDetectorProbe(modelFile: File) : AutoCloseable {
    data class Statistics(
        val detectStarted: Int,
        val detectCompleted: Int,
        val sessionRunStarted: Int,
        val sessionRunCompleted: Int,
        val sessionCloseAttempts: Int,
        val sessionCloseCompleted: Int,
        val closingRequested: Boolean,
        val closed: Boolean,
    )
    class Observation(
        /** Owned by this observation; caller must close/clear it, including failure/cancellation paths. */
        val probabilities: FloatArray,
        val outputShape: List<Long>,
        val inputWidth: Int,
        val inputHeight: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val sourceDensity: Int,
        val declaredInputShape: List<Long>,
        val declaredOutputShape: List<Long>,
        val inputChwSha256: String,
        val runOrdinal: Int,
        val runElapsedNanos: Long,
        val statisticsAfterRun: Statistics,
    ) : AutoCloseable {
        val preprocessing = "White RGB before explicit pixel-rect bilinear resize; " +
            "custom max1184/ceil32/no letterbox; " +
            "BGR planar (value/255 - mean[.485,.456,.406])/std[.229,.224,.225]"
        val sourcePixelsAndMetadataPreserved = true
        val actualExecutionPlacementMeasured = false
        var cleared = false
            private set
        override fun close() {
            probabilities.fill(0f)
            cleared = true
        }
    }

    private val lock = ReentrantLock(true)
    private val environment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private var inputName = ""
    private var declaredInput = emptyList<Long>()
    private var declaredOutput = emptyList<Long>()
    private var session: OrtSession? = createSession(modelFile)
    private var detectStarted = 0
    private var detectCompleted = 0
    private var runsStarted = 0
    private var runsCompleted = 0
    private var closesStarted = 0
    private var closesCompleted = 0

    @Volatile private var closing = false

    @Volatile private var closed = false

    fun statistics(): Statistics = lock.withLock {
        Statistics(
            detectStarted,
            detectCompleted,
            runsStarted,
            runsCompleted,
            closesStarted,
            closesCompleted,
            closing,
            closed,
        )
    }
    private fun requireOpen() = check(!closing && !closed) { "DETECTOR_CLOSED_OR_CLOSING" }

    /** One Session.run per call. No warm-up, recognizer, persistence, source selection or fallback. */
    fun detect(source: Bitmap): Observation {
        requireOpen()
        return lock.withLock {
            requireOpen()
            detectStarted++
            require(!source.isRecycled && source.config == Bitmap.Config.ARGB_8888)
            require(
                source.width in 1..4096 && source.height in 1..4096 &&
                    source.width.toLong() * source.height <= 262144,
            ) { "BOUNDED_SOFTWARE_CROP_REQUIRED" }
            val metadata = listOf(
                source.width,
                source.height,
                source.density,
                source.hasAlpha(),
                source.isPremultiplied,
                source.config,
                source.colorSpace?.name,
                source.colorSpace?.id,
            )
            val original = IntArray(source.width * source.height)
            val after = IntArray(original.size)
            var resized: Bitmap? = null
            var pixels: IntArray? = null
            var chw: FloatArray? = null
            var ownedMask: FloatArray? = null
            var transferred = false
            try {
                source.getPixels(original, 0, source.width, 0, 0, source.width, source.height)
                val ratio = min(1.0, 1184.0 / max(source.width, source.height))
                val width = (ceil(source.width * ratio / 32.0) * 32).toInt()
                val height = (ceil(source.height * ratio / 32.0) * 32).toInt()
                require(width in 32..1184 && height in 32..1184)
                require(
                    declaredInput[2] in listOf(-1L, height.toLong()) &&
                        declaredInput[3] in listOf(-1L, width.toLong()),
                ) { "STATIC_DETECTOR_SHAPE_MISMATCH" }
                val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { resized = it }
                target.density = source.density
                AnalysisRgb.acquire(source).use { analysis ->
                    check(analysis.bitmap.density == source.density)
                    Canvas(target).drawBitmap(
                        analysis.bitmap,
                        Rect(0, 0, source.width, source.height),
                        Rect(0, 0, width, height),
                        Paint(Paint.FILTER_BITMAP_FLAG),
                    )
                }
                target.setHasAlpha(false)
                check(target.density == source.density)
                val area = width * height
                val colors = IntArray(area).also { pixels = it }
                target.getPixels(colors, 0, width, 0, 0, width, height)
                val values = FloatArray(area * 3).also { chw = it }
                val mean = floatArrayOf(.485f, .456f, .406f)
                val std = floatArrayOf(.229f, .224f, .225f)
                for (channel in 0..2) {
                    for (index in colors.indices) {
                        check(colors[index] ushr 24 == 255)
                        values[channel * area + index] = (
                            (colors[index] ushr (channel * 8) and 255) / 255f -
                                mean[channel]
                            ) / std[channel]
                    }
                }
                val inputHash = floatHash(values)
                var shape = emptyList<Long>()
                val started = System.nanoTime()
                var ordinal = 0
                OnnxTensor.createTensor(
                    environment,
                    FloatBuffer.wrap(values),
                    longArrayOf(1, 3, height.toLong(), width.toLong()),
                ).use { tensor ->
                    runsStarted++
                    ordinal = runsStarted
                    checkNotNull(session).run(mapOf(inputName to tensor)).use { result ->
                        runsCompleted++
                        val output = result[0] as? OnnxTensor ?: error("DETECTOR_TENSOR_OUTPUT_REQUIRED")
                        val info = output.info as? TensorInfo ?: error("DETECTOR_TENSOR_INFO_REQUIRED")
                        shape = info.shape.toList()
                        require(
                            info.type == OnnxJavaType.FLOAT && shape.size == 4 && shape[0] == 1L &&
                                shape[1] == 1L && shape[2] in 1L..1184L && shape[3] in 1L..1184L,
                        )
                        val buffer = output.floatBuffer.duplicate()
                        val mask = FloatArray((shape[2] * shape[3]).toInt()).also { ownedMask = it }
                        require(buffer.remaining() == mask.size)
                        buffer.get(mask)
                        require(mask.all { it.isFinite() && it in 0f..1f }) { "FINITE_PROBABILITY_MASK_REQUIRED" }
                    }
                }
                val elapsed = System.nanoTime() - started
                val mask = checkNotNull(ownedMask)
                source.getPixels(after, 0, source.width, 0, 0, source.width, source.height)
                check(original.contentEquals(after)) { "BORROWED_SOURCE_PIXELS_CHANGED" }
                check(
                    metadata == listOf(
                        source.width,
                        source.height,
                        source.density,
                        source.hasAlpha(),
                        source.isPremultiplied,
                        source.config,
                        source.colorSpace?.name,
                        source.colorSpace?.id,
                    ),
                )
                detectCompleted++
                Observation(
                    mask, shape, width, height, source.width, source.height, source.density,
                    declaredInput.toList(), declaredOutput.toList(), inputHash, ordinal, elapsed,
                    statistics(),
                ).also { transferred = true }
            } finally {
                if (!transferred) ownedMask?.fill(0f)
                original.fill(0)
                after.fill(0)
                pixels?.fill(0)
                chw?.fill(0f)
                resized?.recycle()
            }
        }
    }

    private fun createSession(file: File): OrtSession {
        require(file.canonicalFile == file.absoluteFile && file.isFile && file.canRead() && file.length() == 9880512L)
        val digest = MessageDigest.getInstance("SHA-256")
        val scratch = ByteArray(8192)
        try {
            file.inputStream().use { stream ->
                while (true) {
                    val count = stream.read(scratch)
                    if (count < 0) break
                    check(count > 0)
                    digest.update(scratch, 0, count)
                }
            }
        } finally {
            scratch.fill(0)
        }
        require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == MODEL_SHA)
        val created = OrtSession.SessionOptions().use {
            it.setIntraOpNumThreads(1)
            it.setInterOpNumThreads(1)
            it.addCPU(true)
            environment.createSession(file.absolutePath, it)
        }
        try {
            require(created.inputNames.size == 1 && created.outputNames.size == 1)
            inputName = created.inputNames.single()
            val input = created.inputInfo.getValue(inputName).info as? TensorInfo ?: error("FLOAT_INPUT_REQUIRED")
            val output = created.outputInfo.getValue(created.outputNames.single()).info as? TensorInfo
                ?: error("FLOAT_OUTPUT_REQUIRED")
            require(input.type == OnnxJavaType.FLOAT && output.type == OnnxJavaType.FLOAT)
            declaredInput = input.shape.toList()
            declaredOutput = output.shape.toList()
            require(declaredInput.size == 4 && declaredInput[0] in listOf(-1L, 1L) && declaredInput[1] == 3L)
            require(
                declaredOutput.size == 4 && declaredOutput[0] in listOf(-1L, 1L) &&
                    declaredOutput[1] in listOf(-1L, 1L),
            )
            return created
        } catch (failure: Throwable) {
            try {
                created.close()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    override fun close() {
        closing = true
        lock.withLock {
            if (closed) return
            val owned = session
            session = null
            try {
                if (owned != null) {
                    closesStarted++
                    owned.close()
                    closesCompleted++
                }
            } finally {
                closed = true
            }
        }
    }

    companion object {
        const val MODEL_SHA = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e"
        private fun floatHash(values: FloatArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val scratch = ByteArray(4096)
            try {
                var used = 0
                for (value in values) {
                    for (byte in 0..3) scratch[used++] = (value.toRawBits() ushr (byte * 8)).toByte()
                    if (used == scratch.size) {
                        digest.update(scratch)
                        used = 0
                    }
                }
                if (used > 0) digest.update(scratch, 0, used)
                return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            } finally {
                scratch.fill(0)
            }
        }
    }
}
