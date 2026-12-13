package mihon.translation

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.NcnnLoadDiagnosticApi
import li.joye.yakuyomi.engine.NcnnNetOptions
import li.joye.yakuyomi.engine.RuntimeNetOptions
import li.joye.yakuyomi.engine.RuntimeNetState
import li.joye.yakuyomi.engine.observeRuntimeNet
import mihon.core.migration.Migrator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Actual JNI regression using only an owned, tiny identity Net. This does not validate Detector/Ocr
 * constructors, service lifetime locking, the report exporter, real models, or a translation server.
 * The test holds each handle exclusively and never passes an already released pointer to native.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(InternalEngineApi::class, NcnnLoadDiagnosticApi::class, EngineRuntimeDiagnosticsApi::class)
class RuntimeDiagnosticObservationTest {
    @Test(timeout = 90_000)
    fun existingNativeNetObservationPreservesOptionsOutputAndOwnership() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("runtimeDiagnosticObservation") == "true") {
            "Explicit runtime diagnostic observation opt-in required"
        }
        val id = args.getString("runtimeDiagnosticObservationRunId").orEmpty()
        check(UUID_REGEX.matches(id) && UUID.fromString(id).toString() == id) {
            "Canonical fresh run UUID required"
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "Actual ARM64 process required" }
        check(System.getProperty("os.arch") in setOf("aarch64", "arm64")) { "ARM64 runtime required" }
        Executors.newSingleThreadExecutor { task -> Thread(task, "runtime-net-observation") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    Migrator.await()
                    runObservation(context, id)
                }
            }
    }

    private fun runObservation(context: Context, id: String) {
        val cache = context.cacheDir.canonicalFile
        check(cache.isDirectory)
        val directory = File(cache, "runtime-net-observation-$id")
        check(!directory.exists() && directory.mkdir()) { "Never overwrite or reuse a diagnostic run" }
        requirePlain(directory, cache, directory = true)
        val report = JSONObject().put("schemaVersion", 1).put("runId", id)
            .put("scope", "OWNED_TINY_NET_OBSERVATION_ONLY").put("passed", false).put("finalized", false)
            .put("targetPackage", context.packageName).put("sdk", Build.VERSION.SDK_INT)
            .put("nativeBootstrapMayRunItsOwnForward", true)
            .put("explicitCallCountsAreNotGlobalNativeCounters", true)
        val cases = JSONArray().also { report.put("cases", it) }
        val expectedFiles = linkedMapOf<String, ByteArray>()
        var failure: Throwable? = null
        try {
            check(NcnnBackend.available) { "NCNN backend must be available after explicit opt-in" }
            val param =
                createFixture(directory, "identity.param", IDENTITY_PARAM.toByteArray(Charsets.UTF_8), expectedFiles)
            val bin = createFixture(directory, "identity.bin", byteArrayOf(), expectedFiles)
            for (extended in listOf(false, true)) {
                cases.put(observeOwnedNet(param, bin, extended))
            }
            check(cases.length() == 2)
        } catch (error: Throwable) {
            failure = error
        } finally {
            try {
                cleanupFixtures(directory, cache, expectedFiles)
                report.put("ownedFixtureFilesRemoved", true)
            } catch (error: Throwable) {
                report.put("ownedFixtureFilesRemoved", false)
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
            report.put("passed", failure == null).put("finalized", true)
            try {
                writeReport(directory, cache, report)
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        failure?.let { throw it }
        check(report.getBoolean("passed"))
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply {
                putString(
                    "stream",
                    "RUNTIME_NET_OBSERVATION=" + JSONObject().put("runId", id).put("passed", true)
                        .put(
                            "cases",
                            cases.length(),
                        ).put("reportSha256", sha(File(directory, "result.json").readBytes())),
                )
            },
        )
    }

    private fun observeOwnedNet(param: File, bin: File, extended: Boolean): JSONObject {
        var handle = 0L
        var completedExtracts = 0
        var completedObservations = 0
        val row = JSONObject().put("creation", if (extended) "EXTENDED_THREADS1_FP16_FALSE" else "ORDINARY_DEFAULTS")
        try {
            handle = if (extended) {
                NcnnBackend.createNetEx(param.path, bin.path, 1, false, false)
            } else {
                NcnnBackend.createNet(param.path, bin.path)
            }
            check(handle != 0L) { "Tiny identity Net failed to load" }
            val ownedHandle = handle
            val directBefore = NcnnBackend.readNetOptionsDiagnostic(handle)
            if (extended) {
                check(directBefore.numThreads == 1 && !directBefore.useFp16Packed && !directBefore.useFp16Storage)
                check(!directBefore.useFp16Arithmetic && !directBefore.useBf16Storage)
            }
            val before = identityForward(handle).also { completedExtracts++ }
            assertSameBits(INPUT, before)

            // Only this thread owns the handle; no forward or close can race either observation.
            val first = observeRuntimeNet(handle).also { completedObservations++ }
            check(first.state == RuntimeNetState.OPEN)
            check(first.options == directBefore.asExpectedRuntimeOptions()) {
                "Runtime observation differs from direct Net.opt reader"
            }
            val second = observeRuntimeNet(handle).also { completedObservations++ }
            check(second == first) { "Repeated observation changed the tiny Net snapshot" }
            check(handle == ownedHandle) { "Owned handle changed during observation" }
            val directAfter = NcnnBackend.readNetOptionsDiagnostic(handle)
            check(directAfter == directBefore) { "Observation changed actual Net.opt values" }
            val after = identityForward(handle).also { completedExtracts++ }
            assertSameBits(INPUT, after)
            assertSameBits(before, after)
            check(completedExtracts == 2 && completedObservations == 2)

            // Clear our ownership before release so even a release error cannot double free it.
            val releasing = handle
            handle = 0L
            NcnnBackend.releaseNet(releasing)
            val closed = observeRuntimeNet(handle)
            check(closed.state == RuntimeNetState.CLOSED && closed.options == null) {
                "Closed owner must have neither native options nor an exposed native handle"
            }
            return row.put("passed", true).put("actualOptionsMatchedDirectReader", true)
                .put("optionsUnchangedAfterObservation", true).put("identityForwardBitsUnchanged", true)
                .put("postObservationForwardSucceeded", true).put("closedOwnerHandleIsZero", handle == 0L)
                .put("closedState", closed.state.name).put("closedOptionsAbsent", closed.options == null)
                .put("explicitCompletedTinyExtractCalls", completedExtracts)
                .put("explicitCompletedOpenObservationCalls", completedObservations)
                .put("actualOptions", first.options!!.json())
                .put("inputFloatCount", INPUT.size).put("inputFloatBitsSha256", floatSha(INPUT))
                .put("beforeFloatBitsSha256", floatSha(before)).put("afterFloatBitsSha256", floatSha(after))
        } finally {
            if (handle != 0L) {
                val releasing = handle
                handle = 0L
                NcnnBackend.releaseNet(releasing)
            }
        }
    }

    private fun identityForward(handle: Long): FloatArray {
        val output = FloatArray(INPUT.size) { Float.NaN }
        val result = NcnnBackend.extract(handle, INPUT.copyOf(), 4, 3, 2, arrayOf("out0"), arrayOf(output))
        check(result == 0 && output.all { it.isFinite() }) { "Tiny native identity extraction failed" }
        return output
    }

    /** Independent expected projection of every field exposed by the existing direct reader. */
    private fun NcnnNetOptions.asExpectedRuntimeOptions() = RuntimeNetOptions(
        numThreads = numThreads,
        openmpBlocktime = openmpBlocktime,
        lightmode = lightmode,
        useWinogradConvolution = useWinogradConvolution,
        useWinograd23Convolution = useWinograd23Convolution,
        useWinograd43Convolution = useWinograd43Convolution,
        useWinograd63Convolution = useWinograd63Convolution,
        useSgemmConvolution = useSgemmConvolution,
        usePackingLayout = usePackingLayout,
        useFp16Packed = useFp16Packed,
        useFp16Storage = useFp16Storage,
        useFp16Arithmetic = useFp16Arithmetic,
        useBf16Storage = useBf16Storage,
        useBf16Packed = useBf16Packed,
        useInt8Inference = useInt8Inference,
        useInt8Packed = useInt8Packed,
        useInt8Storage = useInt8Storage,
        useInt8Arithmetic = useInt8Arithmetic,
        useLocalPoolAllocator = useLocalPoolAllocator,
        useMappedModelLoading = useMappedModelLoading,
        useA53A55OptimizedKernel = useA53A55OptimizedKernel,
        useVulkanCompute = useVulkanCompute,
    )

    private fun RuntimeNetOptions.json() = JSONObject().put("numThreads", numThreads)
        .put("openmpBlocktime", openmpBlocktime).put("lightmode", lightmode)
        .put("useWinogradConvolution", useWinogradConvolution).put("useWinograd23Convolution", useWinograd23Convolution)
        .put(
            "useWinograd43Convolution",
            useWinograd43Convolution,
        ).put("useWinograd63Convolution", useWinograd63Convolution)
        .put("useSgemmConvolution", useSgemmConvolution).put("usePackingLayout", usePackingLayout)
        .put("useFp16Packed", useFp16Packed).put("useFp16Storage", useFp16Storage)
        .put("useFp16Arithmetic", useFp16Arithmetic).put("useBf16Storage", useBf16Storage)
        .put("useBf16Packed", useBf16Packed).put("useInt8Inference", useInt8Inference)
        .put("useInt8Packed", useInt8Packed).put("useInt8Storage", useInt8Storage)
        .put("useInt8Arithmetic", useInt8Arithmetic).put("useLocalPoolAllocator", useLocalPoolAllocator)
        .put("useMappedModelLoading", useMappedModelLoading).put("useA53A55OptimizedKernel", useA53A55OptimizedKernel)
        .put("useVulkanCompute", useVulkanCompute)

    private fun createFixture(
        directory: File,
        name: String,
        bytes: ByteArray,
        expected: MutableMap<String, ByteArray>,
    ): File {
        check(name in FIXTURE_NAMES && bytes.size <= 4096)
        val file = File(directory, name)
        Files.write(file.toPath(), bytes, CREATE_NEW, WRITE)
        expected[name] = bytes.copyOf()
        requirePlain(file, directory, directory = false)
        check(file.readBytes().contentEquals(bytes)) { "Owned fixture creation mismatch" }
        return file
    }

    private fun cleanupFixtures(directory: File, cache: File, expected: Map<String, ByteArray>) {
        requirePlain(directory, cache, directory = true)
        val files = directory.listFiles() ?: error("Owned directory cannot be listed")
        check(files.map { it.name }.toSet() == expected.keys) { "Unexpected owned-directory entry; preserve it" }
        for ((name, bytes) in expected) {
            val file = File(directory, name)
            requirePlain(file, directory, directory = false)
            check(file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes)) {
                "Owned fixture changed; preserve it"
            }
            check(file.delete()) { "Owned fixture cleanup failed" }
        }
        check(directory.listFiles()?.isEmpty() == true)
    }

    private fun requirePlain(file: File, parent: File, directory: Boolean) {
        check(file.canonicalFile == file.absoluteFile && file.parentFile == parent.canonicalFile) {
            "Noncanonical owned path"
        }
        val status = Os.lstat(file.path)
        check(if (directory) OsConstants.S_ISDIR(status.st_mode) else OsConstants.S_ISREG(status.st_mode))
        if (!directory) check(status.st_nlink == 1L)
    }

    private fun writeReport(directory: File, cache: File, report: JSONObject) {
        requirePlain(directory, cache, directory = true)
        val file = File(directory, "result.json")
        check(!file.exists() && !File(directory, "result.json.bak").exists())
        val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
        check(bytes.size in 1..MAX_JSON_BYTES)
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
        requirePlain(file, directory, directory = false)
        check(file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes))
    }

    private fun assertSameBits(expected: FloatArray, actual: FloatArray) {
        check(
            expected.size == actual.size && expected.indices.all {
                expected[it].toRawBits() == actual[it].toRawBits()
            },
        ) {
            "Tiny identity output float bits differ"
        }
    }

    private fun floatSha(values: FloatArray) = sha(
        ByteBuffer.allocate(values.size * 4).apply { values.forEach { putInt(it.toRawBits()) } }.array(),
    )

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        val UUID_REGEX = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        const val MAX_JSON_BYTES = 64 * 1024
        val FIXTURE_NAMES = setOf("identity.param", "identity.bin")

        // Negative slope 1 makes ReLU an identity, including finite negative test inputs.
        const val IDENTITY_PARAM = "7767517\n2 2\nInput input 0 1 in0\nReLU identity 1 1 in0 out0 0=1.0\n"
        val INPUT = FloatArray(24) { (it - 11) / 4f }
    }
}
