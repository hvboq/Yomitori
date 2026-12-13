package eu.kanade.tachiyomi.data.translation

import li.joye.yakuyomi.engine.EngineRuntimeSnapshot

internal enum class EngineDiagnosticAvailability { NO_OWNED_ENGINE, BUSY, UNSUPPORTED, AVAILABLE }

/** A current service observation, never a reconstruction of a saved page's historical engine. */
internal data class EngineDiagnosticObservation(
    val availability: EngineDiagnosticAvailability,
    val snapshot: EngineRuntimeSnapshot? = null,
)
