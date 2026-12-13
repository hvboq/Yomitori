package mihon.translation

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.DetectorConfig
import li.joye.yakuyomi.engine.EngineTrace
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Explicit direct Detector check with existing weights; no page, OCR, inpaint or translation. */
@RunWith(AndroidJUnit4::class)
class DetectorTrainedWarmUpTest {
    @Test(timeout = 300_000)
    fun trainedDetectorWarmsOneBoundedCanvasWithoutChangingModels(): Unit = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("detectorTrainedWarmUp") == "true") {
            "TRAINED_DETECTOR_WARM_UP_EXPLICIT_OPT_IN_REQUIRED"
        }
        warmUpFailureAudit(
            METHOD,
            native = true,
            verify = { report ->
                check(report.getBoolean("existingModelPinsVerifiedBefore"))
                check(report.getBoolean("existingModelPinsVerifiedAfter"))
                check(report.getBoolean("modelDiskIdentityUnchanged"))
                check(report.getBoolean("constructorReturned"))
                check(report.getBoolean("warmUpReturned"))
                check(report.getBoolean("sameHandleAfterWarmUp"))
                check(report.getInt("componentWarmUpCalls") == 1)
                check(report.getInt("observedWarmUpBackendCalls") == 1)
                check(report.getBoolean("traceObserverRestored"))
                check(report.getBoolean("ownedNativeHandlesClosed"))
                check(!report.getBoolean("modelFilesWritten"))
                check(report.getInt("ownedTemporaryFilesCreated") == 0)
            },
        ) { context, report ->
            observeTrainedDetectorWarmUp(context, report)
        }
    }

    private suspend fun observeTrainedDetectorWarmUp(context: Context, report: JSONObject) {
        val started = SystemClock.elapsedRealtimeNanos()
        report.put("trainedDetectorModel", true).put("realNcnnComponent", true)
            .put("tinySyntheticModel", false).put("fullOcrModelOrQualityValidated", false)
            .put("actualPageTranslation", false).put("actualActivity", false)
            .put("ocrCalls", 0).put("aotCalls", 0).put("externalNetworkRequests", 0)
            .put("translationServerRequests", 0).put("imageDownloads", 0)
            .put("preferenceWrites", 0).put("modelFilesWritten", false)
            .put("ownedTemporaryFilesCreated", 0).put("databaseQueriesRequested", 0)
            .put("fixtureBitmapObjectsCreated", 0).put("nativeForwardTotalCounted", false)
            .put("jniInternalForwardCountMeasured", false).put("nativeAllocatorReleaseMeasured", false)
            .put("peakMemoryMeasured", false).put("loadedModelFileByteIdentityObserved", false)
            .put("existingModelPinsVerifiedBefore", false).put("existingModelPinsVerifiedAfter", false)
            .put("modelDiskIdentityUnchanged", false).put("constructorReturned", false)
            .put("warmUpReturned", false).put("componentWarmUpCalls", 0)
            .put("traceObserverRestored", false).put("ownedNativeHandlesClosed", false)
            .put("requestedPageInputSize", 1024)
            .put(
                "timingScope",
                "Public Detector constructor/warmUp/close wall time; not isolated JNI or cold-storage timing",
            )
            .put("modelFileHashReadsPrecedeLoad", true)

        val originalSink = EngineTrace.sink
        check(originalSink == null && !TraceLog.isEnabled)
        val observer = TrainedWarmUpTrace()
        var before: DiskModels? = null
        var detector: Detector? = null
        var loadAttempted = false
        var nativeCloseObserved = false
        var failure: Throwable? = null
        try {
            progress("BEFORE_MODEL_PINS", started)
            before = diskModels(context)
            report.put("existingModelPinsVerifiedBefore", true)
                .put(
                    "verifiedModelInputs",
                    JSONArray(
                        MODELS.map { pin ->
                            JSONObject().put("name", pin.name).put("bytes", pin.bytes).put("sha256", pin.sha256)
                        },
                    ),
                )

            progress("MODEL_PINS_VERIFIED", started)
            progress("BEFORE_LOAD", started)
            val loadStarted = SystemClock.elapsedRealtimeNanos()
            loadAttempted = true
            try {
                detector = Detector(
                    File(context.filesDir.canonicalFile, "models/${MODELS.first().name}").path,
                    DetectorConfig(dbnetInputSize = 1024),
                )
                report.put("constructorReturned", true)
            } finally {
                report.put("componentConstructorElapsedNanos", elapsedSince(loadStarted))
            }
            val owned = checkNotNull(detector)
            val initialHandle = handle(owned)
            check(initialHandle != 0L) { "TRAINED_DETECTOR_HANDLE_REQUIRED" }
            progress("LOADED", started)
            check(EngineTrace.sink === originalSink && !TraceLog.isEnabled)

            progress("BEFORE_WARM", started)
            var traceObserverOwned = false
            try {
                EngineTrace.sink = observer.sink
                val warmStarted = SystemClock.elapsedRealtimeNanos()
                report.put("componentWarmUpCalls", 1)
                try {
                    owned.warmUp()
                    report.put("warmUpReturned", true)
                } finally {
                    report.put("componentWarmUpElapsedNanos", elapsedSince(warmStarted))
                }
            } finally {
                traceObserverOwned = EngineTrace.sink === observer.sink
                report.put("traceObserverOwnedBeforeRestore", traceObserverOwned)
                if (traceObserverOwned) EngineTrace.sink = originalSink
                report.put("traceObserverRestored", EngineTrace.sink === originalSink)
            }
            check(traceObserverOwned && EngineTrace.sink === originalSink) {
                "TRAINED_DETECTOR_TRACE_OWNERSHIP_REQUIRED"
            }
            observer.verify(report)
            check(handle(owned) == initialHandle) { "TRAINED_DETECTOR_MUST_KEEP_ITS_NET" }
            report.put("sameHandleAfterWarmUp", true)
            progress("WARMED", started)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                fun cleanup(action: () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupFailure = combine(cleanupFailure, error)
                    }
                }
                cleanup {
                    // Do not overwrite a different observer if ownership was unexpectedly lost.
                    if (EngineTrace.sink === observer.sink) EngineTrace.sink = originalSink
                    check(EngineTrace.sink === originalSink && !TraceLog.isEnabled)
                    report.put("traceObserverRestored", true)
                }
                cleanup {
                    val closeStarted = SystemClock.elapsedRealtimeNanos()
                    try {
                        detector?.let { owned ->
                            owned.close()
                            check(handle(owned) == 0L) { "TRAINED_DETECTOR_HANDLE_MUST_CLOSE" }
                            nativeCloseObserved = true
                            progress("CLOSED", started)
                        }
                    } finally {
                        report.put("componentCloseElapsedNanos", elapsedSince(closeStarted))
                    }
                    // A constructor that failed before returning an object has no observable handle.
                    // Do not turn that lack of observation into a successful native cleanup claim.
                    report.put("nativeHandleCleanupObservationKnown", !loadAttempted || detector != null)
                        .put("ownedNativeHandlesClosed", nativeCloseObserved)
                    check(!loadAttempted || nativeCloseObserved) { "TRAINED_DETECTOR_NATIVE_CLEANUP_MUST_BE_OBSERVED" }
                }
                cleanup {
                    before?.let { initial ->
                        val after = diskModels(context)
                        report.put("existingModelPinsVerifiedAfter", true)
                        check(after == initial) { "TRAINED_DETECTOR_MODEL_DISK_IDENTITY_CHANGED" }
                        report.put("modelDiskIdentityUnchanged", true)
                        progress("FINAL_MODEL_PINS_VERIFIED", started)
                    }
                }
                report.put("ownedResourcesReleased", cleanupFailure == null && (!loadAttempted || nativeCloseObserved))
                cleanupFailure?.let { failure = combine(failure, it) }
            }
        }
        failure?.let { throw it }
    }

    private fun diskModels(context: Context): DiskModels {
        val files = context.filesDir.canonicalFile
        val directory = File(files, "models")
        check(directory.absoluteFile == directory.canonicalFile && directory.parentFile == files)
        val directoryBefore = directoryFacts(directory)
        val entries = MODELS.map { pin ->
            val file = File(directory, pin.name)
            check(file.absoluteFile == file.canonicalFile && file.parentFile == directory)
            val initial = modelFacts(Os.lstat(file.absolutePath), pin.bytes)
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            FileInputStream(file).use { input ->
                check(modelFacts(Os.fstat(input.fd), pin.bytes) == initial)
                val buffer = ByteArray(8192)
                try {
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        count += read
                        check(count <= pin.bytes) { "TRAINED_DETECTOR_MODEL_READ_LIMIT" }
                        digest.update(buffer, 0, read)
                    }
                    check(modelFacts(Os.fstat(input.fd), pin.bytes) == initial)
                } finally {
                    buffer.fill(0)
                }
            }
            check(count == pin.bytes && modelFacts(Os.lstat(file.absolutePath), pin.bytes) == initial)
            val sha = digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
            check(sha == pin.sha256) { "TRAINED_DETECTOR_MODEL_PIN_REQUIRED" }
            DiskModel(pin.name, initial, sha)
        }
        check(directoryFacts(directory) == directoryBefore)
        return DiskModels(directoryBefore, entries)
    }

    private fun directoryFacts(file: File): DirectoryFacts {
        check(file.absoluteFile == file.canonicalFile)
        val value = Os.lstat(file.absolutePath)
        check(OsConstants.S_ISDIR(value.st_mode) && value.st_uid == Process.myUid())
        return DirectoryFacts(value.st_dev, value.st_ino, value.st_uid, value.st_mode)
    }

    private fun modelFacts(value: StructStat, expectedBytes: Long): ModelFacts {
        check(OsConstants.S_ISREG(value.st_mode) && value.st_uid == Process.myUid())
        val executableBits = OsConstants.S_IXUSR or OsConstants.S_IXGRP or OsConstants.S_IXOTH
        check(value.st_nlink == 1L && value.st_size == expectedBytes && (value.st_mode and executableBits) == 0)
        return ModelFacts(
            value.st_dev, value.st_ino, value.st_uid, value.st_gid, value.st_mode,
            value.st_nlink, value.st_size, value.st_mtime, value.st_ctime,
        )
    }

    private fun handle(detector: Detector): Long = Detector::class.java.getDeclaredField("ncnnHandle")
        .apply { isAccessible = true }.getLong(detector)

    private fun elapsedSince(started: Long): Long = (SystemClock.elapsedRealtimeNanos() - started).also {
        check(it >= 0)
    }

    private fun progress(phase: String, started: Long) {
        val evidence = JSONObject().put("testMethod", METHOD).put("phase", phase)
            .put("processId", Process.myPid()).put("elapsedNanos", elapsedSince(started))
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("detectorTrainedWarmUpProgress", evidence.toString()) },
        )
    }

    private class TrainedWarmUpTrace {
        private val events = mutableListOf<String>()
        private var overflowed = false
        val sink: (String) -> Unit = { message ->
            synchronized(this) {
                if (events.size < 8 && message.length <= 128) events += message else overflowed = true
            }
        }

        fun verify(report: JSONObject) {
            val (observed, overflow) = synchronized(this) { events.toList() to overflowed }
            report.put("warmUpTraceOverflow", overflow)
                .put("observedWarmUpBackendCalls", observed.count { it == "ncnn.detectDbnet.call 256x256" })
                .put("warmUpTraceEventCount", observed.size)
            check(!overflow && observed.size == 3) { "TRAINED_DETECTOR_ONE_COMPLETE_BACKEND_CALL_REQUIRED" }
            check(observed[0] == "ncnn.detectDbnet.enter 256x256")
            check(observed[1] == "ncnn.detectDbnet.call 256x256")
            val rc = checkNotNull(Regex("ncnn\\.detectDbnet\\.exit rc=([0-9]+)").matchEntire(observed[2]))
                .groupValues[1].toInt()
            check(rc > 0)
            report.put("warmUpNativeInputWidth", 256).put("warmUpNativeInputHeight", 256)
                .put("warmUpBackendReturnCode", rc)
        }
    }

    private data class ModelPin(val name: String, val bytes: Long, val sha256: String)
    private data class DirectoryFacts(val device: Long, val inode: Long, val uid: Int, val mode: Int)
    private data class ModelFacts(
        val device: Long,
        val inode: Long,
        val uid: Int,
        val gid: Int,
        val mode: Int,
        val links: Long,
        val bytes: Long,
        val modifiedSeconds: Long,
        val changedSeconds: Long,
    )
    private data class DiskModel(val name: String, val facts: ModelFacts, val sha256: String)
    private data class DiskModels(val directory: DirectoryFacts, val entries: List<DiskModel>)

    private fun combine(first: Throwable?, next: Throwable): Throwable = first?.apply {
        if (next !== this) addSuppressed(next)
    } ?: next

    companion object {
        private const val METHOD = "trainedDetectorWarmsOneBoundedCanvasWithoutChangingModels"
        private val MODELS = listOf(
            ModelPin(
                "dbnet_detect.ncnn.param",
                13_392L,
                "9e6db2f8c6b0662ab00eb2100b3373d3c984a235eaac0e61c0b2a484ee1ff7b5",
            ),
            ModelPin(
                "dbnet_detect.ncnn.bin",
                153_010_556L,
                "f57bdbede7764a534c56e88be0269602259a7fcd47e54e8b7d954fd0fcc55c3d",
            ),
        )
    }
}
