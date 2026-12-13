package mihon.translation

import android.system.Os
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.more.settings.screen.SettingsTranslationScreen
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.api.fullType
import java.io.File

/** Real settings controls with private synthetic model files and an intercepted downloader. */
@RunWith(AndroidJUnit4::class)
class ModelDownloadSettingsRetryTest {
    private val compose = createComposeRule()
    private lateinit var ui: ModelDiscoverySettingsRaceFixture
    private lateinit var download: ModelDownloadPublicationTest.Fixture
    private lateinit var lease: ModelDiscoveryFactoryLease
    private var owner: Job? = null

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(FixtureRule()).around(compose)

    @Before
    fun establishHostBoundary() {
        compose.waitForIdle()
        var hostObserved = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            hostObserved = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).singleOrNull()?.javaClass == ComponentActivity::class.java
        }
        ui.report.put("composeHostObservedBeforeScenario", hostObserved)
        check(hostObserved)
        ui.afterComposeHostCreated()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 90_000)
    fun settingsRowReportsPartialFailureAndSuccessfulCachedRetry() {
        val first = download.file(0)
        val second = download.file(1)
        first.writeBytes(byteArrayOf(8, 8))
        second.writeBytes(download.contents[1])
        Os.chmod(second.absolutePath, 0)
        ui.preferences.translationMasterEnabled.set(true)
        ui.uiStarted = true
        try {
            check(!second.canRead())
            openSettings()
            tapDownload()
            compose.waitUntil(10_000) { download.manager.state.value is ModelDownloadManager.State.Error }
            val failure = download.manager.state.value as ModelDownloadManager.State.Error
            assertSubtitle(
                ui.context.stringResource(MR.strings.pref_translation_download_models_error, failure.message),
            )
            assertArrayEquals(download.contents[0], first.readBytes())
            assertEquals(1, download.manager.filesRevision.value)
            assertEquals(0, download.releases.get())
            assertEquals(1, download.publications.get())

            Os.chmod(second.absolutePath, 0x180)
            tapDownload()
            compose.waitUntil(10_000) { download.manager.state.value is ModelDownloadManager.State.Done }
            assertSubtitle(ui.context.stringResource(MR.strings.pref_translation_download_models_done))
            assertEquals(1, download.manager.filesRevision.value)
            assertEquals(1, download.publications.get())
            assertEquals(1, download.releases.get())
            assertEquals(1, download.requests.get())
            assertArrayEquals(download.contents[0], first.readBytes())
            assertArrayEquals(download.contents[1], second.readBytes())
            ui.report.put("actualDownloadRowTouchTaps", 2).put("errorAndSuccessSubtitlesObserved", true)
                .put("partialPublicationRevision", 1).put("releaseRequests", 1).put("passed", true)
        } finally {
            Os.chmod(second.absolutePath, 0x180)
        }
    }

    @Test(timeout = 90_000)
    fun detectorUpdateKeepsPreviousPairUntilSettingsRetrySucceeds() {
        download.installOldDetector()
        download.failSecondResponse = true
        ui.preferences.translationMasterEnabled.set(true)
        ui.uiStarted = true
        openSettings()
        tapDownload()
        compose.waitUntil(10_000) { download.manager.state.value is ModelDownloadManager.State.Error }
        val failure = download.manager.state.value as ModelDownloadManager.State.Error
        assertSubtitle(ui.context.stringResource(MR.strings.pref_translation_download_models_error, failure.message))
        download.assertDetector(ModelDownloadPublicationTest.oldParam, ModelDownloadPublicationTest.oldBin)
        assertEquals(0, download.manager.filesRevision.value)
        assertEquals(0, download.releases.get())

        download.failSecondResponse = false
        tapDownload()
        compose.waitUntil(10_000) { download.manager.state.value is ModelDownloadManager.State.Done }
        assertSubtitle(ui.context.stringResource(MR.strings.pref_translation_download_models_done))
        download.assertDetector(download.contents[0], download.contents[1])
        assertEquals(1, download.manager.filesRevision.value)
        assertEquals(1, download.releases.get())
        ui.report.put("actualDownloadRowTouchTaps", 2).put("errorAndSuccessSubtitlesObserved", true)
            .put("oldPairAfterFailure", true).put("updatedPairAfterRetry", true).put("passed", true)
    }

    private fun assertSubtitle(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun openSettings() {
        compose.setContent {
            LaunchedEffect(Unit) {
                val job = checkNotNull(currentCoroutineContext()[Job]?.parent)
                owner = job
                ui.observeCompositionOwner(job)
                awaitCancellation()
            }
            CompositionLocalProvider(
                LocalContext provides ui.context,
                LocalConfiguration provides ui.configuration,
            ) {
                MaterialTheme { Navigator(SettingsTranslationScreen) { SettingsTranslationScreen.Content() } }
            }
        }
    }

    @Test(timeout = 90_000)
    fun modelStatusRecognizesCompleteDetectorAfterOrphanOnRefresh() {
        val owned = mutableListOf<File>()
        fun write(name: String): File = File(download.modelsDir, name).also { file ->
            check(file.createNewFile())
            owned += file
            file.writeBytes(byteArrayOf(42))
        }
        try {
            for (base in listOf("ocr_48px_ctc.ncnn", "mit_aot_fixed512.ncnn")) {
                write("$base.param")
                write("$base.bin")
            }
            val params = listOf(write("dbnet_first.param"), write("dbnet_second.param"))
            val order = checkNotNull(download.modelsDir.listFiles()).filter { it in params }
            assertEquals(2, order.size)
            download.corruptFirstResponse = true
            ui.preferences.translationMasterEnabled.set(true)
            ui.uiStarted = true
            openSettings()
            val update = ui.context.stringResource(MR.strings.pref_translation_update_models)
            val ready = ui.context.stringResource(MR.strings.pref_translation_download_models)
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToNode(hasText(update))
            compose.onNodeWithText(update).assertIsDisplayed()

            write("${order.last().nameWithoutExtension}.bin")
            assertEquals(order, checkNotNull(download.modelsDir.listFiles()).filter { it in params })
            compose.onNodeWithText(update).performTouchInput { click() }
            compose.waitUntil(10_000) { download.manager.state.value is ModelDownloadManager.State.Error }
            // The failed request refreshes the actual settings row without replacing or pruning our source files.
            compose.waitUntil(10_000) { compose.onAllNodesWithText(ready).fetchSemanticsNodes().isNotEmpty() }
            list.performScrollToNode(hasText(ready))
            compose.onNodeWithText(ready).assertIsDisplayed()
            assertEquals(0, download.publications.get())
            assertEquals(1, download.requests.get())
            check(owned.all { it.isFile })
            ui.report.put("outdatedBeforeBin", true).put("healthyRowAfterBin", true)
                .put("actualDownloadRowTouchTaps", 1).put("passed", true)
        } finally {
            owned.forEach { check(it.delete()) }
        }
    }

    private fun tapDownload() {
        val title = ui.context.stringResource(MR.strings.pref_translation_download_models)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
        compose.onNodeWithText(title).assertIsDisplayed().performTouchInput { click() }
    }

    private inner class FixtureRule : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val target = InstrumentationRegistry.getInstrumentation().targetContext
                check(target.packageName == "app.yomitori.yakuyomi.audit")
                check(InstrumentationRegistry.getArguments().getString("modelDownloadSettingsRetry") == "true")
                ui = ModelDiscoverySettingsRaceFixture(target, description.methodName)
                var failure: Throwable? = null
                try {
                    ui.prepare()
                    ui.report.put("testFamily", "MODEL_DOWNLOAD_SETTINGS_RETRY")
                        .put("networkScope", "IN_PROCESS_OKHTTP_INTERCEPTOR")
                    download =
                        if (description.methodName ==
                            ::detectorUpdateKeepsPreviousPairUntilSettingsRetrySucceeds.name
                        ) {
                            ModelDownloadPublicationTest.Fixture(
                                ui.context,
                                ui.context.filesDir,
                                ModelDownloadPublicationTest.detectorRoles,
                                ModelDownloadPublicationTest.detectorNames,
                            )
                        } else {
                            ModelDownloadPublicationTest.Fixture(ui.context, ui.context.filesDir)
                        }
                    lease = ModelDiscoveryFactoryLease(fullType<ModelDownloadManager>().type, download.manager)
                    base.evaluate()
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    fun cleanup(block: () -> Unit) {
                        try {
                            block()
                        } catch (error: Throwable) {
                            if (failure == null) failure = error else failure!!.addSuppressed(error)
                        }
                    }
                    if (ui.uiStarted) {
                        cleanup {
                            runBlocking { withTimeout(10_000) { checkNotNull(owner).join() } }
                        }
                    }
                    if (ui.uiStarted && owner?.isCompleted != true) {
                        failure?.let { throw it }
                        error("SETTINGS_COMPOSITION_NOT_DRAINED")
                    }
                    if (::download.isInitialized) {
                        cleanup {
                            download.close()
                            val models = download.modelsDir
                            check(models.canonicalFile.parentFile == ui.context.filesDir.canonicalFile)
                            val files = checkNotNull(models.listFiles())
                            check(files.all { it == download.file(0) || it == download.file(1) })
                            files.forEach { check(it.delete()) }
                            check(models.delete())
                        }
                    }
                    if (::lease.isInitialized) cleanup { lease.close() }
                    cleanup { ui.close() }
                    ui.publish(failure)
                }
                failure?.let { throw it }
            }
        }
    }
}
