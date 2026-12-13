package mihon.translation

import android.app.UiAutomation
import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.os.Build
import android.os.SystemClock
import android.util.Xml
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.SqlDriver
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Response
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
internal fun findVisibleNode(
    node: AccessibilityNodeInfo,
    matches: (AccessibilityNodeInfo) -> Boolean,
): AccessibilityNodeInfo? {
    if (node.isVisibleToUser && matches(node)) return AccessibilityNodeInfo.obtain(node)
    for (index in 0 until node.childCount) {
        val child = node.getChild(index) ?: continue
        try {
            findVisibleNode(child, matches)?.let { return it }
        } finally {
            child.recycle()
        }
    }
    return null
}

internal suspend fun removeLocalReaderFixtureRows(title: String, mangaId: Long?, chapterId: Long?) {
    if (mangaId == null) {
        check(chapterId == null)
        return
    }
    val chapters = Injekt.get<ChapterRepository>()
    val mangas = Injekt.get<MangaRepository>()
    val row = mangas.getMangaById(mangaId)
    check(row.source == LocalSource.ID && row.url == title)
    chapterId?.let { id ->
        check(chapters.getChapterById(id)?.mangaId == mangaId)
        chapters.removeChaptersWithIds(listOf(id))
        Injekt.get<TranslationManager>().forgetChapterOutputs(listOf(id))
    }
    val driver = Injekt.get<SqlDriver>()
    check(
        driver.execute(null, "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?", 3) {
            bindLong(0, mangaId)
            bindLong(1, LocalSource.ID)
            bindString(2, title)
        }.await() == 1L,
    )
    driver.notifyListeners("mangas", "chapters", "history")
    Injekt.get<TranslationCache>().invalidate(mangaId)
    check(mangas.getMangaByUrlAndSourceId(title, LocalSource.ID) == null)
}

internal fun showReaderPage(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
    scenario.onActivity { checkNotNull(it.viewModel.state.value.viewer).moveToPage(page) }
    waitForVisibleReaderPage(scenario, page)
}

internal fun waitForVisibleReaderPage(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
    waitForPageMenu(10_000) {
        var ready = false
        scenario.onActivity {
            val viewer = checkNotNull(it.viewModel.state.value.viewer).getView()
            val holder = viewTree(viewer).filterIsInstance<PagerPageHolder>()
                .firstOrNull { item -> item.page === page }
            val imageLoaded = holder?.let { item ->
                viewTree(item).any { view ->
                    when (view) {
                        is SubsamplingScaleImageView -> view.isReady && view.isImageLoaded
                        is PhotoView -> view.drawable is Animatable
                        else -> false
                    }
                }
            } == true
            val visible = Rect()
            ready = viewer.hasWindowFocus() && it.viewModel.state.value.dialog == null &&
                holder?.getGlobalVisibleRect(visible) == true && visible.width() >= viewer.width * 0.95f &&
                it.viewModel.state.value.currentPage == page.index + 1 &&
                imageLoaded
        }
        ready
    }
}

/** Wait for the previous dialog to release the reader window before injecting a new long press. */
internal fun openPageActions(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
    showReaderPage(scenario, page)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()
    val bounds = Rect()
    scenario.onActivity {
        val viewer = checkNotNull(it.viewModel.state.value.viewer).getView()
        check(viewer.getGlobalVisibleRect(bounds))
        val rootOrigin = IntArray(2)
        viewer.rootView.getLocationOnScreen(rootOrigin)
        bounds.offset(rootOrigin[0], rootOrigin[1])
    }
    val downTime = SystemClock.uptimeMillis()
    val down = MotionEvent.obtain(
        downTime,
        downTime,
        MotionEvent.ACTION_DOWN,
        bounds.exactCenterX(),
        bounds.exactCenterY(),
        0,
    )
    try {
        instrumentation.sendPointerSync(down)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
    } finally {
        down.recycle()
        val up = MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            MotionEvent.ACTION_UP,
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            0,
        )
        try {
            instrumentation.sendPointerSync(up)
        } finally {
            up.recycle()
        }
    }
    waitForPageMenu(10_000) {
        var matches = false
        scenario.onActivity {
            matches = (it.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)?.page === page
        }
        matches
    }
}

private fun viewTree(view: View): List<View> = buildList {
    add(view)
    if (view is ViewGroup) for (index in 0 until view.childCount) addAll(viewTree(view.getChildAt(index)))
}

private fun waitForPageMenu(timeout: Long, condition: () -> Boolean) {
    val deadline = SystemClock.elapsedRealtime() + timeout
    while (!condition()) {
        check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for the visible reader page or its menu" }
        SystemClock.sleep(50)
    }
}

/** Inspect/click a real Compose action by localized label; never fall back to a ViewModel callback. */
@Suppress("DEPRECATION")
internal fun checkOnlineReaderAction(
    packageName: String,
    expectedLabel: String,
    forbiddenLabel: String?,
    click: Boolean,
    longClick: Boolean = false,
    beforeClick: () -> Unit = {},
) {
    fun exactLabel(node: AccessibilityNodeInfo, label: String) =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    fun clickClickableParent(node: AccessibilityNodeInfo): Boolean {
        var candidate: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        try {
            while (candidate != null) {
                val current = candidate
                val actionable = if (longClick) current.isLongClickable else current.isClickable
                if (current.isEnabled && actionable && current.isVisibleToUser) {
                    beforeClick()
                    val action = if (longClick) {
                        AccessibilityNodeInfo.ACTION_LONG_CLICK
                    } else {
                        AccessibilityNodeInfo.ACTION_CLICK
                    }
                    return current.performAction(action)
                }
                candidate = current.parent
                current.recycle()
            }
            return false
        } finally {
            candidate?.recycle()
        }
    }

    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val readerWindows = mutableSetOf<Int>()
    instrumentation.runOnMainSync {
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ReaderActivity>()
            .forEach {
                val node = it.window.decorView.createAccessibilityNodeInfo()
                readerWindows += node.windowId
                node.recycle()
            }
    }
    val deadline = SystemClock.elapsedRealtime() + 10000
    var nextScroll = 0L
    var sawUnclickableMatch = false
    while (SystemClock.elapsedRealtime() < deadline) {
        val roots = accessibilityRoots(instrumentation.uiAutomation)
        try {
            for (root in roots) {
                if (root.packageName?.toString() != packageName) continue
                val expected = findVisibleNode(root) { exactLabel(it, expectedLabel) }
                if (expected != null) {
                    try {
                        val forbidden = forbiddenLabel?.let { label -> findVisibleNode(root) { exactLabel(it, label) } }
                        try {
                            check(forbidden == null) { "Start and stop actions must be mutually exclusive" }
                        } finally {
                            forbidden?.recycle()
                        }
                        if (!click) {
                            beforeClick()
                            return
                        }
                        if (clickClickableParent(expected)) return
                        sawUnclickableMatch = true
                    } finally {
                        expected.recycle()
                    }
                }
            }
            // A menu can appear in a second window. Scrolling the reader while waiting turns the page.
            if (SystemClock.elapsedRealtime() >= nextScroll) {
                for (root in roots) {
                    if (root.packageName?.toString() != packageName || root.windowId in readerWindows) continue
                    val scrollable = findVisibleNode(root) { it.isEnabled && it.isScrollable } ?: continue
                    try {
                        if (scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
                    } finally {
                        scrollable.recycle()
                    }
                }
                nextScroll = SystemClock.elapsedRealtime() + 700
            }
        } finally {
            roots.forEach(AccessibilityNodeInfo::recycle)
        }
        SystemClock.sleep(100)
    }
    if (sawUnclickableMatch) throw IllegalStateException("Visible reader action was not clickable")
    error("Reader dialog did not expose the expected action: $expectedLabel")
}

@Suppress("DEPRECATION")
internal fun visibleReaderLabel(label: String): Boolean? {
    fun contains(node: AccessibilityNodeInfo): Boolean {
        if (node.isVisibleToUser &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label)
        ) {
            return true
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                if (contains(child)) return true
            } finally {
                child.recycle()
            }
        }
        return false
    }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
    return try {
        if (root.packageName?.toString() != instrumentation.targetContext.packageName) null else contains(root)
    } finally {
        root.recycle()
    }
}

/**
 * Compose sheets (AdaptiveSheet, OrientationSelectDialog, the reader settings and chapter lists) are
 * separate windows, so rootInActiveWindow alone cannot see their controls.
 */
internal fun accessibilityRoots(automation: UiAutomation): List<AccessibilityNodeInfo> {
    if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
    val roots = mutableListOf<AccessibilityNodeInfo>()
    automation.rootInActiveWindow?.let(roots::add)
    for (window in automation.windows) {
        window.root?.let(roots::add)
        window.recycle()
    }
    return roots
}

/** Test-only source: no Hitomi requests and no replacement of the configured translation server. */
internal class OnlineReaderFixtureServer(
    private val pages: List<ByteArray>,
    private val stablePageIdentity: Boolean = false,
    private val htmlPages: Map<String, String> = emptyMap(),
) : Closeable {
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "online-reader-fixture-http").apply { isDaemon = true }
    }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val releaseImages = CountDownLatch(1)
    val heldImageRequest = CountDownLatch(1)
    val requests = CopyOnWriteArrayList<String>()
    val imageBodyOverrides = ConcurrentHashMap<Int, ByteArray>()
    val unavailablePaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    var holdImages = false

    @Volatile
    private var closed = false

    @Volatile
    var failure: Throwable? = null
        private set

    val baseUrl = "http://127.0.0.1:${socket.localPort}"
    val source = object : HttpSource() {
        override val name = "Online reader synthetic fixture ${System.nanoTime()}"
        override val lang = "ja"
        override val supportsLatest = false
        override val baseUrl = this@OnlineReaderFixtureServer.baseUrl

        override fun pageListParse(response: Response): List<Page> {
            val paths = JSONArray(response.body.string())
            // Downloader legitimately reuses ChapterCache images by image URL. Distinct URLs per
            // page-list response force this test through its real HTTP download path as well.
            val fetch = System.nanoTime()
            return (0 until paths.length()).map { index ->
                val imageUrl = baseUrl + paths.getString(index) + "?fetch=$fetch"
                Page(index, if (stablePageIdentity) baseUrl + paths.getString(index) else imageUrl, imageUrl)
            }
        }
    }

    private val acceptor = Thread({
        try {
            while (!closed) {
                val client = socket.accept()
                clients += client
                workers.execute { serve(client) }
            }
        } catch (error: Exception) {
            if (!closed) failure = error
        }
    }, "online-reader-fixture-accept").apply {
        isDaemon = true
        start()
    }

    private fun serve(client: Socket) {
        try {
            client.use {
                it.soTimeout = 30000
                val input = it.getInputStream().bufferedReader(Charsets.US_ASCII)
                val request = checkNotNull(input.readLine()).split(' ')
                check(request.size >= 2 && request[0] == "GET")
                var headers = 0
                while (true) {
                    val line = checkNotNull(input.readLine())
                    if (line.isEmpty()) break
                    check(++headers <= 100 && line.length <= 8192)
                }
                val path = request[1].substringBefore('?')
                requests += path
                if (path in unavailablePaths) {
                    // Allow a chapter or image to recover between real HTTP requests.
                    it.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n" +
                                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
                                )
                                .toByteArray(Charsets.US_ASCII),
                        )
                        flush()
                    }
                    return
                }
                val imageIndex = Regex("/image/([1-9][0-9]*)\\.png").matchEntire(path)
                    ?.groupValues?.get(1)?.toIntOrNull()?.minus(1)
                    ?.takeIf { index -> index in pages.indices }
                val body: ByteArray
                val type: String
                val html = htmlPages[path]
                if (html != null) {
                    body = html.toByteArray(Charsets.UTF_8)
                    type = "text/html; charset=utf-8"
                } else if (path == "/chapter" || path == "/chapter-b") {
                    body = JSONArray(pages.indices.map { index -> "/image/${index + 1}.png" })
                        .toString().toByteArray()
                    type = "application/json"
                } else {
                    check(imageIndex != null) { "Unexpected fixture route" }
                    if (holdImages) {
                        heldImageRequest.countDown()
                        check(releaseImages.await(45, TimeUnit.SECONDS)) { "Download observation gate timed out" }
                    }
                    body = imageBodyOverrides[imageIndex] ?: pages[imageIndex]
                    type = "image/png"
                }
                it.getOutputStream().apply {
                    write(
                        (
                            "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                                "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII),
                    )
                    write(body)
                    flush()
                }
            }
        } catch (error: Exception) {
            if (!closed) failure = error
        } finally {
            clients -= client
        }
    }

    fun releaseDownload() = releaseImages.countDown()

    override fun close() {
        closed = true
        releaseDownload()
        socket.close()
        clients.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        acceptor.join(3000)
        check(workers.awaitTermination(3, TimeUnit.SECONDS)) { "Fixture HTTP workers did not stop" }
    }
}

/** Register exactly one test source; never replace or restore other sources' maps. */
internal class OnlineReaderSourceRegistration(manager: SourceManager, private val source: Source) : Closeable {
    @Suppress("UNCHECKED_CAST")
    private val map = manager.javaClass.getDeclaredField("sourcesMapFlow").let { field ->
        field.isAccessible = true
        field.get(manager) as MutableStateFlow<ConcurrentHashMap<Long, Source>>
    }

    init {
        map.update { old ->
            check(!old.containsKey(source.id)) { "Fixture source ID collision" }
            ConcurrentHashMap(old).apply { put(source.id, source) }
        }
        check(manager.get(source.id) === source)
    }

    override fun close() {
        map.update { old ->
            ConcurrentHashMap(old).apply { if (get(source.id) === source) remove(source.id) }
        }
        check(map.value[source.id] !== source)
    }
}

/** Presence-aware restoration plus a disk barrier, including integer and set preferences. */
internal class OnlineReaderSettings(private val context: Context) : Closeable {
    private val restores = linkedMapOf<String, () -> Unit>()
    private val verifies = mutableListOf<() -> Unit>()

    fun <T> set(preference: Preference<T>, value: T) {
        if (preference.key() !in restores) {
            val existed = preference.isSet()
            val previous = preference.get()
            restores[preference.key()] = { if (existed) preference.set(previous) else preference.delete() }
            verifies += { check(preference.isSet() == existed && preference.get() == previous) }
        }
        preference.set(value)
    }

    override fun close() {
        val failures = mutableListOf<Throwable>()
        fun attempt(label: String, block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
                failures += AssertionError(label) // Never expose preference values or credentials.
            }
        }
        restores.entries.toList().asReversed().forEach { (key, restore) -> attempt("Restore $key", restore) }
        val shared = PreferenceManager.getDefaultSharedPreferences(context)
        attempt("Preference disk barrier") { check(shared.edit().commit()) }
        verifies.forEachIndexed { index, verify -> attempt("Preference assertion $index", verify) }
        attempt("Persisted settings differ from restored values") {
            val expected = shared.all.filterKeys { it in restores }
            val actual = mutableMapOf<String, Any>()
            File(context.applicationInfo.dataDir, "shared_prefs/${context.packageName}_preferences.xml")
                .inputStream().use { input ->
                    val parser = Xml.newPullParser().apply { setInput(input, "UTF-8") }
                    while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == XmlPullParser.START_TAG) {
                            val key = parser.getAttributeValue(null, "name")
                            if (key in restores) {
                                actual[checkNotNull(key)] = when (parser.name) {
                                    "string" -> parser.nextText()
                                    "boolean" -> parser.getAttributeValue(null, "value").toBooleanStrict()
                                    "int" -> parser.getAttributeValue(null, "value").toInt()
                                    "set" -> buildSet {
                                        val depth = parser.depth
                                        while (parser.next() != XmlPullParser.END_DOCUMENT) {
                                            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) {
                                                break
                                            }
                                            if (parser.eventType == XmlPullParser.START_TAG &&
                                                parser.name == "string"
                                            ) {
                                                add(parser.nextText())
                                            }
                                        }
                                    }
                                    else -> error("Unexpected preference type")
                                }
                            }
                        }
                        parser.next()
                    }
                }
            check(expected == actual)
        }
        if (failures.isNotEmpty()) {
            throw AssertionError("Online reader preference cleanup failed").apply { failures.forEach(::addSuppressed) }
        }
    }
}
