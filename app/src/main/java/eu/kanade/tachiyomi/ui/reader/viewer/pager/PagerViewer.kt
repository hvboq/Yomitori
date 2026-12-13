package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.graphics.PointF
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams
import androidx.core.view.children
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.viewpager.widget.ViewPager
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import kotlin.math.min

/**
 * Implementation of a [Viewer] to display pages with a [ViewPager].
 */
@Suppress("LeakingThis")
abstract class PagerViewer(val activity: ReaderActivity) : Viewer {

    val downloadManager: DownloadManager by injectLazy()

    private val scope = MainScope()

    /**
     * View pager used by this viewer. It's abstract to implement L2R, R2L and vertical pagers on
     * top of this class.
     */
    val pager = createPager()

    /**
     * Configuration used by the pager, like allow taps, scale mode on images, page transitions...
     */
    val config = PagerConfig(this, scope)

    /** Yakuyomi：右至左方向（取代分散的 `viewer is R2LPagerViewer` 判斷，讓對開的 R2L 也涵蓋）。 */
    open val isRtl: Boolean get() = false

    /** Yakuyomi：對開（double-page）模式——adapter 配對成版面、用 [PagerDoublePageHolder]。 */
    open val isDoublePage: Boolean get() = false

    /**
     * Adapter of the pager.
     */
    private val adapter = PagerViewerAdapter(this)

    /**
     * Currently active item. It can be a chapter page or a chapter transition.
     */
    private var currentPage: Any? = null

    /**
     * Specific [ReaderPage] anchoring the active [PagePair] (distinguishes requested first vs second
     * half on resume, explicit jump, or directional navigation when wide-page detection re-pairs).
     */
    private var intendedPage: ReaderPage? = null

    /** Yakuyomi：最後一次設定的章節，供「偵測到寬頁→重新配對版面」時重建 adapter 用。 */
    private var lastSetChapters: ViewerChapters? = null

    /**
     * Viewer chapters to set when the pager enters idle mode. Otherwise, if the view was settling
     * or dragging, there'd be a noticeable and annoying jump.
     */
    private var awaitingIdleViewerChapters: ViewerChapters? = null
    private var awaitingIdleFullPageRebuild = false
    private var pendingFullPageRebuild = false
    private var destroyed = false
    private var refreshingAdapter = false

    private val fullPageRebuildRunnable = Runnable {
        pendingFullPageRebuild = false
        if (destroyed || pager.adapter !== adapter) return@Runnable
        if (!isIdle) {
            awaitingIdleFullPageRebuild = true
            return@Runnable
        }
        rebuildForFullPages()
    }

    /**
     * Whether the view pager is currently in idle mode. It sets the awaiting chapters if setting
     * this field to true.
     */
    private var isIdle = true
        set(value) {
            field = value
            if (value) {
                val pendingChapters = awaitingIdleViewerChapters
                val pendingRebuild = awaitingIdleFullPageRebuild
                awaitingIdleViewerChapters = null
                awaitingIdleFullPageRebuild = false
                if (pendingChapters != null) {
                    setChaptersInternal(pendingChapters, forceRebindAdapter = pendingRebuild)
                    if (pendingChapters.currChapter.pages?.size == 1) {
                        adapter.nextTransition?.to?.let(activity::requestPreloadChapter)
                    }
                } else if (pendingRebuild && !destroyed && pager.adapter === adapter) {
                    rebuildForFullPages()
                }
            }
        }

    private val pagerListener = object : ViewPager.SimpleOnPageChangeListener() {
        override fun onPageSelected(position: Int) {
            if (refreshingAdapter) return
            if (!activity.isScrollingThroughPages) {
                activity.hideMenu()
            }
            onPageChange(position)
        }

        override fun onPageScrollStateChanged(state: Int) {
            isIdle = state == ViewPager.SCROLL_STATE_IDLE
        }
    }

    init {
        pager.isVisible = false // Don't layout the pager yet
        pager.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        pager.isFocusable = false
        pager.offscreenPageLimit = 1
        pager.id = R.id.reader_pager
        pager.adapter = adapter
        pager.addOnPageChangeListener(pagerListener)
        pager.tapListener = { event ->
            val viewPosition = IntArray(2)
            pager.getLocationOnScreen(viewPosition)
            val viewPositionRelativeToWindow = IntArray(2)
            pager.getLocationInWindow(viewPositionRelativeToWindow)
            val pos = PointF(
                (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / pager.width,
                (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / pager.height,
            )
            when (config.navigator.getAction(pos)) {
                NavigationRegion.MENU -> activity.toggleMenu()
                NavigationRegion.NEXT -> moveToNext()
                NavigationRegion.PREV -> moveToPrevious()
                NavigationRegion.RIGHT -> moveRight()
                NavigationRegion.LEFT -> moveLeft()
            }
        }
        pager.longTapListener = f@{
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val page = itemToPage(adapter.items.getOrNull(pager.currentItem))
                if (page != null) {
                    activity.onPageLongTap(page)
                    return@f true
                }
            }
            false
        }

        config.imagePropertyChangedListener = {
            refreshAdapter()
        }

        config.navigationModeChangedListener = {
            val showOnStart = config.navigationOverlayOnStart || config.forceNavigationOverlay
            activity.binding.navigationOverlay.setNavigation(config.navigator, showOnStart)
        }
    }

    override fun destroy() {
        super.destroy()
        destroyed = true
        pendingFullPageRebuild = false
        awaitingIdleFullPageRebuild = false
        awaitingIdleViewerChapters = null
        intendedPage = null
        pager.removeCallbacks(fullPageRebuildRunnable)
        pager.tapListener = null
        pager.longTapListener = null
        scope.cancel()
        pager.adapter = null
    }

    /**
     * Creates a new ViewPager.
     */
    abstract fun createPager(): Pager

    /**
     * Returns the view this viewer uses.
     */
    override fun getView(): View {
        return pager
    }

    /**
     * Returns the PagerPageHolder for the provided page
     */
    private fun getPageHolder(page: ReaderPage): PagerPageHolder? =
        pager.children
            .filterIsInstance(PagerPageHolder::class.java)
            .firstOrNull { it.item == page }

    /** Yakuyomi：畫面上看得到的頁（對開 pair＝兩頁，其餘＝代表頁本身），給夜讀換檔位的「沒有差異」提示用。 */
    private fun visiblePages(item: Any?, page: ReaderPage): List<ReaderPage> =
        (item as? PagePair)?.let { listOfNotNull(it.first, it.second) } ?: listOf(page)

    /** Yakuyomi：把 adapter item（[ReaderPage] / [PagePair] / 其他）取出代表頁；對開 pair 取較後那頁。 */
    private fun itemToPage(item: Any?): ReaderPage? = when (item) {
        is PagePair -> item.representative
        is ReaderPage -> item
        else -> null
    }

    /**
     * Called when a new page (either a [ReaderPage]/[PagePair] or [ChapterTransition]) is marked as active
     */
    private fun onPageChange(position: Int) {
        val item = adapter.items.getOrNull(position) ?: return
        if (isSameAdapterItem(currentPage, item)) {
            currentPage = item
            val page = itemToPage(item)
            if (page != null && adapter.canCompleteChapterOn(page)) {
                activity.viewModel.onPageConfirmedUnsplit(page)
            }
        } else {
            val page = itemToPage(item)
            val prevPage = itemToPage(currentPage)
            val allowPreload = checkAllowPreload(page)
            val forward = isForwardTransition(currentPage, prevPage, page)
            currentPage = item
            updateIntendedPage(item, forward)
            when {
                page != null -> onReaderPageSelected(page, allowPreload, forward, visiblePages(item, page))
                item is ChapterTransition -> onTransitionSelected(item)
            }
        }
    }

    private fun isSameAdapterItem(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a is ChapterTransition && b is ChapterTransition ->
            (a.javaClass == b.javaClass && a.from == b.from && a.to == b.to) ||
                (a.to != null && a.javaClass != b.javaClass && a.from == b.to && a.to == b.from)
        else -> a == b
    }

    private fun isForwardTransition(
        prevItem: Any?,
        prevPage: ReaderPage?,
        page: ReaderPage?,
    ): Boolean = when {
        prevPage != null && page != null -> when {
            isDoublePage && prevPage.chapter !== page.chapter -> {
                val chapters = lastSetChapters
                when {
                    page.chapter === chapters?.nextChapter || prevPage.chapter === chapters?.prevChapter -> true
                    page.chapter === chapters?.prevChapter || prevPage.chapter === chapters?.nextChapter -> false
                    else -> page.number > prevPage.number
                }
            }
            // if both pages have the same number, it's a split page with an InsertPage
            page.number == prevPage.number ->
                // the InsertPage is always the second in the reading direction
                page is InsertPage
            else -> page.number > prevPage.number
        }
        prevItem is ChapterTransition.Prev && page != null ->
            isDoublePage && page.chapter != prevItem.to
        isDoublePage && prevItem is ChapterTransition.Next && page != null ->
            page.chapter != prevItem.from
        else -> true
    }

    private fun updateIntendedPage(item: Any, forward: Boolean) {
        val current = intendedPage
        intendedPage = when (item) {
            is PagePair -> when {
                current != null && current in item -> current
                forward -> item.first
                else -> item.representative
            }
            is ReaderPage -> item
            else -> null
        }
    }

    private fun resolveAnchorPage(selectedItem: Any?): ReaderPage? = when (selectedItem) {
        is PagePair -> intendedPage?.takeIf { it in selectedItem } ?: selectedItem.representative
        is ReaderPage -> selectedItem
        else -> null
    }

    private fun matchesPreservedSelection(current: Any?, previous: Any?): Boolean = when {
        isSameAdapterItem(current, previous) -> true
        current is InsertPage && previous is ReaderPage -> current.parent === previous
        else -> false
    }

    private fun checkAllowPreload(page: ReaderPage?): Boolean {
        // Page is transition page - preload allowed
        page ?: return true

        // Initial opening - preload allowed
        currentPage ?: return true

        // Allow preload for
        // 1. Going to next chapter from chapter transition
        // 2. Going between pages of same chapter
        // 3. Next chapter page
        return when (page.chapter) {
            (currentPage as? ChapterTransition.Next)?.to -> true
            itemToPage(currentPage)?.chapter -> true
            adapter.nextTransition?.to -> true
            else -> false
        }
    }

    /**
     * Called when a [ReaderPage] is marked as active. It notifies the
     * activity of the change and requests the preload of the next chapter if this is the last page.
     */
    private fun onReaderPageSelected(
        page: ReaderPage,
        allowPreload: Boolean,
        forward: Boolean,
        visible: List<ReaderPage> = listOf(page),
    ) {
        val pages = page.chapter.pages ?: return
        logcat { "onReaderPageSelected: ${page.number}/${pages.size}" }
        activity.onPageSelected(page, visible, allowComplete = adapter.canCompleteChapterOn(page))

        // Notify holder of page change
        getPageHolder(page)?.onPageSelected(forward)

        // Skip preload on inserts it causes unwanted page jumping
        if (page is InsertPage) {
            return
        }

        // Preload next chapter once we're within the last 5 pages of the current chapter
        val inPreloadRange = pages.size - page.number < 5
        if (inPreloadRange && allowPreload && page.chapter == adapter.currentChapter) {
            logcat { "Request preload next chapter because we're at page ${page.number} of ${pages.size}" }
            adapter.nextTransition?.to?.let(activity::requestPreloadChapter)
        }
    }

    /**
     * Called when a [ChapterTransition] is marked as active. It request the
     * preload of the destination chapter of the transition.
     */
    private fun onTransitionSelected(transition: ChapterTransition) {
        logcat { "onTransitionSelected: $transition" }
        val toChapter = transition.to
        if (toChapter != null) {
            logcat { "Request preload destination chapter because we're on the transition" }
            activity.requestPreloadChapter(toChapter)
        } else if (transition is ChapterTransition.Next) {
            // No more chapters, show menu because the user is probably going to close the reader
            activity.showMenu()
        }
    }

    /**
     * Tells this viewer to set the given [chapters] as active. If the pager is currently idle,
     * it sets the chapters immediately, otherwise they are saved and set when it becomes idle.
     */
    override fun setChapters(chapters: ViewerChapters) {
        if (isIdle) {
            setChaptersInternal(chapters)
        } else {
            awaitingIdleViewerChapters = chapters
        }
    }

    /**
     * Sets the active [chapters] on this pager.
     */
    private fun setChaptersInternal(chapters: ViewerChapters, forceRebindAdapter: Boolean = false) {
        lastSetChapters = chapters
        val previousItem = adapter.items.getOrNull(pager.currentItem)
        val anchorPage = resolveAnchorPage(previousItem)
        val shouldRebind = forceRebindAdapter || pendingFullPageRebuild
        if (pendingFullPageRebuild) {
            pendingFullPageRebuild = false
            pager.removeCallbacks(fullPageRebuildRunnable)
        }
        // Remove listener so the change in item doesn't trigger it
        pager.removeOnPageChangeListener(pagerListener)
        try {
            val forceTransition = config.alwaysShowChapterTransition ||
                previousItem is ChapterTransition
            adapter.setChapters(chapters, forceTransition)

            // Layout the pager once a chapter is being set
            val jump = activity.viewModel.takeChapterJump(chapters)
            if (jump != null || pager.isGone) {
                val pages = chapters.currChapter.pages ?: return
                if (shouldRebind) {
                    rebindAdapter()
                }
                val target = jump ?: run {
                    val requested = pages[min(chapters.currChapter.requestedPage, pages.lastIndex)]
                    adapter.restoreSplitSelection(requested, activity.viewModel.readerSelectedPage)
                }
                moveToPage(target)
                pager.isVisible = true
            } else if (shouldRebind) {
                rebindAdapter()
                restoreSelectedPosition(previousItem, anchorPage)
            } else if (
                isDoublePage && previousItem != null &&
                !matchesPreservedSelection(adapter.items.getOrNull(pager.currentItem), previousItem)
            ) {
                restoreSelectedPosition(previousItem, anchorPage)
            }
        } finally {
            pager.addOnPageChangeListener(pagerListener)
        }
        // Manually call onPageChange to update the UI
        onPageChange(pager.currentItem)
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        val position = adapter.positionOf(page)
        if (position != -1) {
            intendedPage = page
            val currentPosition = pager.currentItem
            pager.setCurrentItem(position, true)
            // manually call onPageChange since ViewPager listener is not triggered in this case
            if (currentPosition == position) {
                onPageChange(position)
            }
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    /**
     * Moves to the next page.
     */
    open fun moveToNext() {
        moveRight()
    }

    /**
     * Moves to the previous page.
     */
    open fun moveToPrevious() {
        moveLeft()
    }

    /**
     * Moves to the page at the right.
     */
    protected open fun moveRight() {
        if (pager.currentItem != adapter.count - 1) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && config.navigateToPan && holder.canPanRight()) {
                holder.panRight()
            } else {
                pager.setCurrentItem(pager.currentItem + 1, config.usePageTransitions)
            }
        }
    }

    /**
     * Moves to the page at the left.
     */
    protected open fun moveLeft() {
        if (pager.currentItem != 0) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && config.navigateToPan && holder.canPanLeft()) {
                holder.panLeft()
            } else {
                pager.setCurrentItem(pager.currentItem - 1, config.usePageTransitions)
            }
        }
    }

    /**
     * Moves to the page at the top (or previous).
     */
    protected open fun moveUp() {
        moveToPrevious()
    }

    /**
     * Moves to the page at the bottom (or next).
     */
    protected open fun moveDown() {
        moveToNext()
    }

    /**
     * Resets the adapter in order to recreate all the views. Used when a image configuration is
     * changed.
     */
    private fun refreshAdapter() {
        val selected = adapter.items.getOrNull(pager.currentItem)
        refreshingAdapter = true
        try {
            adapter.refresh()
            val target = if (selected is InsertPage && selected !in adapter.items) selected.parent else selected
            pager.adapter = adapter
            val position = adapter.positionOfItem(target)
            if (position >= 0) pager.setCurrentItem(position, false)
        } finally {
            refreshingAdapter = false
        }
        onPageChange(pager.currentItem)
    }

    /**
     * Called from the containing activity when a key [event] is received. It should return true
     * if the event was handled, false otherwise.
     */
    override fun handleKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.action == KeyEvent.ACTION_UP
        val ctrlPressed = event.metaState.and(KeyEvent.META_CTRL_ON) > 0

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) moveDown() else moveUp()
                }
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) moveUp() else moveDown()
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isUp) {
                    if (ctrlPressed) moveToNext() else moveRight()
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isUp) {
                    if (ctrlPressed) moveToPrevious() else moveLeft()
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (isUp) moveDown()
            KeyEvent.KEYCODE_DPAD_UP -> if (isUp) moveUp()
            KeyEvent.KEYCODE_PAGE_DOWN -> if (isUp) moveDown()
            KeyEvent.KEYCODE_PAGE_UP -> if (isUp) moveUp()
            KeyEvent.KEYCODE_MENU -> if (isUp) activity.toggleMenu()
            else -> return false
        }
        return true
    }

    /**
     * Called from the containing activity when a generic motion [event] is received. It should
     * return true if the event was handled, false otherwise.
     */
    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_CLASS_POINTER != 0) {
            when (event.action) {
                MotionEvent.ACTION_SCROLL -> {
                    if (event.getAxisValue(MotionEvent.AXIS_VSCROLL) < 0.0f) {
                        moveDown()
                    } else {
                        moveUp()
                    }
                    return true
                }
            }
        }
        return false
    }

    /**
     * Yakuyomi：對開模式——切換「當前章」的配對位移（shift）並重建版面、保留當前頁。
     * 使用者按 shift 鈕觸發：當一個跨頁被配對邊界拆開時，位移一頁讓它對齊。
     */
    fun shiftCurrentChapter() {
        activity.runOnUiThread {
            if (destroyed || pager.adapter !== adapter) return@runOnUiThread
            val currentReaderPage = resolveAnchorPage(adapter.items.getOrNull(pager.currentItem))
            val chapterId = currentReaderPage?.chapter?.chapter?.id ?: return@runOnUiThread
            adapter.toggleShift(chapterId)
            scheduleFullPageRebuild()
        }
    }

    /**
     * Yakuyomi：對開模式 holder 偵測到本身是寬圖/跨頁的頁時呼叫（已在 UI thread）——標記為單獨佔整版、
     * 重建版面（重跑 pairItems，與 shift 同一條路徑＝單一真理來源）、並定位回「當前實際在看的頁或章節過渡」。
     * 回傳是否真的重配了（holder 據此：true＝你會被 recreate、不必顯示；false＝請 fallback 顯示）。
     */
    fun onFullPagesDetected(pages: List<ReaderPage>): Boolean {
        if (destroyed || pager.adapter !== adapter || lastSetChapters == null) return false
        var changed = false
        pages.forEach { if (adapter.markFullPage(it)) changed = true }
        if (pages.none { adapter.positionOf(it) != -1 }) return false
        if (!changed && !pendingFullPageRebuild && !awaitingIdleFullPageRebuild) return false
        scheduleFullPageRebuild()
        return true
    }

    private fun scheduleFullPageRebuild() {
        if (!pendingFullPageRebuild && !awaitingIdleFullPageRebuild) {
            pendingFullPageRebuild = true
            // 整個重配延後到下一個 message loop，脫離「holder 載入的 callstack」——在 ViewPager 正 populate 該 holder
            // 時同步 notifyDataSetChanged 會重入/被忽略，導致重建沒生效、舊併圖 holder 殘留（＝大圖仍被併的真因）。
            pager.post(fullPageRebuildRunnable)
        }
    }

    private fun rebuildForFullPages() {
        val chapters = lastSetChapters ?: return
        val selectedItem = adapter.items.getOrNull(pager.currentItem)
        val anchorPage = resolveAnchorPage(selectedItem)
        val forceTransition = config.alwaysShowChapterTransition || selectedItem is ChapterTransition

        pager.removeOnPageChangeListener(pagerListener)
        try {
            adapter.setChapters(chapters, forceTransition)
            rebindAdapter()
            restoreSelectedPosition(selectedItem, anchorPage, allowSwappedTransition = false)
        } finally {
            pager.addOnPageChangeListener(pagerListener)
        }
        onPageChange(pager.currentItem)
    }

    private fun rebindAdapter() {
        refreshingAdapter = true
        try {
            // 強制 ViewPager 丟棄所有舊 view 重建（set 同一實例不保證重建；與 shiftCurrentChapter 一致）。
            pager.adapter = null
            pager.adapter = adapter
        } finally {
            refreshingAdapter = false
        }
    }

    private fun restoreSelectedPosition(
        selectedItem: Any?,
        anchorPage: ReaderPage?,
        allowSwappedTransition: Boolean = true,
    ) {
        val pos = when {
            anchorPage != null -> adapter.positionOf(anchorPage)
            selectedItem is ChapterTransition ->
                adapter.positionOfTransition(selectedItem, allowSwapped = allowSwappedTransition)
            selectedItem != null -> adapter.positionOfItem(selectedItem)
            else -> -1
        }
        if (pos != -1) {
            pager.setCurrentItem(pos, false)
        }
    }

    fun onPageNotSplit(page: ReaderPage) {
        activity.runOnUiThread {
            if (destroyed || pager.adapter !== adapter) return@runOnUiThread
            if (adapter.onPageNotSplit(page) && itemToPage(adapter.items.getOrNull(pager.currentItem)) === page) {
                activity.viewModel.onPageConfirmedUnsplit(page)
            }
        }
    }

    fun onPageSplit(currentPage: ReaderPage, newPage: InsertPage) {
        activity.runOnUiThread {
            // Need to insert on UI thread else images will go blank
            adapter.onPageSplit(currentPage, newPage)
        }
    }
}
