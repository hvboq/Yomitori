package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.view.View
import android.view.ViewGroup
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.calculateChapterGap
import eu.kanade.tachiyomi.util.system.createReaderThemeContext
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import tachiyomi.core.common.util.system.logcat
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Pager adapter used by this [viewer] to where [ViewerChapters] updates are posted.
 */
class PagerViewerAdapter(private val viewer: PagerViewer) : ViewPagerAdapter() {

    /**
     * List of currently set items.
     */
    var items: MutableList<Any> = mutableListOf()
        private set

    // Adjacent holders can finish decoding before their chapter becomes current.
    private val splitPages = IdentityHashMap<ReaderPage, InsertPage>()
    private val unsplitPages = Collections.newSetFromMap(IdentityHashMap<ReaderPage, Boolean>())
    private val splitsEnabled: Boolean
        get() = viewer.config.dualPageSplit && !viewer.config.dualPageRotateToFit && !viewer.isDoublePage

    var nextTransition: ChapterTransition.Next? = null
        private set

    var currentChapter: ReaderChapter? = null

    /**
     * Context that has been wrapped to use the correct theme values based on the
     * current app theme and reader background color
     */
    private var readerThemedContext = viewer.activity.createReaderThemeContext()

    /**
     * Updates this adapter with the given [chapters]. It handles setting a few pages of the
     * next/previous chapter to allow seamless transitions and inverting the pages if the viewer
     * has R2L direction.
     */
    fun setChapters(chapters: ViewerChapters, forceTransition: Boolean) {
        val newItems = mutableListOf<Any>()

        // Forces chapter transition if there is missing chapters
        val prevHasMissingChapters = calculateChapterGap(chapters.currChapter, chapters.prevChapter) > 0
        val nextHasMissingChapters = calculateChapterGap(chapters.nextChapter, chapters.currChapter) > 0

        // Add previous chapter pages and transition
        chapters.prevChapter?.pages?.let(newItems::addAll)

        // Skip transition page if the chapter is loaded & current page is not a transition page
        if (prevHasMissingChapters || forceTransition || chapters.prevChapter?.state !is ReaderChapter.State.Loaded) {
            newItems.add(ChapterTransition.Prev(chapters.currChapter, chapters.prevChapter))
        }

        val currPages = chapters.currChapter.pages.orEmpty()
        if (splitsEnabled) {
            val isStale: (ReaderPage) -> Boolean = { parent ->
                val owner = parent.chapter
                (owner !== chapters.currChapter && owner !== chapters.prevChapter && owner !== chapters.nextChapter) ||
                    owner.pages?.getOrNull(parent.index) !== parent
            }
            splitPages.keys.removeAll(isStale)
            unsplitPages.removeAll(isStale)
        } else {
            splitPages.clear()
            unsplitPages.clear()
        }

        // Entering the previous chapter backwards starts on the trailing half of its last page.
        val lastPage = currPages.lastOrNull()
        val backwardHalf = if (
            lastPage != null && currentChapter === chapters.nextChapter &&
            items.getOrNull(viewer.pager.currentItem) === lastPage
        ) {
            splitPages[lastPage]
        } else {
            null
        }

        currPages.forEach { page ->
            newItems.add(page)
            splitPages[page]?.let(newItems::add)
        }
        currentChapter = chapters.currChapter

        // Add next chapter transition and pages.
        nextTransition = ChapterTransition.Next(chapters.currChapter, chapters.nextChapter)
            .also {
                if (
                    nextHasMissingChapters ||
                    forceTransition ||
                    chapters.nextChapter?.state !is ReaderChapter.State.Loaded
                ) {
                    newItems.add(it)
                }
            }

        chapters.nextChapter?.pages?.let(newItems::addAll)

        // Yakuyomi：對開模式把同章連續頁配對成版面（封面單獨、不跨章）。
        val assembled = if (viewer.isDoublePage) pairItems(newItems) else newItems

        if (viewer.isRtl) {
            assembled.reverse()
        }

        items = assembled
        notifyDataSetChanged()

        backwardHalf?.let(viewer::moveToPage)
    }

    /**
     * Returns the amount of items of the adapter.
     */
    override fun getCount(): Int {
        return items.size
    }

    /**
     * Creates a new view for the item at the given [position].
     */
    override fun createView(container: ViewGroup, position: Int): View {
        return when (val item = items[position]) {
            is PagePair -> PagerDoublePageHolder(readerThemedContext, viewer, item)
            is ReaderPage -> PagerPageHolder(readerThemedContext, viewer, item)
            is ChapterTransition -> PagerTransitionHolder(readerThemedContext, viewer, item)
            else -> throw NotImplementedError("Holder for ${item.javaClass} not implemented")
        }
    }

    override fun destroyView(container: ViewGroup, position: Int, view: View) {
        (view as? PagerDoublePageHolder)?.cancelLoad()
        (view as? ReaderPageImageView)?.recycle()
    }

    /** Yakuyomi：對開「位移（shift）」的章 id 集合——使用者按 shift 鈕，把該章的配對起點位移一頁，對齊跨頁。 */
    private val shiftedChapters = HashSet<Long>()

    /** 切換某章的對開位移。 */
    fun toggleShift(chapterId: Long) {
        if (!shiftedChapters.add(chapterId)) shiftedChapters.remove(chapterId)
    }

    /**
     * Yakuyomi：本身是寬圖/跨頁（載入時偵測為 isWideImage）的頁——配對時讓它單獨佔整版、不跟鄰頁併接。
     * 用穩定鍵 (chapterId, page.index)（對齊 [shiftedChapters]），避免 ReaderPage 物件跨 reload/換章失配。
     */
    private val fullPageKeys = HashSet<Pair<Long?, Int>>()

    private fun isFullPage(page: ReaderPage) = (page.chapter.chapter.id to page.index) in fullPageKeys

    /** 標記一頁為寬圖（單獨佔版）。回傳是否為新標記（無新標記＝不需重配，避免無謂重建）。 */
    fun markFullPage(page: ReaderPage): Boolean = fullPageKeys.add(page.chapter.chapter.id to page.index)

    /**
     * Yakuyomi：對開模式把同章連續頁配對成 [PagePair]（章內第一頁＝封面單獨、不跨章配對、不配對同 index）。
     * 該章若被 shift（[shiftedChapters]）＝封面後第一頁也單獨，把之後的配對整體位移一頁（對齊被拆開的跨頁）。
     */
    private fun pairItems(source: List<Any>): MutableList<Any> {
        val result = mutableListOf<Any>()
        var i = 0
        while (i < source.size) {
            val item = source[i]
            if (item !is ReaderPage) {
                result.add(item)
                i++
                continue
            }
            // 封面單獨；shift 的章＝封面後第一頁(index 1)也單獨，使後續配對位移一頁；寬圖本身單獨佔整版。
            val shifted = item.chapter.chapter.id in shiftedChapters
            if (item.index == 0 || (shifted && item.index == 1) || isFullPage(item)) {
                result.add(PagePair(item, null))
                i++
                continue
            }
            val next = source.getOrNull(i + 1) as? ReaderPage
            if (next != null &&
                next.chapter == item.chapter &&
                next.index != 0 &&
                next.index != item.index && // 不配對同 index（避免 InsertPage/重複頁配成自己跟自己）
                !isFullPage(next) // 寬圖不被當配對的另一半
            ) {
                result.add(PagePair(item, next))
                i += 2
            } else {
                result.add(PagePair(item, null))
                i++
            }
        }
        return result
    }

    /** Yakuyomi：找出含 [page] 的 item 位置（對開時 page 被包在 [PagePair] 裡，indexOf 找不到）。 */
    fun positionOf(page: ReaderPage): Int = items.indexOfFirst { item ->
        item == page || (item is PagePair && page in item)
    }

    /**
     * Exact item lookup for the active adapter binding. Distinguishes [ChapterTransition.Prev]
     * from [ChapterTransition.Next] even when both neighbor chapters are null.
     */
    fun positionOfItem(target: Any?): Int = when (target) {
        null -> -1
        is ChapterTransition -> positionOfTransition(target, allowSwapped = false)
        else -> items.indexOf(target)
    }

    fun positionOfTransition(target: ChapterTransition, allowSwapped: Boolean): Int {
        val exact = items.indexOfFirst { item ->
            item is ChapterTransition &&
                item.javaClass == target.javaClass &&
                item.from == target.from &&
                item.to == target.to
        }
        if (exact != -1 || !allowSwapped) return exact
        val targetTo = target.to ?: return -1
        return items.indexOfFirst { item ->
            item is ChapterTransition &&
                item.javaClass != target.javaClass &&
                item.from == targetTo &&
                item.to == target.from
        }
    }

    /**
     * Returns the current position of the given [view] on the adapter.
     */
    override fun getItemPosition(view: Any): Int {
        if (view is PositionableView) {
            val position = when (val item = view.item) {
                is ChapterTransition -> positionOfTransition(item, allowSwapped = true)
                else -> items.indexOf(item)
            }
            if (position != -1) {
                return position
            } else {
                logcat { "Position for ${view.item} not found" }
            }
        }
        return POSITION_NONE
    }

    fun canCompleteChapterOn(page: ReaderPage): Boolean =
        !splitsEnabled || page is InsertPage || page in unsplitPages

    fun restoreSplitSelection(requested: ReaderPage, selected: ReaderPage?): ReaderPage {
        if (selected !is InsertPage || selected.parent !== requested || !splitsEnabled) return requested
        onPageSplit(requested, selected)
        return splitPages[requested] ?: requested
    }

    fun onPageNotSplit(parent: ReaderPage): Boolean {
        if (!splitsEnabled || viewer.pager.adapter !== this || parent is InsertPage) return false
        if (parent.chapter.pages?.getOrNull(parent.index) !== parent || splitPages.containsKey(parent)) return false
        unsplitPages.add(parent)
        return true
    }

    fun onPageSplit(parent: ReaderPage, newPage: InsertPage) {
        if (!splitsEnabled || viewer.pager.adapter !== this || newPage.parent !== parent || parent is InsertPage) return
        if (parent.chapter.pages?.getOrNull(parent.index) !== parent || splitPages.containsKey(parent)) return
        val position = items.indexOfFirst { it === parent }
        if (position < 0) return
        unsplitPages.remove(parent)
        splitPages[parent] = newPage
        if (parent.chapter !== currentChapter) return
        items.add(if (viewer.isRtl) position else position + 1, newPage)
        notifyDataSetChanged()
    }

    fun refresh() {
        if (!splitsEnabled) {
            splitPages.clear()
            unsplitPages.clear()
            if (items.removeAll { it is InsertPage }) notifyDataSetChanged()
        }
        readerThemedContext = viewer.activity.createReaderThemeContext()
    }
}
