package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl, null) {

    open lateinit var chapter: ReaderChapter

    /** Both halves of a split spread read the same source file. */
    val sourcePage: ReaderPage get() = (this as? InsertPage)?.parent ?: this

    private val _originalPreview = MutableStateFlow<(() -> InputStream)?>(null)
    val originalPreview: StateFlow<(() -> InputStream)?> get() = sourcePage._originalPreview

    /** Session-only comparison. The loader's saved page and translation manifest are untouched. */
    open val displayStream: (() -> InputStream)? get() = originalPreview.value ?: sourcePage.stream
    open val isOriginalPreview: Boolean get() = originalPreview.value != null

    /** A redraw may reopen a comparison after its saved original was moved. Exports keep their selected stream. */
    val viewerStream: (() -> InputStream)?
        get() {
            val source = sourcePage
            val preview = source._originalPreview.value ?: return source.stream
            return {
                try {
                    preview()
                } catch (error: IOException) {
                    if (source._originalPreview.compareAndSet(preview, null)) source.reload()
                    (source.displayStream ?: throw error).invoke()
                }
            }
        }

    open fun showOriginalPreview(open: () -> InputStream) {
        val source = sourcePage
        source._originalPreview.value = open
        source.reload()
    }

    open fun clearOriginalPreview() {
        val source = sourcePage
        if (source._originalPreview.getAndUpdate { null } != null) source.reload()
    }

    /**
     * 即時翻譯換頁用的「重畫」訊號（單調遞增計數）。頁圖檔在原處被覆蓋成譯圖後，呼叫 [reload] 讓正在顯示本頁的
     * holder 重新 decode 當前檔。UI 與 IO 可同時要求重畫；每次都遞增版本，慢的收集者只需解碼最新版本。
     */
    private val _reloadFlow = MutableStateFlow(0)
    val reloadFlow: StateFlow<Int> = _reloadFlow.asStateFlow()

    /** 通知正在顯示本頁的 holder 重新 decode 當前檔（頁圖被就地覆蓋成譯圖後呼叫）。 */
    fun reload() {
        _reloadFlow.update { it + 1 }
    }
}
