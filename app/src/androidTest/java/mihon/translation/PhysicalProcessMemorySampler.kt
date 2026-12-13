package mihon.translation

import android.os.Debug
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.util.Collections

internal class PhysicalProcessMemorySampler(modelBasenames: Set<String>) {
    private val modelBasenames: Set<String> = Collections.unmodifiableSet(HashSet(modelBasenames))

    fun sample(detailed: Boolean = false): JSONObject {
        val started = now()
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val runtime = Runtime.getRuntime()
        val result = JSONObject().put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("pssKiB", info.totalPss).put("javaPssKiB", info.dalvikPss).put("nativePssKiB", info.nativePss)
            .put("privateDirtyKiB", info.totalPrivateDirty)
            .put("javaHeapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
            .put("javaHeapCommittedBytes", runtime.totalMemory()).put("javaHeapMaxBytes", runtime.maxMemory())
            .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            .put("nativeHeapSizeBytes", Debug.getNativeHeapSize())
            .put("nativeHeapFreeBytes", Debug.getNativeHeapFreeSize())
            .put("fdCount", File("/proc/self/fd").list()?.size ?: -1)
            .put("threadCount", File("/proc/self/task").list()?.size ?: -1)
        if (detailed) result.put("selfSmaps", selfSmaps())
        return observationTiming(result, started)
    }

    private fun observationTiming(result: JSONObject, started: Long): JSONObject {
        val finished = now()
        return result.put("observationStartElapsedRealtimeNanos", started)
            .put("observationEndElapsedRealtimeNanos", finished).put("observationMs", ms(finished - started))
    }

    /** Bounded self-only stream. Mapping names select buckets but never leave this method. */
    private fun selfSmaps(): JSONObject {
        val started = now()
        val result = JSONObject().put("available", false).put("complete", false)
            .put("buckets", JSONObject.NULL).put("totalsKiB", JSONObject.NULL)
            .put("categoriesDescribeMappingNamesNotOwnership", true)
            .put("byteLimit", BoundedSmapsReader.BYTE_LIMIT)
            .put("lineByteLimit", BoundedSmapsReader.LINE_BYTE_LIMIT)
            .put("mapLimit", BoundedSmapsReader.MAP_LIMIT)
            .put("timeLimitMsCheckedBetweenLines", BoundedSmapsReader.TIME_LIMIT_MS)
        val snapshot = BoundedSmapsReader.read(
            openStream = { File("/proc/self/smaps").inputStream() },
            startedNanos = started,
            nowNanos = ::now,
            bucketForMapping = ::smapsBucket,
        )
        try {
            if (snapshot.complete) {
                val buckets = JSONObject()
                for ((name, bucket) in checkNotNull(snapshot.buckets)) {
                    val values = JSONObject().put("maps", bucket.maps)
                    BoundedSmapsReader.METRICS.forEachIndexed { index, metric ->
                        values.put(metric, bucket.metricsKiB[index])
                    }
                    buckets.put(name, values)
                }
                val combined = JSONObject()
                BoundedSmapsReader.METRICS.forEachIndexed { index, metric ->
                    combined.put(metric, checkNotNull(snapshot.totalsKiB)[index])
                }
                result.put("complete", true).put("buckets", buckets).put("totalsKiB", combined)
            } else {
                snapshot.unavailableClass?.let { result.put("unavailableClass", it) }
                snapshot.incompleteReason?.let { result.put("incompleteReason", it) }
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            result.put("complete", false).put("buckets", JSONObject.NULL).put("totalsKiB", JSONObject.NULL)
                .put("unavailableClass", error.javaClass.simpleName)
        }
        result.put("available", snapshot.available).put("bytesRead", snapshot.bytesRead)
            .put("mapsRead", snapshot.mapsRead)
        return observationTiming(result, started)
    }

    private fun smapsBucket(raw: String): String {
        val name = raw.removeSuffix(" (deleted)")
        return when {
            name.isEmpty() -> "unnamedAnonymous"
            name == "[heap]" || name.startsWith("[anon:libc_malloc") || name.startsWith("[anon:scudo") ->
                "allocatorNamed"
            name.startsWith("[anon:dalvik") -> "artNamed"
            name.startsWith("[stack") || name.startsWith("[anon:stack_and_tls") -> "stackNamed"
            name.startsWith("[anon:") -> "otherNamedAnonymous"
            name.startsWith('/') && name.substringAfterLast('/') in modelBasenames -> "modelNamedFile"
            name.startsWith('/') -> "otherFileNamed"
            else -> "unknown"
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtimeNanos()
    private fun ms(nanos: Long): Double = nanos / 1_000_000.0
}
