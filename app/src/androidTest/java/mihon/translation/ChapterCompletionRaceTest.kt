package mihon.translation

import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ChapterCompletionRaceTest {
    @Test(timeout = 60_000)
    fun pageAddedAfterDiskVerificationCannotBePublishedAsComplete() = runBlocking {
        withTranslationFailureFixture { f ->
            val dir = requireNotNull(f.page.parentFile)
            File(dir, CompletionManifestCodec.PRIMARY).writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            assertTrue(f.translator.isChapterTranslated(f.chapterFile))
            val storage = f.manager.nightStorage
            // The worker calls chapterChanged after reading the manifest, immediately before publishing completion.
            synchronized(failureField(storage, "changes").get(storage)!!) {
                f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
                val deadline = SystemClock.elapsedRealtime() + 15_000
                while (Thread.getAllStackTraces().none { (thread, frames) ->
                        thread.state == Thread.State.BLOCKED &&
                            frames.any { it.className == storage.javaClass.name && it.methodName == "chapterChanged" }
                    }
                ) {
                    check(SystemClock.elapsedRealtime() < deadline) { "Worker did not reach the post-manifest gate" }
                    SystemClock.sleep(20)
                }
                File(dir, "002.png").writeBytes(failureEncoded(Color.GREEN))
                f.manager.forgetChapterOutputs(listOf(f.chapter.id))
            }
            failureAwait { f.manager.queueState.value.isEmpty() }
            f.joinDrain()
            val disk = f.translator.isChapterTranslated(f.chapterFile)
            val session = f.chapter.id in f.manager.translatedIds.value
            emitOnlineReaderFlow("chapterCompletionRace", JSONObject().put("disk", disk).put("session", session))
            assertFalse("The appended page has no completion marker", disk)
            assertFalse("The older disk check cannot publish a completed session ID", session)
        }
    }
}
