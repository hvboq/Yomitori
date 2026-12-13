package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import eu.kanade.tachiyomi.data.backup.MutableStringPreferenceStore
import eu.kanade.tachiyomi.data.backup.TranslationSettingsRestoreFence
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PreferenceRestorerFenceTest {
    private class Rig {
        val fence = TranslationSettingsRestoreFence.application
        val store = MutableStringPreferenceStore()
        val categories = mockk<GetCategories>()
        val mutations = mutableListOf<String>()
        var callbacks = 0
        var cancelOnSet: Pair<String, CancellationException>? = null
        private val observedStore = object : PreferenceStore by store {
            override fun getString(key: String, defaultValue: String): Preference<String> {
                val backing = store.getString(key, defaultValue)
                return object : Preference<String> by backing {
                    override fun set(value: String) {
                        assertEquals(1, fence.state.value.activeRestores, "Preference write must own the restore lease")
                        cancelOnSet?.let { (cancelledKey, failure) ->
                            if (key == cancelledKey) throw failure
                        }
                        mutations += "set:$key"
                        backing.set(value)
                    }

                    override fun delete() {
                        assertEquals(
                            1,
                            fence.state.value.activeRestores,
                            "Credential clearing must own the restore lease",
                        )
                        mutations += "delete:$key"
                        backing.delete()
                    }
                }
            }
        }
        val restorer = PreferenceRestorer(
            context = mockk<Context>(),
            getCategories = categories,
            preferenceStore = observedStore,
            sourcePreferenceStoreResolver = { error("App restore must not resolve source preferences") },
            onAppPreferencesRestored = { callbacks++ },
        )

        init {
            assertEquals(0, fence.state.value.activeRestores, "A previous fixture left an active restore")
            store.getString(PROVIDER).set("custom")
            store.getString(BASE).set(BASE_A)
            store.getString(MODEL).set("model-a")
            CREDENTIAL_KEYS.forEach { store.getString(it).set("existing-fixture-credential") }
        }

        fun assertPreparedProfile() {
            assertEquals("custom", store.getString(PROVIDER).get())
            assertEquals(BASE_A, store.getString(BASE).get())
            assertEquals("model-a", store.getString(MODEL).get())
            assertEquals(CREDENTIAL_DELETIONS, mutations)
            assertCredentialPolicy()
        }

        fun assertCredentialPolicy() {
            CREDENTIAL_KEYS.forEach { key ->
                if (key == CUSTOM_KEY || key == SAKURA_KEY) {
                    assertFalse(store.getString(key).isSet(), "Changed endpoint must clear custom credentials")
                } else {
                    assertEquals("existing-fixture-credential", store.getString(key).get())
                }
            }
        }
    }

    @Test
    fun `real app restore fences credential clearing and writes across category suspension`() = runTest {
        val rig = Rig()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { rig.categories.await() } coAnswers {
            entered.complete(Unit)
            release.await()
            emptyList()
        }
        val revision = rig.fence.state.value.revision
        val restore = launch { rig.restorer.restoreApp(backup(), emptyList()) }
        try {
            runCurrent()
            assertTrue(entered.isCompleted, "Restore must suspend in the category lookup")
            assertEquals(1, rig.fence.state.value.activeRestores)
            var idleAccessRan = false
            assertNull(rig.fence.withIdleAccess { idleAccessRan = true })
            assertFalse(idleAccessRan)
            rig.assertPreparedProfile()
            assertEquals(0, rig.callbacks)

            release.complete(Unit)
            restore.join()
            assertEquals("sakura", rig.store.getString(PROVIDER).get())
            assertEquals(BASE_B, rig.store.getString(BASE).get())
            assertEquals("model-b", rig.store.getString(MODEL).get())
            assertEquals(CREDENTIAL_DELETIONS + listOf("set:$BASE", "set:$PROVIDER", "set:$MODEL"), rig.mutations)
            rig.assertCredentialPolicy()
            assertEquals(1, rig.callbacks)
            assertEquals(TranslationSettingsRestoreFence.State(0, revision + 2), rig.fence.state.value)
        } finally {
            restore.cancelAndJoin()
        }
        assertEquals(0, rig.fence.state.value.activeRestores)
    }

    @Test
    fun `cancelling the suspended app restore releases its lease without a completion callback`() = runTest {
        val rig = Rig()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { rig.categories.await() } coAnswers {
            entered.complete(Unit)
            release.await()
            emptyList()
        }
        val revision = rig.fence.state.value.revision
        val restore = launch { rig.restorer.restoreApp(backup(), emptyList()) }
        try {
            runCurrent()
            assertTrue(entered.isCompleted)
            assertEquals(1, rig.fence.state.value.activeRestores)
            rig.assertPreparedProfile()
        } finally {
            restore.cancelAndJoin()
        }
        assertTrue(restore.isCancelled)
        assertEquals(TranslationSettingsRestoreFence.State(0, revision + 2), rig.fence.state.value)
        assertEquals(0, rig.callbacks)
        // The credential deletion preceded suspension; cancellation does not roll it back.
        rig.assertPreparedProfile()
    }

    @Test
    fun `category lookup failure releases the app restore lease and preserves its cause`() = runTest {
        val rig = Rig()
        val expected = IOException("fixture category lookup failure")
        coEvery { rig.categories.await() } throws expected
        val revision = rig.fence.state.value.revision
        val actual = try {
            rig.restorer.restoreApp(backup(), emptyList())
            null
        } catch (failure: IOException) {
            failure
        }
        assertSame(expected, actual)
        assertEquals(TranslationSettingsRestoreFence.State(0, revision + 2), rig.fence.state.value)
        assertEquals(0, rig.callbacks)
        rig.assertPreparedProfile()
    }

    @Test
    fun `a preference setter cancellation propagates unchanged and preserves earlier writes`() = runTest {
        val rig = Rig()
        val expected = CancellationException("fixture preference setter cancellation")
        rig.cancelOnSet = MODEL to expected
        val revision = rig.fence.state.value.revision
        val actual = try {
            rig.restorer.restoreApp(backup(), null)
            null
        } catch (failure: CancellationException) {
            failure
        }
        assertSame(expected, actual)
        assertEquals(TranslationSettingsRestoreFence.State(0, revision + 2), rig.fence.state.value)
        assertEquals(0, rig.callbacks)
        // Writes completed before the failing setter remain applied.
        assertEquals(BASE_B, rig.store.getString(BASE).get())
        assertEquals("sakura", rig.store.getString(PROVIDER).get())
        assertEquals("model-a", rig.store.getString(MODEL).get())
        assertEquals(CREDENTIAL_DELETIONS + listOf("set:$BASE", "set:$PROVIDER"), rig.mutations)
        rig.assertCredentialPolicy()
    }

    private companion object {
        const val PROVIDER = "translation_provider"
        const val BASE = "translation_api_base"
        const val MODEL = "translation_model"
        const val CUSTOM_KEY = "translation_api_key_enc__custom"
        const val SAKURA_KEY = "translation_api_key_enc__sakura"
        const val BASE_A = "https://source-a.invalid/v1"
        const val BASE_B = "https://source-b.invalid/v1"
        val CREDENTIAL_KEYS = listOf(
            "translation_api_key",
            "translation_api_key_enc",
            CUSTOM_KEY,
            SAKURA_KEY,
            "translation_api_key_enc__openai",
        )
        val CREDENTIAL_DELETIONS = listOf("delete:$CUSTOM_KEY", "delete:$SAKURA_KEY")

        fun backup() =
            CREDENTIAL_KEYS.map { BackupPreference(it, StringPreferenceValue("imported-fixture-credential")) } + listOf(
                BackupPreference(BASE, StringPreferenceValue(BASE_B)),
                BackupPreference(PROVIDER, StringPreferenceValue("sakura")),
                BackupPreference(MODEL, StringPreferenceValue("model-b")),
            )
    }
}
