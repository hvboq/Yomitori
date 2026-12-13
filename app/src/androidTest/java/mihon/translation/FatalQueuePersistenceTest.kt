package mihon.translation

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Fixed-only persistence regressions; scripted Error, actual SharedPreferences and public queue. */
@RunWith(AndroidJUnit4::class)
class FatalQueuePersistenceTest {
    @Test(timeout = 120_000)
    fun fatalQueueFlushFinishesBeforeTheOriginalErrorReachesItsScopeHandler(): Unit = runBlocking {
        queuePersistenceCase("fatalQueueFlushFinishesBeforeTheOriginalErrorReachesItsScopeHandler", false)
    }

    @Test(timeout = 120_000)
    fun fatalQueueFlushFailureIsSuppressedWithoutReplacingTheOriginalError(): Unit = runBlocking {
        queuePersistenceCase("fatalQueueFlushFailureIsSuppressedWithoutReplacingTheOriginalError", true)
    }
}

private suspend fun queuePersistenceCase(method: String, returnFalseAfterCommit: Boolean) {
    val report = JSONObject().put("schemaVersion", 1).put("method", method).put("fixedOnlyRegression", true)
        .put("actualManagerPublicRoute", true).put("nativeForward", false).put("http", false)
        .put("actualOutOfMemoryAllocation", false).put("fixtureCleanupPassed", false)
    var failure: Throwable? = null
    try {
        withTranslationFailureFixture(onClosed = { report.put("fixtureCleanupPassed", true) }) { f ->
            f.settings.set(f.preferences.provider, "custom")
            f.settings.set(f.preferences.apiBase, "http://127.0.0.1:1/v1/")
            f.settings.set(f.preferences.model, "neutral-fatal-flush-fixture")
            runFatalQueuePersistence(f, returnFalseAfterCommit, report)
        }
    } catch (error: Throwable) {
        failure = error
    } finally {
        report.put("terminal", true).put("passed", failure == null)
        failure?.let { report.put("failureClass", it.javaClass.simpleName) }
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("fatalQueuePersistenceEvidence", report.toString()) },
        )
    }
    failure?.let { throw it }
}

private suspend fun runFatalQueuePersistence(
    f: TranslationFailureFixture,
    returnFalseAfterCommit: Boolean,
    report: JSONObject,
) {
    f.joinDrain()
    val fatal = OutOfMemoryError("Synthetic fatal flush failure without a large allocation")
    val events = CopyOnWriteArrayList<String>()
    val preferencesField = failureField(f.store, "preferences")
    val originalPreferences = preferencesField.get(f.store) as SharedPreferences
    val observer = FatalCommitObserver(originalPreferences, returnFalseAfterCommit, events) { ownFatalXmlMatches(f) }
    val scopeField = failureField(f.manager, "scope")
    val originalScope = scopeField.get(f.manager) as CoroutineScope
    val owner = SupervisorJob()
    val captured = CompletableDeferred<Throwable>()
    var commitFinishedAtHandler = false
    var diskProvedAtHandler = false
    val scope = CoroutineScope(
        owner + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            commitFinishedAtHandler = observer.completedCommits.get() == 1
            diskProvedAtHandler = observer.ownXmlMatched
            events += "handler"
            captured.complete(error)
        },
    )
    val calls = AtomicInteger()
    val borrowed = CopyOnWriteArrayList<Bitmap>()
    val engine = object : TranslationEngine {
        override val translationContext = failureContext
        override suspend fun translatePage(page: Bitmap): PageResult {
            calls.incrementAndGet()
            borrowed += page
            throw fatal
        }
        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult = translatePage(original)
        override fun warmUp() = error("Native warmup is forbidden in the flush fixture")
        override fun close() = Unit
    }
    check(requireNotNull(originalScope.coroutineContext[Job]).isActive)
    preferencesField.set(f.store, observer)
    scopeField.set(f.manager, scope)
    try {
        f.installAndRun(engine) { f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD) }
        val reachedHandler = withTimeout(15_000) { captured.await() }
        withTimeout(15_000) {
            while (owner.children.any()) owner.children.toList().joinAll()
        }
        f.joinDrain()
        val row = f.manager.queueState.value.single()
        val saved = f.store.restore().single()
        f.assertOriginalAndPartialPreserved()
        val inFlight = (failureField(f.service, "inFlight").get(f.service) as AtomicInteger).get()
        val commitIndex = events.indexOf("commit-finished")
        val handlerIndex = events.indexOf("handler")
        report.put("engineCalls", calls.get()).put("sameFatalCaptured", reachedHandler === fatal)
            .put("commitCalls", observer.commitCalls.get())
            .put("completedActualCommits", observer.completedCommits.get())
            .put("actualCommitSucceeded", observer.actualCommitSucceeded).put("emptyCommitEditor", observer.emptyEditor)
            .put("commitFinishedAtHandler", commitFinishedAtHandler).put("ownedXmlProvedAtHandler", diskProvedAtHandler)
            .put("commitFinishedBeforeHandler", commitIndex >= 0 && commitIndex < handlerIndex)
            .put("falseCommitReturnInjected", returnFalseAfterCommit).put("suppressedCount", fatal.suppressed.size)
            .put("poolPaused", f.manager.isTranslatePaused.value).put("persistedPoolPaused", f.store.restorePaused())
            .put("rowError", row.status == TranslationItem.Status.ERROR).put("persistedRowError", saved.errored)
            .put("inFlightAfter", inFlight).put("busyAfter", TranslationBusy.active.value)
            .put("borrowedBitmapsReleased", borrowed.all { it.isRecycled })
        assertSame("FATAL_FLUSH_ORIGINAL_ERROR_REACHES_HANDLER", fatal, reachedHandler)
        assertEquals("FATAL_FLUSH_EXACT_ONE_ENGINE_CALL", 1, calls.get())
        assertEquals("FATAL_FLUSH_EXACT_ONE_COMMIT_CALL", 1, observer.commitCalls.get())
        assertEquals("FATAL_FLUSH_ACTUAL_COMMIT_COMPLETED", 1, observer.completedCommits.get())
        assertTrue("FATAL_FLUSH_ACTUAL_DELEGATE_COMMIT_SUCCEEDED", observer.actualCommitSucceeded)
        assertTrue("FATAL_FLUSH_EMPTY_EDITOR_BARRIER", observer.emptyEditor)
        assertTrue("FATAL_FLUSH_FINISHED_BEFORE_SCOPE_HANDLER", commitFinishedAtHandler && commitIndex < handlerIndex)
        assertTrue("FATAL_FLUSH_OWN_XML_VISIBLE_AT_COMMIT", diskProvedAtHandler)
        assertTrue("FATAL_FLUSH_FAILED_POOL_PAUSED", f.manager.isTranslatePaused.value && f.store.restorePaused())
        assertEquals("FATAL_FLUSH_CURRENT_ROW_ERROR", TranslationItem.Status.ERROR, row.status)
        assertTrue("FATAL_FLUSH_CURRENT_ROW_ERROR_PERSISTED", saved.errored)
        assertEquals("FATAL_FLUSH_SAFE_FAILURE_CODE", TranslationFailureCode.UNKNOWN, saved.failureCode)
        assertEquals("FATAL_FLUSH_NO_INFERENCE_LEFT", 0, inFlight)
        assertEquals("FATAL_FLUSH_NO_BUSY_WORK_LEFT", 0, TranslationBusy.active.value)
        assertTrue("FATAL_FLUSH_BORROWED_BITMAPS_RELEASED", borrowed.isNotEmpty() && borrowed.all { it.isRecycled })
        assertEquals("FATAL_FLUSH_SECONDARY_COUNT", if (returnFalseAfterCommit) 1 else 0, fatal.suppressed.size)
        if (returnFalseAfterCommit) {
            assertTrue("FATAL_FLUSH_SECONDARY_REMAINS_AN_EXCEPTION", fatal.suppressed.single() is Exception)
        }
    } finally {
        withContext(NonCancellable) {
            try {
                withTimeout(15_000) { owner.cancelAndJoin() }
            } finally {
                check(preferencesField.get(f.store) === observer && scopeField.get(f.manager) === scope)
                preferencesField.set(f.store, originalPreferences)
                scopeField.set(f.manager, originalScope)
            }
        }
    }
}

private class FatalCommitObserver(
    private val original: SharedPreferences,
    private val returnFalseAfterCommit: Boolean,
    private val events: MutableList<String>,
    private val inspectOwnXml: () -> Boolean,
) : SharedPreferences by original {
    val commitCalls = AtomicInteger()
    val completedCommits = AtomicInteger()

    @Volatile
    var actualCommitSucceeded = false

    @Volatile
    var ownXmlMatched = false

    @Volatile
    var emptyEditor = false

    override fun edit(): SharedPreferences.Editor {
        val editor = original.edit()
        var modified = false
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, arguments ->
            if (method.name == "commit") {
                commitCalls.incrementAndGet()
                emptyEditor = !modified
                actualCommitSucceeded = editor.commit()
                ownXmlMatched = actualCommitSucceeded && inspectOwnXml()
                completedCommits.incrementAndGet()
                events += "commit-finished"
                actualCommitSucceeded && !returnFalseAfterCommit
            } else {
                if (method.name.startsWith("put") || method.name == "remove" || method.name == "clear") modified = true
                val result = try {
                    method.invoke(editor, *(arguments ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw requireNotNull(failure.cause)
                }
                if (result === editor) proxy else result
            }
        } as SharedPreferences.Editor
    }
}

private fun ownFatalXmlMatches(f: TranslationFailureFixture): Boolean {
    val prefix = failureField(f, "prefix").get(f) as String
    check(prefix.startsWith("translation-failure-") && '/' !in prefix && '\\' !in prefix)
    val parent = File(f.target.applicationInfo.dataDir, "shared_prefs").canonicalFile
    val file = File(parent, "$prefix-active_translations.xml")
    check(file.canonicalFile == file && file.isFile && file.length() in 1..65_536)
    val bytes = file.readBytes()
    return try {
        var paused = false
        var row: JSONObject? = null
        val parser = Xml.newPullParser().apply { setInput(bytes.inputStream(), "UTF-8") }
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                val name = parser.getAttributeValue(null, "name")
                if (parser.name == "boolean" && name == "paused") {
                    paused = parser.getAttributeValue(null, "value") == "true"
                }
                if (parser.name == "string" && name == "0") row = JSONObject(parser.nextText())
            }
            parser.next()
        }
        paused && row?.optLong("chapterId") == f.chapter.id && row?.optBoolean("errored") == true &&
            row?.optString("failureCode") == TranslationFailureCode.UNKNOWN.wireValue
    } finally {
        bytes.fill(0)
    }
}
