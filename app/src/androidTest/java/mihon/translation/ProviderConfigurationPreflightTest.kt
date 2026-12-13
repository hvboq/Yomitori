package mihon.translation

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mihon.core.migration.Migrator
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/**
 * Actual detailed entry point; no fake engine, factory replacement, model fixture, or server.
 * Access counters cover the supplied Context, not global filesystem, native, or network operations.
 */
@RunWith(AndroidJUnit4::class)
class ProviderConfigurationPreflightTest {
    @Test(timeout = 60_000)
    fun invalidLocalProviderConfigurationStopsBeforeModelOrPageAccess() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("providerConfigurationPreflight") == "true") { "EXPLICIT_PREFLIGHT_OPT_IN_REQUIRED" }
        val runId = args.getString("providerConfigurationPreflightRunId").orEmpty()
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId) {
            "CANONICAL_PREFLIGHT_RUN_ID_REQUIRED"
        }
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        runBlocking(Dispatchers.IO) {
            Migrator.await()
            NativeDiagnosticIdleGuard.requireIdle(target)
            runPreflightCases(target, runId)
        }
    }

    private suspend fun runPreflightCases(target: Context, runId: String) {
        val preferences: TranslationPreferences = Injekt.get()
        // Only these three ordinary strings are read. No API-key, snapshot, or signature API is used.
        val saved = listOf(preferences.provider, preferences.apiBase, preferences.model).map(::SavedStringPreference)
        val cache = target.cacheDir.canonicalFile
        check(cache.isDirectory) { "CACHE_DIRECTORY_REQUIRED" }
        val directory = File(cache, "provider-preflight-$runId")
        check(!Files.exists(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "NEW_RUN_DIRECTORY_REQUIRED"
        }
        check(directory.mkdir()) { "OWNED_DIRECTORY_CREATE_FAILED" }
        var sentinelWritten = false
        var failure: Throwable? = null
        val sentinel = File(directory, "neutral.sentinel")
        val sentinelBytes = byteArrayOf(0, 1, 2, 13, 10, 26, 127)
        try {
            requirePlain(directory, cache, isDirectory = true)
            check(directory.listFiles()?.isEmpty() == true) { "NEW_DIRECTORY_NOT_EMPTY" }
            Files.write(sentinel.toPath(), sentinelBytes, CREATE_NEW, WRITE)
            sentinelWritten = true
            verifySentinel(directory, cache, sentinel, sentinelBytes)
            val blocked = RejectModelAndPageAccessContext(target)
            blocked.verifyPositiveControlsAndReset()
            val busyBefore = TranslationBusy.active.value
            check(busyBefore == 0) { "SHARED_TRANSLATION_MUST_BE_IDLE" }
            val cases = listOf(
                InvalidConfiguration("", "neutral-model"),
                InvalidConfiguration("ftp://translation.example/v1", "neutral-model"),
                InvalidConfiguration("https://translation.example/v1", " \t"),
            )
            for (case in cases) {
                NativeDiagnosticIdleGuard.requireIdle(target)
                preferences.provider.set("custom")
                preferences.apiBase.set(case.base)
                preferences.model.set(case.model)
                // Constructor dependencies are the real existing/lazy Injekt services. No service
                // engine or native factory is replaced, and no large model is prepared or loaded.
                val translator = PageTranslator(blocked)
                NativeDiagnosticIdleGuard.requireIdle(target)
                val chapter = checkNotNull(UniFile.fromFile(directory))
                val outcome = translator.translateSinglePageDetailed(chapter, "0001.png", "boxfill")
                check(outcome.result == PageTranslator.SinglePageResult.NOT_TRANSLATED) { "PREFLIGHT_RESULT_REQUIRED" }
                check(!outcome.displayChanged) { "PREFLIGHT_MUST_NOT_CHANGE_DISPLAY" }
                check(outcome.failureCode == TranslationFailureCode.PROVIDER_CONFIGURATION) {
                    "PREFLIGHT_CODE_REQUIRED"
                }
                check(TranslationBusy.active.value == busyBefore) { "TRANSLATION_BUSY_NOT_RESTORED" }
                blocked.assertNoOperationAccess()
                verifySentinel(directory, cache, sentinel, sentinelBytes)
                NativeDiagnosticIdleGuard.requireIdle(target)
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                for (preference in saved.asReversed()) {
                    try {
                        preference.restore()
                    } catch (error: Throwable) {
                        val previous = failure
                        if (previous == null) failure = error else previous.addSuppressed(error)
                    }
                }
                for (preference in saved) {
                    try {
                        preference.assertRestored()
                    } catch (error: Throwable) {
                        val previous = failure
                        if (previous == null) failure = error else previous.addSuppressed(error)
                    }
                }
                try {
                    check(TranslationBusy.active.value == 0) { "FINAL_TRANSLATION_BUSY_NOT_RESTORED" }
                    NativeDiagnosticIdleGuard.requireIdle(target)
                } catch (error: Throwable) {
                    val previous = failure
                    if (previous == null) failure = error else previous.addSuppressed(error)
                }
                try {
                    requirePlain(directory, cache, isDirectory = true)
                    if (sentinelWritten) {
                        verifySentinel(directory, cache, sentinel, sentinelBytes)
                        check(sentinel.delete()) { "OWNED_SENTINEL_DELETE_FAILED" }
                    }
                    // Unexpected files and partial setup files are retained instead of recursively deleted.
                    check(directory.listFiles()?.isEmpty() == true) { "UNKNOWN_FILES_RETAINED" }
                    check(directory.delete()) { "OWNED_EMPTY_DIRECTORY_DELETE_FAILED" }
                    check(!Files.exists(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        "OWNED_DIRECTORY_STILL_PRESENT"
                    }
                } catch (error: Throwable) {
                    val previous = failure
                    if (previous == null) failure = error else previous.addSuppressed(error)
                }
            }
        }
        failure?.let { throw it }
    }

    private fun verifySentinel(directory: File, cache: File, sentinel: File, expected: ByteArray) {
        requirePlain(directory, cache, isDirectory = true)
        check(directory.listFiles()?.map { it.name } == listOf(sentinel.name)) { "OWNED_DIRECTORY_CONTENTS_CHANGED" }
        requirePlain(sentinel, directory, isDirectory = false)
        check(sentinel.length() == expected.size.toLong() && sentinel.readBytes().contentEquals(expected)) {
            "OWNED_SENTINEL_CHANGED"
        }
    }

    private fun requirePlain(file: File, parent: File, isDirectory: Boolean) {
        check(file.canonicalFile == file.absoluteFile && file.canonicalFile.parentFile == parent.canonicalFile) {
            "OWNED_PATH_BOUNDARY_REQUIRED"
        }
        val stat = Os.lstat(file.absolutePath)
        check(stat.st_uid == Process.myUid()) { "OWNED_PATH_UID_REQUIRED" }
        check(!OsConstants.S_ISLNK(stat.st_mode)) { "OWNED_PATH_LINK_REJECTED" }
        check(if (isDirectory) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode)) {
            "OWNED_PATH_TYPE_REQUIRED"
        }
        if (!isDirectory) check(stat.st_nlink == 1L) { "OWNED_FILE_SINGLE_LINK_REQUIRED" }
    }

    private class SavedStringPreference(private val preference: Preference<String>) {
        private val wasSet = preference.isSet()
        private val value = preference.get()

        fun restore() {
            if (wasSet) preference.set(value) else preference.delete()
        }

        fun assertRestored() {
            check(preference.isSet() == wasSet && preference.get() == value) { "PREFLIGHT_PREFERENCE_NOT_RESTORED" }
        }
    }

    private class InvalidConfiguration(val base: String, val model: String)

    private class RejectModelAndPageAccessContext(base: Context) : ContextWrapper(base) {
        private var filesAccesses = 0
        private var resolverAccesses = 0
        private var assetsAccesses = 0
        private var cacheAccesses = 0

        override fun getFilesDir(): File {
            filesAccesses++
            throw AssertionError(BLOCKED_ACCESS)
        }

        override fun getContentResolver(): ContentResolver {
            resolverAccesses++
            throw AssertionError(BLOCKED_ACCESS)
        }

        override fun getAssets(): AssetManager {
            assetsAccesses++
            throw AssertionError(BLOCKED_ACCESS)
        }

        override fun getCacheDir(): File {
            cacheAccesses++
            throw AssertionError(BLOCKED_ACCESS)
        }

        fun verifyPositiveControlsAndReset() {
            expectDenied { filesDir }
            expectDenied { contentResolver }
            expectDenied { assets }
            expectDenied { cacheDir }
            check(filesAccesses == 1 && resolverAccesses == 1 && assetsAccesses == 1 && cacheAccesses == 1) {
                "CONTEXT_GUARD_POSITIVE_CONTROL_FAILED"
            }
            filesAccesses = 0
            resolverAccesses = 0
            assetsAccesses = 0
            cacheAccesses = 0
        }

        fun assertNoOperationAccess() {
            check(filesAccesses == 0 && resolverAccesses == 0 && assetsAccesses == 0 && cacheAccesses == 0) {
                "MODEL_OR_PAGE_CONTEXT_ACCESS_OCCURRED"
            }
        }

        private fun expectDenied(action: () -> Unit) {
            try {
                action()
                error("CONTEXT_GUARD_DID_NOT_BLOCK")
            } catch (error: AssertionError) {
                check(error.message == BLOCKED_ACCESS) { "UNEXPECTED_CONTEXT_GUARD_FAILURE" }
            }
        }
    }

    companion object {
        private const val BLOCKED_ACCESS = "MODEL_OR_PAGE_CONTEXT_ACCESS_BLOCKED"
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
