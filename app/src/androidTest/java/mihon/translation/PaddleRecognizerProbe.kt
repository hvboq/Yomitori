package mihon.translation

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil

/**
 * Test-only recognition of an already cropped, opaque white-analysis tile.
 *
 * The controller verifies the local model bytes and decodes the hash-verified JSONL dictionary
 * before construction. This owner never installs models, detects boxes, performs HTTP, changes a
 * TextLine, or normalizes decoded text. It owns only its ORT session, not the shared environment.
 *
 * Calls are synchronous. The controller checks coroutine cancellation before and after each call
 * on its owned dispatcher; ORT execution is not advertised as interruptible. Close rejects new
 * calls and waits for the active call, including output consumption, before releasing the session.
 */
internal class PaddleRecognizerProbe(modelFile: File, dictionary: List<String>) : AutoCloseable {
    internal data class Observation(
        val rawText: String,
        val score: Float,
        val inputWidth: Int,
        val inputHeight: Int,
        val chwSha256: String,
        val outputShape: List<Long>,
        val decodedTokenCount: Int,
        val probabilityMin: Float,
        val probabilityMax: Float,
        val runOrdinal: Int,
        /** Session.run, validation, CTC consumption and result close; not native kernel time. */
        val runElapsedNanos: Long,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val sourceDensity: Int,
        val declaredInputShape: List<Long>,
        val declaredOutputShape: List<Long>,
        val inputDtype: String = "FLOAT",
        val outputDtype: String = "FLOAT",
        val requestedIntraThreads: Int = 1,
        val requestedInterThreads: Int = 1,
        val requestedProvider: String = "CPU",
        val requestedOptionsProveActualExecutionPlacement: Boolean = false,
    )

    internal data class Statistics(
        val warmUpCalls: Int,
        val recognizeCalls: Int,
        /** Boundaries of actual OrtSession.run calls, not ORT's internal operator count. */
        val sessionRunStarted: Int,
        val sessionRunCompleted: Int,
        val sessionCloseAttempts: Int,
        val sessionCloseCompleted: Int,
        val closingRequested: Boolean,
        val closed: Boolean,
    )

    private data class Decoded(
        val text: String,
        val score: Float,
        val tokens: Int,
        val minimum: Float,
        val maximum: Float,
    )

    private val lock = ReentrantLock(true)
    private val dictionary = dictionary.toList().also {
        require(it.size == DICTIONARY_ENTRIES) { "EXPECTED_PADDLE_DICTIONARY_ENTRIES_REQUIRED" }
    }
    private val environment = OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private var inputName = ""
    private var declaredInputShape = emptyList<Long>()
    private var declaredOutputShape = emptyList<Long>()
    private var session: OrtSession? = createSession(modelFile)
    private var warmUpCalls = 0
    private var recognizeCalls = 0
    private var sessionRunStarted = 0
    private var sessionRunCompleted = 0
    private var sessionCloseAttempts = 0
    private var sessionCloseCompleted = 0

    @Volatile
    private var closingRequested = false

    @Volatile
    private var closedState = false

    val closed: Boolean get() = closedState

    fun statistics(): Statistics = lock.withLock {
        Statistics(
            warmUpCalls,
            recognizeCalls,
            sessionRunStarted,
            sessionRunCompleted,
            sessionCloseAttempts,
            sessionCloseCompleted,
            closingRequested,
            closedState,
        )
    }

    /** Every call performs exactly one real Session.run; no warm-up result is cached. */
    fun warmUp(): Observation {
        checkOpen()
        return lock.withLock {
            checkOpen()
            warmUpCalls++
            val tile = Bitmap.createBitmap(160, INPUT_HEIGHT, Bitmap.Config.ARGB_8888)
            try {
                tile.eraseColor(Color.WHITE)
                tile.setHasAlpha(false)
                recognizeLocked(tile)
            } finally {
                tile.recycle()
            }
        }
    }

    fun recognize(tile: Bitmap): Observation {
        checkOpen()
        return lock.withLock {
            checkOpen()
            recognizeCalls++
            recognizeLocked(tile)
        }
    }

    private fun checkOpen() {
        check(!closingRequested && !closedState) { "PADDLE_PROBE_CLOSED_OR_CLOSING" }
    }

    private fun createSession(modelFile: File): OrtSession {
        require(modelFile.isFile && modelFile.canRead() && modelFile.length() in 1..MAX_MODEL_BYTES) {
            "VERIFIED_LOCAL_RECOGNIZER_FILE_REQUIRED"
        }
        val created = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            options.addCPU(true)
            environment.createSession(modelFile.absolutePath, options)
        }
        try {
            require(created.inputNames.size == 1 && created.outputNames.size == 1) {
                "ONE_RECOGNIZER_INPUT_AND_OUTPUT_REQUIRED"
            }
            inputName = created.inputNames.single()
            val input = created.inputInfo.getValue(inputName).info as? TensorInfo
                ?: error("RECOGNIZER_FLOAT_TENSOR_INPUT_REQUIRED")
            val output = created.outputInfo.getValue(created.outputNames.single()).info as? TensorInfo
                ?: error("RECOGNIZER_FLOAT_TENSOR_OUTPUT_REQUIRED")
            require(input.type == OnnxJavaType.FLOAT && output.type == OnnxJavaType.FLOAT) {
                "RECOGNIZER_FLOAT32_INPUT_AND_OUTPUT_REQUIRED"
            }
            val inputShape = input.shape
            val outputShape = output.shape
            require(
                inputShape.size == 4 && inputShape[0] in listOf(-1L, 1L) && inputShape[1] == 3L &&
                    inputShape[2] in listOf(-1L, INPUT_HEIGHT.toLong()) &&
                    (inputShape[3] == -1L || inputShape[3] in MIN_WIDTH.toLong()..MAX_WIDTH.toLong()),
            ) {
                "RECOGNIZER_NCHW_1_3_48_W_INPUT_REQUIRED"
            }
            require(
                outputShape.size == 3 && outputShape[0] in listOf(-1L, 1L) &&
                    (outputShape[1] == -1L || outputShape[1] in 1L..MAX_TIME_STEPS.toLong()) &&
                    outputShape[2] in listOf(-1L, CLASSES.toLong()),
            ) {
                "RECOGNIZER_1_T_DICTIONARY_PLUS_BLANK_OUTPUT_REQUIRED"
            }
            declaredInputShape = inputShape.toList()
            declaredOutputShape = outputShape.toList()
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

    private fun recognizeLocked(tile: Bitmap): Observation {
        val currentSession = checkNotNull(session) { "PADDLE_PROBE_SESSION_CLOSED" }
        require(!tile.isRecycled && tile.config == Bitmap.Config.ARGB_8888 && !tile.hasAlpha()) {
            "PRECOMPOSITED_OPAQUE_SOFTWARE_ARGB_TILE_REQUIRED"
        }
        require(tile.width.toLong() * tile.height in 1..MAX_SOURCE_PIXELS) { "SOURCE_TILE_PIXEL_BOUND" }
        val sourceWidth = tile.width
        val sourceHeight = tile.height
        val sourceDensity = tile.density
        val width = ceil(sourceWidth * INPUT_HEIGHT.toDouble() / sourceHeight).toInt().coerceIn(MIN_WIDTH, MAX_WIDTH)
        require(declaredInputShape[3] == -1L || declaredInputShape[3] == width.toLong()) {
            "STATIC_RECOGNIZER_WIDTH_DOES_NOT_MATCH_TILE"
        }
        val resized = Bitmap.createScaledBitmap(tile, width, INPUT_HEIGHT, true)
        var pixels: IntArray? = null
        var values: FloatArray? = null
        try {
            if (resized !== tile) resized.density = sourceDensity
            check(resized.density == sourceDensity) { "RESIZE_DENSITY_MUST_PRESERVE_SOURCE_METADATA" }
            val area = width * INPUT_HEIGHT
            val colors = IntArray(area).also { pixels = it }
            resized.getPixels(colors, 0, width, 0, 0, width, INPUT_HEIGHT)
            val chw = FloatArray(area * 3).also { values = it }
            // Match the prototype recognizer: planar B, G, R with no trailing tensor margin.
            repeat(3) { channel ->
                colors.forEachIndexed { index, color ->
                    require(color ushr 24 == 255) { "OPAQUE_RESIZED_ANALYSIS_PIXELS_REQUIRED" }
                    chw[channel * area + index] = ((color ushr (channel * 8)) and 255) / 127.5f - 1f
                }
            }
            val hash = floatLeSha256(chw)
            var shape: List<Long> = emptyList()
            var decoded: Decoded? = null
            var elapsed = 0L
            var ordinal = 0
            OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(chw),
                longArrayOf(1L, 3L, INPUT_HEIGHT.toLong(), width.toLong()),
            ).use { tensor ->
                val started = System.nanoTime()
                sessionRunStarted++
                ordinal = sessionRunStarted
                val result = currentSession.run(mapOf(inputName to tensor))
                sessionRunCompleted++
                result.use {
                    val output = it[0] as? OnnxTensor ?: error("RECOGNIZER_TENSOR_OUTPUT_REQUIRED")
                    val info = output.info as? TensorInfo ?: error("RECOGNIZER_TENSOR_INFO_REQUIRED")
                    require(info.type == OnnxJavaType.FLOAT) { "RECOGNIZER_FLOAT32_OUTPUT_REQUIRED" }
                    val actual = info.shape
                    require(
                        actual.size == 3 && actual[0] == 1L && actual[1] in 1L..MAX_TIME_STEPS.toLong() &&
                            actual[2] == CLASSES.toLong(),
                    ) { "BOUNDED_RECOGNIZER_1_T_CLASSES_OUTPUT_REQUIRED" }
                    require(actual[1] * actual[2] <= MAX_OUTPUT_ELEMENTS) { "RECOGNIZER_OUTPUT_ELEMENT_BOUND" }
                    shape = actual.toList()
                    decoded = decodeProbabilities(output.floatBuffer, actual[1].toInt(), CLASSES, dictionary)
                }
                elapsed = System.nanoTime() - started
            }
            val text = checkNotNull(decoded)
            return Observation(
                text.text, text.score, width, INPUT_HEIGHT, hash, shape, text.tokens, text.minimum, text.maximum,
                ordinal, elapsed, sourceWidth, sourceHeight, sourceDensity,
                declaredInputShape.toList(), declaredOutputShape.toList(),
            )
        } finally {
            values?.fill(0f)
            pixels?.fill(0)
            if (resized !== tile) resized.recycle()
        }
    }

    override fun close() {
        closingRequested = true
        lock.withLock {
            if (closedState) return
            val owned = session
            session = null
            try {
                if (owned != null) {
                    sessionCloseAttempts++
                    owned.close()
                    sessionCloseCompleted++
                }
            } finally {
                closedState = true
            }
        }
    }

    companion object {
        const val DICTIONARY_ENTRIES = 18709
        const val CLASSES = DICTIONARY_ENTRIES + 1
        const val INPUT_HEIGHT = 48
        const val MIN_WIDTH = 16
        const val MAX_WIDTH = 1184
        const val MAX_TIME_STEPS = 512
        const val MAX_OUTPUT_ELEMENTS = 10_000_000L
        private const val MAX_SOURCE_PIXELS = 4_194_304L
        private const val MAX_MODEL_BYTES = 128L * 1024 * 1024
        private const val MAX_RAW_UTF16 = 65536

        private fun floatLeSha256(values: FloatArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(4096)
            try {
                var used = 0
                for (value in values) {
                    val bits = value.toRawBits()
                    repeat(4) { byte -> bytes[used++] = (bits ushr (byte * 8)).toByte() }
                    if (used == bytes.size) {
                        digest.update(bytes, 0, used)
                        used = 0
                    }
                }
                if (used > 0) digest.update(bytes, 0, used)
                return digest.digest().joinToString("") { "%02x".format(it) }
            } finally {
                bytes.fill(0)
            }
        }

        /** Probability-space greedy CTC only: blank 0, repeat collapse, no trim or Unicode rewrite. */
        private fun decodeProbabilities(
            source: FloatBuffer,
            timeSteps: Int,
            classes: Int,
            dictionary: List<String>,
        ): Decoded {
            require(timeSteps in 1..MAX_TIME_STEPS && classes == dictionary.size + 1 && classes > 1) {
                "BOUNDED_CTC_DIMENSIONS_REQUIRED"
            }
            val elements = timeSteps.toLong() * classes
            require(elements <= MAX_OUTPUT_ELEMENTS && source.remaining().toLong() == elements) {
                "EXACT_BOUNDED_CTC_FLOAT_COUNT_REQUIRED"
            }
            val values = source.duplicate()
            val text = StringBuilder()
            var previous = -1
            var score = 0.0
            var tokens = 0
            var minimum = Float.POSITIVE_INFINITY
            var maximum = Float.NEGATIVE_INFINITY
            repeat(timeSteps) {
                var winner = 0
                var probability = Float.NEGATIVE_INFINITY
                repeat(classes) { index ->
                    val value = values.get()
                    require(value.isFinite() && value in 0f..1f) {
                        "PROBABILITY_OUTPUT_REQUIRED_LOGITS_ARE_NOT_TRANSFORMED"
                    }
                    minimum = minOf(minimum, value)
                    maximum = maxOf(maximum, value)
                    if (value > probability) {
                        probability = value
                        winner = index
                    }
                }
                if (winner != 0 && winner != previous) {
                    val token = dictionary[winner - 1]
                    require(text.length.toLong() + token.length <= MAX_RAW_UTF16) { "RAW_CTC_TEXT_BOUND" }
                    text.append(token)
                    score += probability
                    tokens++
                }
                previous = winner
            }
            val mean = if (tokens == 0) 0f else (score / tokens).toFloat()
            check(mean.isFinite() && mean in 0f..1f)
            return Decoded(text.toString(), mean, tokens, minimum, maximum)
        }

        /** Pure decoder assertions; their count is not a native or JUnit execution count. */
        fun requireDecoderSelfCheck(): Int {
            val dictionary = listOf("A", " ")
            fun decode(ids: List<Int>): Decoded {
                val values = FloatArray(ids.size * 3)
                ids.forEachIndexed { index, id -> values[index * 3 + id] = 1f }
                return try {
                    decodeProbabilities(FloatBuffer.wrap(values), ids.size, 3, dictionary)
                } finally {
                    values.fill(0f)
                }
            }
            check(decode(listOf(0, 1, 1, 0, 1, 2, 2, 0)).text == "AA ")
            check(decode(listOf(2, 0, 1, 0, 2)).text == " A ")
            val blank = decode(listOf(0, 0))
            check(blank.text.isEmpty() && blank.score == 0f && blank.tokens == 0)
            val invalid = floatArrayOf(Float.NaN, 0f, 1f)
            val rejected = try {
                try {
                    decodeProbabilities(FloatBuffer.wrap(invalid), 1, 3, dictionary)
                    false
                } catch (_: IllegalArgumentException) {
                    true
                }
            } finally {
                invalid.fill(0f)
            }
            check(rejected)
            return 4
        }
    }
}
