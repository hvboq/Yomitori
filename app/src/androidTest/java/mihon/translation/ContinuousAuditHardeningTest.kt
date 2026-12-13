package mihon.translation

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.presentation.browse.components.BrowseSourceFloatingBall
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import li.joye.yakuyomi.engine.CsegPost
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.YoloSegPost
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.ZipWriter
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.util.system.ImageUtil
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Device-side ART/JNI/Compose regression suite for the continuous debugging hardening wave.
 */
@RunWith(AndroidJUnit4::class)
class ContinuousAuditHardeningTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test
    fun zipWriterDoubleCloseEmptyArchiveAndDotEntryHardening() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "continuous-archive-").toFile()
        try {
            val payload = ByteArray(48 * 1024) { idx -> (idx * 31 + 7).toByte() }
            val sourcePage = File(root, "001.bin").apply { writeBytes(payload) }
            val archiveFile = File(root, "multi.cbz")
            val archiveUni = checkNotNull(UniFile.fromFile(archiveFile))
            val pageUni = checkNotNull(UniFile.fromFile(sourcePage))

            val writer = ZipWriter(context, archiveUni)
            writer.write(pageUni)
            writer.close()
            writer.close()

            archiveUni.archiveReader(context).use { reader ->
                val actual = checkNotNull(reader.getInputStream("001.bin")).use { it.readBytes() }
                assertArrayEquals(sha256(payload), sha256(actual))
            }

            val emptyFile = File(root, "empty.cbz").apply { createNewFile() }
            val emptyPfd = ParcelFileDescriptor.open(emptyFile, ParcelFileDescriptor.MODE_READ_ONLY)
            assertThrows(IOException::class.java) {
                ArchiveReader(emptyPfd)
            }
            assertFalse(
                "Failed ArchiveReader construction must close ParcelFileDescriptor",
                emptyPfd.fileDescriptor.valid(),
            )

            assertTrue(ArchiveEntry("._001.png", isFile = true).isTranslationMaterial())
            assertTrue(ArchiveEntry(".yakuyomi_backup.png", isFile = true).isTranslationMaterial())
            assertTrue(ArchiveEntry("__MACOSX/._001.png", isFile = true).isTranslationMaterial())
            assertTrue(ArchiveEntry("chapter/.yakuyomi/001.orig.png", isFile = true).isTranslationMaterial())
            assertFalse(ArchiveEntry("001.png", isFile = true).isTranslationMaterial())
            assertFalse(ArchiveEntry("./001.png", isFile = true).isTranslationMaterial())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun epubLexicalResolutionSkipsAndroidSymlinksAndUnusableCoverFallback() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "continuous-epub-").toFile()
        try {
            val epubFile = File(root, "lexical.epub")
            val validPng = failureEncoded(Color.BLUE)
            val opf = """
                <package><manifest>
                  <item id="p1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
                  <item id="p2" href="text/p2.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="p1"/><itemref idref="p2"/></spine></package>
            """.trimIndent()
            ZipOutputStream(epubFile.outputStream()).use { zip ->
                fun put(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                put(
                    "META-INF/container.xml",
                    """<container><rootfile full-path="/etc/content.opf"/></container>""".toByteArray(),
                )
                put("etc/content.opf", opf.toByteArray())
                put(
                    "etc/text/p1.xhtml",
                    """<html><body><img src="/etc/img/missing.png"/><img src="../img/not_image.svg"/></body></html>"""
                        .toByteArray(),
                )
                put(
                    "etc/text/p2.xhtml",
                    """<html><body><img src="/etc/img/../../etc/img/002.png"/></body></html>""".toByteArray(),
                )
                put("etc/img/not_image.svg", "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray())
                put("etc/img/002.png", validPng)
            }

            checkNotNull(UniFile.fromFile(epubFile)).epubReader(context).use { epub ->
                assertEquals("etc/content.opf", epub.getPackageHref())
                assertEquals(
                    listOf("etc/img/missing.png", "etc/img/not_image.svg", "etc/img/002.png"),
                    epub.getImagesFromPages(),
                )
                val coverPath = epub.getCoverImagePath { path ->
                    epub.getInputStream(path)?.use { ImageUtil.findImageType(it) } != null
                }
                assertEquals("etc/img/002.png", coverPath)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @OptIn(InternalEngineApi::class)
    @Test
    fun charSegAndNativeDbnetSentinelsHandleExtremeInputsSafely() {
        val tall = IntArray(1 * 2000) { Color.WHITE }
        val wide = IntArray(2000 * 1) { Color.WHITE }
        val csegTall = CsegPost.preprocess(tall, 1, 2000)
        assertTrue(csegTall.nw >= 1 && csegTall.nh >= 1)
        assertEquals(2000, CsegPost.unionMask(CsegPost.allocOutputs(), csegTall.nw, csegTall.nh, 1, 2000).size)

        val yoloWide = YoloSegPost.preprocess(wide, 2000, 1)
        assertTrue(yoloWide.nw >= 1 && yoloWide.nh >= 1)
        val yoloOut = YoloSegPost.allocOutputs()
        assertEquals(2000, YoloSegPost.unionMask(yoloOut[0], yoloOut[1], yoloWide, 2000, 1).size)

        assertTrue(NcnnBackend.available)
        val nullHandleRc = NcnnBackend.detectDbnet(0L, FloatArray(12), 2, 2, FloatArray(8), FloatArray(4))
        assertEquals(-1, nullHandleRc)
    }

    @Test
    fun imageSaverPreservesExtensionOnLongKoreanTitleAndCompositesCoverOnWhite() {
        val saver = ImageSaver(context)
        val pngBytes = failureEncoded(Color.GREEN)
        val longTitle = "가".repeat(100)
        val beforeCacheDirs = context.cacheImageDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        try {
            val pageUri = saver.save(
                Image.Page(
                    inputStream = { ByteArrayInputStream(pngBytes) },
                    name = longTitle,
                    location = Location.Cache,
                ),
            )
            val savedName = checkNotNull(pageUri.lastPathSegment)
            assertTrue("Expected .png extension on $savedName", savedName.endsWith(".png"))
            assertTrue(savedName.toByteArray(Charsets.UTF_8).size <= 240)
            context.contentResolver.openInputStream(pageUri)!!.use {
                assertArrayEquals(pngBytes, it.readBytes())
            }

            val alphaBitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.TRANSPARENT)
                setPixel(4, 4, Color.RED)
            }
            try {
                val coverUri = saver.save(
                    Image.Cover(
                        bitmap = alphaBitmap,
                        name = "cover_${"나".repeat(90)}",
                        location = Location.Cache,
                    ),
                )
                assertFalse("Caller bitmap must stay unrecycled", alphaBitmap.isRecycled)
                val coverName = checkNotNull(coverUri.lastPathSegment)
                assertTrue("Expected .jpg extension on $coverName", coverName.endsWith(".jpg"))
                assertTrue(coverName.toByteArray(Charsets.UTF_8).size <= 240)
                val decoded = context.contentResolver.openInputStream(coverUri)!!.use {
                    BitmapFactory.decodeStream(it)!!
                }
                try {
                    val corner = decoded.getPixel(0, 0)
                    assertTrue(
                        "Transparent cover corner must composite white, got #${Integer.toHexString(corner)}",
                        Color.red(corner) >= 250 && Color.green(corner) >= 250 && Color.blue(corner) >= 250,
                    )
                } finally {
                    decoded.recycle()
                }
                val hwBitmap = alphaBitmap.copy(Bitmap.Config.HARDWARE, false)
                if (hwBitmap != null) {
                    try {
                        val hwCoverUri = saver.save(
                            Image.Cover(
                                bitmap = hwBitmap,
                                name = "cover_hw_${"다".repeat(20)}",
                                location = Location.Cache,
                            ),
                        )
                        assertFalse("Caller hardware bitmap must stay unrecycled", hwBitmap.isRecycled)
                        val hwDecoded = context.contentResolver.openInputStream(hwCoverUri)!!.use {
                            BitmapFactory.decodeStream(it)!!
                        }
                        try {
                            val hwCorner = hwDecoded.getPixel(0, 0)
                            assertTrue(
                                "Transparent hardware cover corner must composite white, got #${Integer.toHexString(
                                    hwCorner,
                                )}",
                                Color.red(hwCorner) >= 250 && Color.green(hwCorner) >= 250 &&
                                    Color.blue(hwCorner) >= 250,
                            )
                        } finally {
                            hwDecoded.recycle()
                        }
                    } finally {
                        if (!hwBitmap.isRecycled) hwBitmap.recycle()
                    }
                }
            } finally {
                if (!alphaBitmap.isRecycled) alphaBitmap.recycle()
            }
        } finally {
            context.cacheImageDir.listFiles()?.forEach { entry ->
                if (entry.name !in beforeCacheDirs) entry.deleteRecursively()
            }
        }
    }

    @Test
    fun searchWidgetsPreserveImeCompositionDuringAsyncStateFlowLag() {
        for (floating in listOf(false, true)) {
            verifyImeCompositionAcrossLag(floating)
        }
    }

    private fun verifyImeCompositionAcrossLag(floating: Boolean) {
        val queryFlow = MutableStateFlow("artist:")
        var selectionState by mutableStateOf(TextRange("artist:".length))
        val inputRef = AtomicReference<InputConnection?>()
        var latestQuery by mutableStateOf("artist:")
        val automation = instrumentation.uiAutomation
        val originalFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    activity.ready = true
                    activity.setContent {
                        val collectedQuery by queryFlow.collectAsState()
                        InterceptPlatformTextInput(
                            interceptor = { request, _ ->
                                val connection = request.createInputConnection(EditorInfo())
                                inputRef.set(connection)
                                try {
                                    awaitCancellation()
                                } finally {
                                    inputRef.compareAndSet(connection, null)
                                    connection.closeConnection()
                                }
                            },
                        ) {
                            MaterialTheme {
                                Surface(modifier = Modifier.fillMaxSize()) {
                                    Column {
                                        if (floating) {
                                            BrowseSourceFloatingBall(
                                                expanded = true,
                                                onBallClick = {},
                                                focusRequester = remember { FocusRequester() },
                                                searchQuery = collectedQuery,
                                                onSearchQueryChange = { updated ->
                                                    latestQuery = updated.orEmpty()
                                                },
                                                onSubmitSearch = {},
                                                onClearSearch = {},
                                                hasActiveFilters = false,
                                                onClickFilter = {},
                                                isSnapshot = false,
                                                onFetchDetails = {},
                                                fetchRunning = false,
                                                tapMenuItems = emptyList(),
                                                longPressMenuItems = emptyList(),
                                                menuExpanded = false,
                                                onMenuExpandedChange = {},
                                                searchSelection = selectionState,
                                                onSearchSelectionChange = { selectionState = it },
                                            )
                                        } else {
                                            SearchToolbar(
                                                searchQuery = collectedQuery,
                                                onChangeSearchQuery = { updated ->
                                                    latestQuery = updated.orEmpty()
                                                },
                                                onSearch = {},
                                                searchSelection = selectionState,
                                                onSearchSelectionChange = { selectionState = it },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                instrumentation.waitForIdleSync()

                fun findEditableNode(): AccessibilityNodeInfo? {
                    if (Build.VERSION.SDK_INT >= 33) automation.clearCache()
                    fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                        if (!node.refresh()) return null
                        if (node.isEditable && node.isVisibleToUser) {
                            return AccessibilityNodeInfo.obtain(node)
                        }
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            try {
                                visit(child)?.let { return it }
                            } finally {
                                child.recycle()
                            }
                        }
                        return null
                    }
                    val roots = mutableListOf<AccessibilityNodeInfo>()
                    automation.rootInActiveWindow?.let(roots::add)
                    for (window in automation.windows) {
                        window.root?.let(roots::add)
                        window.recycle()
                    }
                    return try {
                        roots.firstNotNullOfOrNull { root ->
                            if (root.packageName?.toString() == context.packageName) visit(root) else null
                        }
                    } finally {
                        roots.forEach(AccessibilityNodeInfo::recycle)
                    }
                }

                var editor: AccessibilityNodeInfo? = null
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    editor = findEditableNode()
                    if (editor != null) break
                    SystemClock.sleep(50)
                }
                val foundEditor = checkNotNull(editor) { "Editor node missing for floating=$floating" }
                try {
                    assertTrue(foundEditor.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
                    assertTrue(foundEditor.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                } finally {
                    foundEditor.recycle()
                }

                val icDeadline = SystemClock.elapsedRealtime() + 5_000
                while (inputRef.get() == null && SystemClock.elapsedRealtime() < icDeadline) {
                    instrumentation.waitForIdleSync()
                }
                val input = checkNotNull(inputRef.get()) { "InputConnection missing for floating=$floating" }
                try {
                    // Start Korean composition: "artist:ㅎ" while collectedQuery still holds "artist:".
                    onMain {
                        assertTrue(input.setComposingText("ㅎ", 1))
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals("artist:ㅎ", latestQuery)

                    // Catch up StateFlow, then update the same Hangul composing syllable to "하".
                    onMain { queryFlow.value = latestQuery }
                    instrumentation.waitForIdleSync()
                    onMain {
                        assertTrue(input.setComposingText("하", 1))
                        assertTrue(input.finishComposingText())
                    }
                    instrumentation.waitForIdleSync()
                    onMain { queryFlow.value = latestQuery }
                    instrumentation.waitForIdleSync()
                    assertEquals(
                        "IME composing syllable must not duplicate or revert on floating=$floating",
                        "artist:하",
                        latestQuery,
                    )
                } finally {
                    onMain { input.closeConnection() }
                }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
        }
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
