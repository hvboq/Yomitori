package eu.kanade.tachiyomi.data.translation

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import li.joye.yakuyomi.engine.EngineConfigurationSnapshot
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal enum class DiagnosticObservationState { AVAILABLE, UNAVAILABLE, ERROR }

/** Times bracket this observation only. The report deliberately does not claim an atomic snapshot. */
internal data class DiagnosticObservation<T>(
    val startedAtEpochMs: Long,
    val finishedAtEpochMs: Long,
    val state: DiagnosticObservationState,
    val value: T?,
)

internal data class DiagnosticPreferenceConfigurations(
    val download: EngineConfigurationSnapshot,
    val reader: EngineConfigurationSnapshot,
)

internal data class DiagnosticBuildIdentity(val versionCode: Int, val versionName: String, val commit: String)

/** Only an explicit Reader action invokes this collector. It never creates or warms an engine. */
internal object PageDiagnosticReport {
    suspend fun capture(
        context: Context,
        pageTranslator: PageTranslator,
        chapterDirectory: UniFile,
        pageName: String,
        pageIndex: Int,
        onlineRetryVersion: Long?,
        readerLocation: ReaderLocationDiagnostic? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        // No page lock is held while borrowing the current engine, or while reading disk candidates.
        val page = observe { pageTranslator.getPageDiagnosticSnapshot(chapterDirectory, pageName) }
        val preferences = observe {
            val prefs = Injekt.get<TranslationPreferences>()
            DiagnosticPreferenceConfigurations(
                download = EngineConfigMapping.diagnosticConfiguration(prefs, prefs.inpaintMethod.get()),
                reader = EngineConfigMapping.diagnosticConfiguration(prefs, prefs.liveInpaintMethod.get()),
            )
        }
        val runtime = observe { Injekt.get<TranslationEngineService>().captureRuntimeDiagnostics() }
        val models = observe { CurrentModelDiagnostics.capture(context) }
        encode(
            build = DiagnosticBuildIdentity(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, BuildConfig.COMMIT_SHA),
            pageIndex = pageIndex,
            onlineRetryVersion = onlineRetryVersion,
            page = page,
            preferences = preferences,
            runtime = runtime,
            models = models,
            readerLocation = readerLocation,
        )
    }

    /** A static allowlist: no server, API key, prompt, path, text, exception, image, or config signature. */
    internal fun encode(
        build: DiagnosticBuildIdentity,
        pageIndex: Int,
        onlineRetryVersion: Long?,
        page: DiagnosticObservation<PageDiagnosticSnapshot>,
        preferences: DiagnosticObservation<DiagnosticPreferenceConfigurations>,
        runtime: DiagnosticObservation<EngineDiagnosticObservation>,
        models: DiagnosticObservation<CurrentModelObservations>,
        maximumBytes: Int = DiagnosticExportSession.MAX_BYTES,
        readerLocation: ReaderLocationDiagnostic? = null,
    ): ByteArray {
        require(pageIndex >= 0) { "Invalid page index" }
        require(onlineRetryVersion == null || onlineRetryVersion >= 0) { "Invalid retry version" }
        require(maximumBytes in 1..DiagnosticExportSession.MAX_BYTES) { "Invalid report bound" }
        require(build.versionCode >= 0) { "Invalid build number" }
        require(build.versionName.length in 1..128 && build.versionName.matches(Regex("[A-Za-z0-9._+\\-]+"))) {
            "Invalid build version"
        }
        require(build.commit.matches(Regex("[0-9a-f]{7,40}"))) { "Invalid build revision" }
        val document = buildJsonObject {
            put("schemaVersion", 2)
            put("observationsAreAtomic", false)
            put("historicalEngineConfiguration", "NOT_RECORDED")
            put("loadedModelByteIdentity", "NOT_RECORDED")
            put("recognizedTextIncluded", false)
            put("translatedTextIncluded", false)
            put("imagesIncluded", false)
            put("credentialsIncluded", false)
            put(
                "build",
                buildJsonObject {
                    put("versionCode", build.versionCode)
                    put("versionName", build.versionName)
                    put("commit", build.commit)
                },
            )
            put(
                "selection",
                buildJsonObject {
                    put("pageIndexZeroBased", pageIndex)
                    put(
                        "currentOnlineRetryVersion",
                        onlineRetryVersion?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: JsonNull,
                    )
                    put("historicalRetryVersion", "NOT_RECORDED")
                },
            )
            put("savedPage", page.json { it.toDiagnosticJson() })
            put("readerLocation", readerLocation?.toDiagnosticJson() ?: JsonNull)
            put(
                "currentNativePreferences",
                preferences.json {
                    buildJsonObject {
                        put("scope", "CURRENT_PREFERENCES_ONLY")
                        put("download", it.download.toDiagnosticJson())
                        put("reader", it.reader.toDiagnosticJson())
                    }
                },
            )
            put(
                "currentOwnedEngine",
                runtime.json {
                    require((it.availability == EngineDiagnosticAvailability.AVAILABLE) == (it.snapshot != null)) {
                        "Invalid runtime observation"
                    }
                    buildJsonObject {
                        put("scope", "CURRENT_OWNED_COMPONENTS_ONLY")
                        put("availability", it.availability.name)
                        put("snapshot", it.snapshot?.toDiagnosticJson() ?: JsonNull)
                    }
                },
            )
            put("currentDiskModelCandidates", models.json { it.toDiagnosticJson() })
        }
        val bytes = document.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > maximumBytes) {
            bytes.fill(0)
            throw IllegalArgumentException("Diagnostic report exceeds bound")
        }
        return bytes
    }

    internal suspend fun <T> observe(
        clock: () -> Long = System::currentTimeMillis,
        action: suspend () -> T?,
    ): DiagnosticObservation<T> {
        val started = clock()
        return try {
            val value = action()
            DiagnosticObservation(
                started,
                clock(),
                if (value ==
                    null
                ) {
                    DiagnosticObservationState.UNAVAILABLE
                } else {
                    DiagnosticObservationState.AVAILABLE
                },
                value,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No provider/native exception message or cause reaches the export.
            DiagnosticObservation(started, clock(), DiagnosticObservationState.ERROR, null)
        }
    }

    private fun <T> DiagnosticObservation<T>.json(project: (T) -> JsonObject): JsonObject {
        require(startedAtEpochMs >= 0 && finishedAtEpochMs >= 0) { "Invalid observation time" }
        require((state == DiagnosticObservationState.AVAILABLE) == (value != null)) { "Invalid observation state" }
        return buildJsonObject {
            put("startedAtEpochMs", startedAtEpochMs)
            put("finishedAtEpochMs", finishedAtEpochMs)
            put("state", state.name)
            put("value", value?.let(project) ?: JsonNull)
        }
    }
}
