package mihon.translation

import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toWebLinkShareIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class ShareChooserGrantTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun webLinkStillSharesAsText() {
        val url = "https://example.invalid/fixture"
        val chooser = Uri.parse(url).toShareIntent(context, type = "text/plain")
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull(chooser.clipData)
        assertEquals(0, chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(url, send.getStringExtra(Intent.EXTRA_TEXT))
        assertTrue(!send.hasExtra(Intent.EXTRA_STREAM))
        assertNull(send.clipData)
        assertEquals(0, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test
    fun webLinkShareHelperStripsGrantsAndRejectsNonWebSchemes() {
        val url = "https://example.invalid/chapter/1"
        val chooser = checkNotNull(url.toWebLinkShareIntent(context))
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertNull(chooser.clipData)
        assertEquals(0, chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(url, send.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(send.clipData)
        assertEquals(0, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val ownProviderUrl = "content://${context.packageName}.provider/cache_files/share-fixture.png"
        assertNull(ownProviderUrl.toWebLinkShareIntent(context))
        assertNull("file:///data/local/tmp/share-fixture.png".toWebLinkShareIntent(context))
        assertNull("javascript:alert(1)".toWebLinkShareIntent(context))
    }

    @Test
    fun imageChooserRetainsReadGrantAndPageMessage() {
        val uri = File(context.cacheDir, "share-fixture.png").getUriCompat(context)
        val chooser = uri.toShareIntent(context, message = "fixture page")
        val send = assertReadGrant(chooser, listOf(uri))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/*", send.type)
        assertEquals("fixture page", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(uri, IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
    }

    @Test
    fun sensitivePrivateSubdirectoryShareStripsGrantsAndStream() {
        val sensitivePaths = listOf(
            "translation/manga.glossary.json",
            "exts/ext.apk",
            "models/model.param",
        )
        for (relativePath in sensitivePaths) {
            val uri = File(context.filesDir, relativePath).getUriCompat(context)
            val chooser = uri.toShareIntent(context, type = "application/octet-stream", message = "fixture")
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(chooser.clipData)
            assertEquals(0, chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertTrue(!send.hasExtra(Intent.EXTRA_STREAM))
            assertTrue(!send.hasExtra(Intent.EXTRA_TEXT))
            assertNull(send.clipData)
            assertEquals(0, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun diagnosticChooserRetainsReadGrantsForBothAttachments() {
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        val root = Files.createTempDirectory(context.filesDir.toPath(), "chooser-test-").toFile()
        try {
            root.getUriCompat(context)
            lateinit var chooser: Intent
            val isolated = object : ContextWrapper(context) {
                override fun getFilesDir() = root
                override fun startActivity(intent: Intent) {
                    chooser = intent
                }
            }
            val dir = File(root, "diagnostics").apply { check(mkdir()) }
            File(dir, "yakuyomi-trace.log").writeText("fixture")
            val crash = File(dir, "native-crash-fixture.pb").apply { writeBytes(byteArrayOf(1, 2)) }
            assertTrue(TraceLog.shareLog(isolated))
            val uris = listOf(File(dir, "yakuyomi-trace-share.log").getUriCompat(context), crash.getUriCompat(context))
            val send = assertReadGrant(chooser, uris)
            assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
            assertEquals(uris, IntentCompat.getParcelableArrayListExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        } finally {
            check(root.deleteRecursively())
        }
    }

    private fun assertReadGrant(chooser: Intent, uris: List<Uri>): Intent {
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
        for (intent in listOf(send, chooser)) {
            val clip = checkNotNull(intent.clipData)
            assertEquals(uris, (0 until clip.itemCount).map { clip.getItemAt(it).uri })
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertTrue(
                "Missing read grant on ${intent.action}",
                intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
            )
        }
        return send
    }
}
