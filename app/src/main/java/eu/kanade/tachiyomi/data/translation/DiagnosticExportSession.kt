package eu.kanade.tachiyomi.data.translation

import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** One frozen document, bound to one picker launch. No page, URI, or settings are reconstructed later. */
internal class DiagnosticExportSession(
    private val maximumBytes: Int = MAX_BYTES,
    private val newToken: () -> String = { UUID.randomUUID().toString() },
) {
    init {
        require(maximumBytes in 1..MAX_BYTES)
    }

    data class Prepared(val token: String, val suggestedFileName: String)

    private data class Pending(val prepared: Prepared, val bytes: ByteArray, var launched: Boolean = false)

    private var pending: Pending? = null

    @Synchronized
    fun prepare(bytes: ByteArray): Prepared? {
        require(bytes.isNotEmpty() && bytes.size <= maximumBytes)
        if (pending != null) return null
        val token = newToken()
        require(token.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        val prepared = Prepared(token, "Yomitori-diagnostic-${token.take(8)}.json")
        pending = Pending(prepared, bytes.copyOf())
        return prepared
    }

    @Synchronized
    fun markLaunched(token: String): Boolean {
        val current = pending ?: return false
        if (current.prepared.token != token || current.launched) return false
        current.launched = true
        return true
    }

    /** Transfers the only owned payload to the writer. Duplicate/stale callbacks cannot write it. */
    @Synchronized
    fun takeForWrite(token: String): ByteArray? {
        val current = pending ?: return null
        if (current.prepared.token != token || !current.launched) return null
        pending = null
        return current.bytes
    }

    @Synchronized
    fun cancel(token: String): Boolean {
        val current = pending ?: return false
        if (current.prepared.token != token) return false
        current.bytes.fill(0)
        pending = null
        return true
    }

    /** Dismissing the originating dialog cannot cancel a picker that already owns its frozen bytes. */
    @Synchronized
    fun cancelPrepared() {
        pending?.takeIf { !it.launched }?.let {
            it.bytes.fill(0)
            pending = null
        }
    }

    @Synchronized
    fun clear() {
        pending?.bytes?.fill(0)
        pending = null
    }

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}

/** Success means write, flush, and close all succeeded. Every failure keeps its throwable identity. */
internal fun writeDiagnosticDocument(bytes: ByteArray, open: () -> OutputStream?) {
    try {
        val output = open() ?: throw IOException("Cannot open diagnostic output")
        output.use {
            it.write(bytes)
            it.flush()
        }
    } finally {
        bytes.fill(0)
    }
}
