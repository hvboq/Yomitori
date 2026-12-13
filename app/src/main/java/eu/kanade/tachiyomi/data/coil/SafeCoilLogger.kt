package eu.kanade.tachiyomi.data.coil

import coil3.util.DebugLogger
import coil3.util.Logger
import eu.kanade.tachiyomi.network.redactUrlsInLogMessage

/**
 * Verbose Coil logger that respects [isEnabled] dynamically and redacts
 * URL userinfo, query parameters, fragments, and raw exception messages.
 */
internal class SafeCoilLogger(
    private val isEnabled: () -> Boolean,
    private val delegate: Logger = DebugLogger(),
) : Logger {

    override var minLevel: Logger.Level
        get() = delegate.minLevel
        set(value) {
            delegate.minLevel = value
        }

    override fun log(tag: String, level: Logger.Level, message: String?, throwable: Throwable?) {
        if (!isEnabled()) return
        val safeMessage = message?.let(::redactUrlsInLogMessage)
        val safeError = throwable?.let { it::class.java.simpleName.ifEmpty { "Throwable" } }
        val combined = when {
            safeMessage != null && safeError != null -> "$safeMessage ($safeError)"
            safeMessage != null -> safeMessage
            else -> safeError
        }
        if (combined != null) {
            delegate.log(tag, level, combined, null)
        }
    }
}
