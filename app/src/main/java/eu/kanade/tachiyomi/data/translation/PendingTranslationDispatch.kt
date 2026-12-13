package eu.kanade.tachiyomi.data.translation

import java.lang.ref.WeakReference

/** Serializes explicit reader intent with the download-completion enqueue boundary. */
internal class PendingTranslationDispatch(
    private val trackDownloadCancellation: Boolean = false,
) {
    enum class Outcome {
        ENQUEUED,
        SUPPRESSED_BY_STOP,
        NOT_HANDLED,
    }

    private val lock = Any()
    private val stoppedDownloads = mutableSetOf<Long>()

    fun mark(chapterId: Long, action: () -> Unit) = synchronized(lock) {
        stoppedDownloads.remove(chapterId)
        action()
    }

    fun cancel(chapterId: Long, hasPending: () -> Boolean, action: () -> Unit) = synchronized(lock) {
        if (hasPending()) {
            stoppedDownloads.add(chapterId)
            if (trackDownloadCancellation) registerActive(this)
        }
        action()
    }

    fun clearStopped(chapterIds: Collection<Long>) {
        if (chapterIds.isEmpty()) return
        synchronized(lock) {
            stoppedDownloads.removeAll(chapterIds.toSet())
        }
    }

    fun onDownloadedOutcome(chapterId: Long, action: () -> Boolean): Outcome = synchronized(lock) {
        if (stoppedDownloads.remove(chapterId)) {
            Outcome.SUPPRESSED_BY_STOP
        } else if (action()) {
            Outcome.ENQUEUED
        } else {
            Outcome.NOT_HANDLED
        }
    }

    /** True also means an explicit stop consumed this completion; automatic translation must not override it. */
    fun onDownloaded(chapterId: Long, action: () -> Boolean): Boolean =
        onDownloadedOutcome(chapterId, action) != Outcome.NOT_HANDLED

    companion object {
        private val registryLock = Any()
        private val activeWithStopped = mutableListOf<WeakReference<PendingTranslationDispatch>>()

        private fun registerActive(instance: PendingTranslationDispatch) = synchronized(registryLock) {
            var present = false
            val iterator = activeWithStopped.iterator()
            while (iterator.hasNext()) {
                val ref = iterator.next().get()
                if (ref == null) {
                    iterator.remove()
                } else if (ref === instance) {
                    present = true
                }
            }
            if (!present) {
                activeWithStopped.add(WeakReference(instance))
            }
        }

        fun clearStoppedForDownloadCancellation(chapterIds: Collection<Long>) {
            if (chapterIds.isEmpty()) return
            val targets = synchronized(registryLock) {
                if (activeWithStopped.isEmpty()) return
                val alive = mutableListOf<PendingTranslationDispatch>()
                val iterator = activeWithStopped.iterator()
                while (iterator.hasNext()) {
                    val ref = iterator.next().get()
                    if (ref == null) {
                        iterator.remove()
                    } else {
                        alive.add(ref)
                    }
                }
                alive
            }
            targets.forEach { it.clearStopped(chapterIds) }
        }
    }
}
