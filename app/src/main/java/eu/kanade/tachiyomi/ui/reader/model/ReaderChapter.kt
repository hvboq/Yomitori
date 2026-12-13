package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.domain.chapter.model.toDbChapter
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import tachiyomi.core.common.util.system.logcat

data class ReaderChapter(val chapter: Chapter) {

    val stateFlow = MutableStateFlow<State>(State.Wait)
    var state: State
        get() = stateFlow.value
        set(value) {
            stateFlow.value = value
        }

    val pages: List<ReaderPage>?
        get() = (state as? State.Loaded)?.pages

    @Volatile
    var pageLoader: PageLoader? = null

    var requestedPage: Int = 0

    private var references = 0
    internal val loadMutex = Mutex()
    private var loadGeneration = 0L
    private var loadingJob: Job? = null

    constructor(chapter: tachiyomi.domain.chapter.model.Chapter) : this(chapter.toDbChapter())

    @Synchronized
    fun ref() {
        references++
    }

    fun unref() {
        val pending = synchronized(this) {
            references--
            if (references != 0) return
            invalidateLoader()
        }
        pending?.cancel()
    }

    internal fun resetLoader() {
        val pending = synchronized(this) { invalidateLoader() }
        pending?.cancel()
    }

    private fun invalidateLoader(): Job? {
        loadGeneration++
        val pending = loadingJob
        loadingJob = null
        try {
            recycleLoader()
        } finally {
            state = State.Wait
        }
        return pending
    }

    private fun recycleLoader() {
        val loader = pageLoader ?: return
        pageLoader = null
        logcat { "Recycling chapter ${chapter.name}" }
        // HTTP loaders cache the currently published page list when recycled.
        loader.recycle()
    }

    @Synchronized
    internal fun captureLoadGeneration(requireReference: Boolean): Long {
        if (requireReference && references == 0) throw CancellationException("Chapter left the viewer")
        return loadGeneration
    }

    private fun checkGeneration(generation: Long) {
        if (loadGeneration != generation) throw CancellationException("Chapter load was invalidated")
    }

    @Synchronized
    internal fun beginLoad(generation: Long, job: Job): Boolean {
        checkGeneration(generation)
        if (state is State.Loaded && pageLoader != null) return false
        loadingJob = job
        recycleLoader()
        state = State.Loading
        return true
    }

    @Synchronized
    internal fun publishPages(generation: Long, loader: PageLoader, pages: List<ReaderPage>) {
        checkGeneration(generation)
        loadingJob = null
        if (!chapter.read) requestedPage = chapter.last_page_read
        pageLoader = loader
        state = State.Loaded(pages)
    }

    @Synchronized
    internal fun failLoad(generation: Long, error: Throwable) {
        if (generation == loadGeneration && loadingJob != null) {
            loadingJob = null
            state = if (error is CancellationException) State.Wait else State.Error(error)
        }
    }

    sealed interface State {
        data object Wait : State
        data object Loading : State
        data class Error(val error: Throwable) : State
        data class Loaded(val pages: List<ReaderPage>) : State
    }
}
