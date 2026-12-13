package mihon.translation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.hippo.unifile.UniFile
import eu.kanade.presentation.more.settings.screen.SettingsDataScreen
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.source.hitomi.HitomiSource
import mihon.testprovider.HitomiOemPickerActivity
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreference
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.security.MessageDigest
import java.util.UUID

/** Production picker callback around the Reader test; only a host-owned empty SAF tree. */
@RunWith(AndroidJUnit4::class)
class ApplicationReaderStorageTest {
    @Test
    fun productionStoragePickerWrapsExistingReaderAndRestoresUnsetState(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(context.packageName == AUDIT && Process.is64Bit())
        check(arguments.getString("applicationReaderStorage") == "true")
        check(arguments.getString("applicationReaderStorageEmptyRootConfirmed") == "true")
        val runId = arguments.getString("applicationReaderStorageRunId").orEmpty()
        check(
            runId.length == 36 &&
                runCatching { UUID.fromString(runId).toString() }.getOrNull() == runId,
        )
        val preference = Injekt.get<StoragePreferences>().baseStorageDirectory
        check(!preference.isSet()) { "ORIGINALLY_UNSET_STORAGE_REQUIRED" }
        val beforePreferences = preferences(context)
        val beforeGrants = grants(context)
        val beforeModels = modelMetadata(context)
        val originalDefault = preference.defaultValue()
        check(UniFile.fromUri(context, originalDefault.toUri())?.exists() != true) {
            "UNAVAILABLE_DEFAULT_BASE_REQUIRED_FOR_SIDE_EFFECT_FREE_UNSET_RESTORE"
        }
        val tree = SetupTree(context, runId, beforeGrants)
        val storage = Injekt.get<StorageManager>()
        val translation = Injekt.get<TranslationPreferences>()
        requireModels(context, translation)
        awaitIdle(context)
        val session = HitomiOemPickerActivity.Session(UUID.fromString(runId))
        var installedSession = false
        var scenario: ActivityScenario<HitomiOemPickerActivity>? = null
        var selected = false
        var failure: Throwable? = null
        val report = JSONObject().put("schemaVersion", 1).put("phase", "complete")
            .put("passed", false)
            .put("originalStoragePreferenceWasUnset", true).put("existingReaderReturned", false)
            .put("ordinaryPreferenceValuesRestored", false)
            .put("storagePreferenceUnsetRestored", false)
            .put("persistedGrantsRestored", false).put("ownedSetupTreeEmptyBeforeRelease", false)
            .put("hostMustRemoveEmptyRoot", true).put("rootDeletedByFixture", false)
            .put("privateDiReplacements", 0).put("providerFallbackSettingsChanged", false)
            .put("storagePreferenceRemoveCommitSuccesses", 0)
            .put("wholeProcessOrWireMeasured", false).put("identifiersUrisOrHashesExported", false)
        try {
            HitomiOemPickerActivity.install(session)
            installedSession = true
            val intent = Intent(context, HitomiOemPickerActivity::class.java)
                .putExtra(HitomiOemPickerActivity.EXTRA_SESSION, runId)
            scenario = ActivityScenario.launch<HitomiOemPickerActivity>(intent)
            checkNotNull(scenario).onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        val picker = SettingsDataScreen.storageLocationPicker(preference)
                        var launched by remember { mutableStateOf(false) }
                        Button(onClick = {
                            if (!launched) {
                                launched = true
                                picker.launch(tree.tree)
                            }
                        }) { Text("Choose owned Reader storage") }
                        LaunchedEffect(Unit) {
                            if (!launched) {
                                launched = true
                                picker.launch(tree.tree)
                            }
                        }
                    }
                }
            }
            emitOnlineReaderFlow(
                "applicationReaderStorage",
                JSONObject().put("schemaVersion", 1).put("phase", "prepared").put("passed", false)
                    .put("realProductionStoragePicker", true)
                    .put("hostOwnedEmptyRootRequired", true),
            )
            withTimeout(300_000) {
                while (!preference.isSet()) delay(100)
            }
            tree.requireSelected(storedString(context, preference.key()))
            selected = true
            report.put("productionPickerPersistedExpectedTree", true)
            checkNotNull(scenario).close()
            scenario = null
            HitomiOemPickerActivity.uninstall(session)
            installedSession = false
            awaitIdle(context)
            withTimeout(20_000) {
                while (true) {
                    val base = StorageManager::class.java.getDeclaredField("baseDir")
                        .apply { isAccessible = true }.get(storage) as? UniFile
                    if (base != null && tree.matches(base.uri, tree.rootId)) break
                    delay(25)
                }
            }
            check(preferences(context) - preference.key() == beforePreferences)
            requireModels(context, translation)
            check(modelMetadata(context) == beforeModels)
            report.put("savedModelAndProviderReadinessUnchanged", true)
            val sources = Injekt.get<SourceManager>()
            withTimeout(20_000) { while (!sources.isInitialized.value) delay(25) }
            val source = checkNotNull(sources.get(HitomiSource.ID) as? HitomiSource)
            val sourceName = Injekt.get<DownloadProvider>().getSourceDirName(source)
            check(sourceName.isNotBlank() && '/' !in sourceName && '\\' !in sourceName)
            tree.prepare(storage, sourceName)
            report.put("ownedSourceParentPrepared", true)
            emitOnlineReaderFlow(
                "applicationReaderStorage",
                JSONObject().put("schemaVersion", 1).put("phase", "storageReady")
                    .put("passed", false)
                    .put("productionPickerPersistedExpectedTree", true)
                    .put("savedModelAndProviderReadinessUnchanged", true)
                    .put("ownedSourceParentPrepared", true),
            )
            ApplicationReaderTranslationTest()
                .downloadedHitomiPageUsesDefaultApplicationServiceFromReaderMenu()
            report.put("existingReaderReturned", true)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    scenario?.close()
                    scenario = null
                    if (installedSession) {
                        HitomiOemPickerActivity.uninstall(session)
                        installedSession = false
                    }
                    awaitIdle(context)
                    if (selected || preference.isSet()) {
                        tree.requireStoredValue(storedString(context, preference.key()))
                        selected = true
                        check(preferences(context) - preference.key() == beforePreferences)
                        var treeCleaned = false
                        try {
                            tree.cleanup()
                            treeCleaned = true
                            report.put("ownedSetupTreeEmptyBeforeRelease", true)
                        } catch (error: Throwable) {
                            failure = retainFailure(failure, error)
                        }
                        check(UniFile.fromUri(context, originalDefault.toUri())?.exists() != true) {
                            "DEFAULT_BASE_CHANGED_RETAINING_OWNED_PERMISSION_FOR_RECOVERY"
                        }
                        restoreUnsetStorage(context, storage, tree, beforePreferences, report)
                        report.put("storagePreferenceUnsetRestored", true)
                            .put("ordinaryPreferenceValuesRestored", true)
                        if (treeCleaned) {
                            tree.release()
                            report.put("persistedGrantsRestored", true)
                        } else {
                            report.put("ownGrantRetainedForRecovery", tree.hasOwnGrant())
                            report.put("persistedGrantsRestored", grants(context) == beforeGrants)
                        }
                    } else {
                        check(
                            preferences(context) == beforePreferences &&
                                grants(context) == beforeGrants,
                        )
                        report.put("storagePreferenceUnsetRestored", true)
                            .put("ordinaryPreferenceValuesRestored", true)
                            .put("persistedGrantsRestored", true)
                    }
                    check(modelMetadata(context) == beforeModels)
                    report.put("modelMetadataUnchanged", true)
                    awaitIdle(context)
                    report.put("idleAfterPassed", true)
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
                try {
                    report.put("ownGrantRetainedForRecovery", tree.hasOwnGrant())
                        .put("ownGrantRetentionObserved", true)
                } catch (error: Throwable) {
                    report.remove("ownGrantRetainedForRecovery")
                    report.put("ownGrantRetentionObserved", false)
                    failure = retainFailure(failure, error)
                }
                report.put(
                    "passed",
                    failure == null && report.optBoolean("existingReaderReturned") &&
                        report.optBoolean("ordinaryPreferenceValuesRestored") &&
                        report.optBoolean("storagePreferenceUnsetRestored") &&
                        report.optBoolean("persistedGrantsRestored") &&
                        report.optBoolean("idleAfterPassed"),
                )
                failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                try {
                    emitOnlineReaderFlow("applicationReaderStorage", report)
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
        }
        failure?.let { throw it }
        check(report.optBoolean("passed")) { "STORAGE_WRAPPED_READER_REQUIREMENTS_INCOMPLETE" }
    }

    /** Host binds this retained pre-Reader setup to its failed run and original root inode. */
    @Test
    fun retainedOwnedStorageSetupIsRecoveredWithoutReaderOrServerCalls(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(context.packageName == AUDIT && Process.is64Bit())
        check(arguments.getString("applicationReaderStorageRecovery") == "true")
        check(
            arguments.getString("applicationReaderStorageRecoveryBeforeReaderConfirmed") == "true",
        )
        val runId = arguments.getString("applicationReaderStorageRecoveryRunId").orEmpty()
        check(
            runId.length == 36 &&
                runCatching { UUID.fromString(runId).toString() }.getOrNull() == runId,
        )
        val preference = Injekt.get<StoragePreferences>().baseStorageDirectory
        val beforePreferences = preferences(context) - preference.key()
        val beforeModels = modelMetadata(context)
        val expectedTree = DocumentsContract.buildTreeDocumentUri(
            AUTHORITY,
            "primary:Download/yomitori-reader-" + runId,
        )
        val retainedGrants = grants(context)
        check(
            retainedGrants.single { it.uri == expectedTree.toString() }.let { it.read && it.write },
        )
        val otherGrants = retainedGrants.filterNot { it.uri == expectedTree.toString() }.toSet()
        val tree = SetupTree(context, runId, otherGrants)
        if (preference.isSet()) tree.requireStoredValue(storedString(context, preference.key()))
        check(UniFile.fromUri(context, preference.defaultValue().toUri())?.exists() != true) {
            "UNAVAILABLE_DEFAULT_BASE_REQUIRED_FOR_SIDE_EFFECT_FREE_UNSET_RESTORE"
        }
        val storage = Injekt.get<StorageManager>()
        var failure: Throwable? = null
        val report = JSONObject().put("schemaVersion", 1).put("phase", "complete")
            .put("passed", false).put("originalWorkflowPassed", false)
            .put("readerCalls", 0).put("serverCalls", 0).put("nativeInferenceCalls", 0)
            .put("activityLaunches", 0).put("storagePreferenceRemoveCommitSuccesses", 0)
            .put("sourceHttpCalls", 0)
            .put("privateDiReplacements", 0).put("rootDeletedByFixture", false)
            .put("hostMustRemoveEmptyRoot", true).put("identifiersUrisOrHashesExported", false)
            .put("wholeProcessOrWireMeasured", false).put("ownedSetupChildrenRemoved", 0)
        try {
            awaitIdle(context)
            val sources = Injekt.get<SourceManager>()
            withTimeout(20_000) { while (!sources.isInitialized.value) delay(25) }
            val source = checkNotNull(sources.get(HitomiSource.ID) as? HitomiSource)
            val sourceName = Injekt.get<DownloadProvider>().getSourceDirName(source)
            tree.adoptRetainedSetup(sourceName)
            report.put("exactPriorSetupContractVerified", true)
            if (preference.isSet()) tree.requireStoredValue(storedString(context, preference.key()))
            check(preferences(context) - preference.key() == beforePreferences)
            check(modelMetadata(context) == beforeModels)
            tree.cleanup()
            report.put("ownedSetupChildrenRemoved", 5)
                .put("boundedMarkerCommittedAndRechecked", true)
                .put("ownedSetupTreeEmptyBeforeRelease", true)
            restoreUnsetStorage(context, storage, tree, beforePreferences, report)
            report.put("storagePreferenceRestoredUnset", true)
            tree.release()
            report.put("exactOwnGrantReleased", true)
            check(grants(context) == otherGrants)
            check(!preference.isSet() && preferences(context) == beforePreferences)
            check(modelMetadata(context) == beforeModels)
            awaitIdle(context)
            report.put("ordinaryPreferenceValuesUnchanged", true)
                .put("storagePreferenceRestoredUnset", true)
                .put("otherPersistedGrantsUnchanged", true).put("modelMetadataUnchanged", true)
                .put("idleAfterPassed", true).put("passed", true)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    awaitIdle(context)
                    restoreUnsetStorage(context, storage, tree, beforePreferences, report)
                    report.put("storagePreferenceRestoredUnset", true)
                    check(preferences(context) == beforePreferences)
                    check(
                        grants(context).filterNot { it.uri == expectedTree.toString() }.toSet() ==
                            otherGrants,
                    )
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
                try {
                    report.put("ownGrantRetainedForRecovery", tree.hasOwnGrant())
                        .put("ownGrantRetentionObserved", true)
                } catch (error: Throwable) {
                    report.remove("ownGrantRetainedForRecovery")
                    report.put("ownGrantRetentionObserved", false)
                    failure = retainFailure(failure, error)
                }
                if (failure != null) report.put("passed", false)
                failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                try {
                    emitOnlineReaderFlow("applicationReaderStorageRecovery", report)
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
        }
        failure?.let { throw it }
        check(report.optBoolean("passed")) { "STORAGE_SETUP_RECOVERY_REQUIREMENTS_INCOMPLETE" }
    }

    private class SetupTree(
        private val context: Context,
        runId: String,
        private val baseline: Set<Grant>,
    ) {
        val rootId = "primary:Download/yomitori-reader-" + runId
        val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, rootId)
        private var sourceName: String? = null
        private val resolver = context.contentResolver
        init {
            check(baseline.none { it.uri == tree.toString() })
        }
        fun matches(uri: Uri, id: String): Boolean = runCatching {
            uri.scheme == "content" && uri.authority == AUTHORITY && uri.query == null &&
                uri.fragment == null && DocumentsContract.isTreeUri(uri) &&
                DocumentsContract.getTreeDocumentId(uri) == rootId &&
                DocumentsContract.getDocumentId(uri) == id
        }.getOrDefault(false)
        fun requireStoredValue(value: String) {
            check(matches(value.toUri(), rootId)) { "ONLY_OWNED_STORAGE_VALUE_CAN_BE_RESTORED" }
        }
        fun hasOwnGrant(): Boolean = grants(context).any { it.uri == tree.toString() }
        fun requireSelected(value: String) {
            requireStoredValue(value)
            val selected = checkNotNull(UniFile.fromUri(context, value.toUri()))
            check(matches(selected.uri, rootId)) { "ONLY_EXACT_HOST_OWNED_TREE_ACCEPTED" }
            check(selected.isDirectory && row(rootId).name == rootId.substringAfterLast('/'))
            requireGrant()
        }
        suspend fun prepare(storage: StorageManager, name: String) {
            check(sourceName == null)
            sourceName = name
            requireGrant()
            val downloads = withTimeout(20_000) {
                var observed = storage.peekDownloadsDirectory()
                while (observed == null) {
                    delay(25)
                    observed = storage.peekDownloadsDirectory()
                }
                checkNotNull(observed)
            }
            check(matches(downloads.uri, rootId + "/downloads") && downloads.isDirectory)
            val source = checkNotNull(downloads.createDirectory(name))
            check(matches(source.uri, rootId + "/downloads/" + name) && source.isDirectory)
            withTimeout(20_000) {
                while (!snapshot().map { it.first }.toSet().containsAll(setupPaths())) delay(25)
            }
        }
        fun adoptRetainedSetup(name: String) {
            check(sourceName == null && name.isNotBlank() && '/' !in name && '\\' !in name)
            sourceName = name
            requireGrant()
            check(row(rootId).name == rootId.substringAfterLast('/') && row(rootId).directory)
            val expected = setupPaths() + setOf("autobackup", "local", "downloads/.nomedia")
            check(snapshot().map { it.first }.toSet() == expected) {
                "EXACT_PRIOR_SIX_DOCUMENT_SETUP_REQUIRED"
            }
        }
        private fun requireGrant() {
            val current = grants(context)
            check(current.filterNot { it.uri == tree.toString() }.toSet() == baseline)
            check(current.single { it.uri == tree.toString() }.let { it.read && it.write })
        }
        private fun document(id: String): Uri =
            DocumentsContract.buildDocumentUriUsingTree(tree, id)
        private fun query(uri: Uri): List<Row> {
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            return checkNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        check(size < 8)
                        add(
                            Row(
                                checkNotNull(cursor.getString(0)),
                                checkNotNull(cursor.getString(1)),
                                cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                                if (cursor.isNull(3)) null else cursor.getLong(3),
                            ),
                        )
                    }
                }.also { rows -> check(rows.map { it.id }.distinct().size == rows.size) }
            }
        }
        private fun row(id: String): Row = query(document(id)).single().also { check(it.id == id) }
        private fun children(id: String): List<Row> = query(
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, id),
        )
        private fun setupPaths(): Set<String> = setOf(
            "",
            "downloads",
            "downloads/" + checkNotNull(sourceName),
        )
        private fun snapshot(): List<Pair<String, Row>> {
            val expected = linkedMapOf(
                "" to true,
                "autobackup" to true,
                "local" to true,
                "downloads" to true,
                "downloads/.nomedia" to false,
            )
            sourceName?.let { expected["downloads/" + it] = true }
            val result = mutableListOf<Pair<String, Row>>()
            fun visit(id: String, relative: String) {
                check(result.size < 6)
                var current = row(id)
                check(expected[relative] == current.directory) { "UNRECORDED_DOCUMENT_RETAINED" }
                check(
                    current.name == relative.substringAfterLast('/')
                        .ifEmpty { rootId.substringAfterLast('/') },
                )
                if (!current.directory) {
                    check(relative == "downloads/.nomedia")
                    val bytes = checkNotNull(current.bytes)
                    check(bytes in 0..MAX_MARKER_BYTES)
                    current = current.copy(markerSha256 = markerDigest(id, bytes))
                }
                result += relative to current
                if (current.directory) {
                    for (child in children(id)) {
                        check(child.name.isNotBlank() && '/' !in child.name && '\\' !in child.name)
                        check(child.id == id + "/" + child.name)
                        val path = if (relative.isEmpty()) {
                            child.name
                        } else {
                            relative + "/" + child.name
                        }
                        visit(child.id, path)
                    }
                }
            }
            visit(rootId, "")
            return result
        }
        private fun markerDigest(id: String, expectedBytes: Long): String {
            check(id == rootId + "/downloads/.nomedia" && expectedBytes in 0..MAX_MARKER_BYTES)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024)
            var count = 0L
            try {
                checkNotNull(resolver.openInputStream(document(id))).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        check(read > 0 && count <= MAX_MARKER_BYTES - read)
                        digest.update(buffer, 0, read)
                        count += read
                    }
                }
                check(count == expectedBytes)
                return digest.digest().joinToString("") {
                    (it.toInt() and 0xff).toString(16).padStart(2, '0')
                }
            } finally {
                buffer.fill(0)
            }
        }
        fun cleanup() {
            requireGrant()
            val sealed = snapshot()
            for (
            (_, before) in sealed.filter { it.first.isNotEmpty() }
                .sortedByDescending { it.first.count { c -> c == '/' } }
            ) {
                val current = row(before.id)
                check(
                    current.id == before.id && current.name == before.name &&
                        current.directory == before.directory &&
                        (before.directory || current.bytes == before.bytes),
                )
                if (before.directory) {
                    check(children(before.id).isEmpty())
                } else {
                    check(
                        before.name == ".nomedia" &&
                            before.markerSha256 == markerDigest(before.id, checkNotNull(before.bytes)),
                    )
                }
                check(DocumentsContract.deleteDocument(resolver, document(before.id)))
                check(children(before.id.substringBeforeLast('/')).none { it.id == before.id })
            }
            check(children(rootId).isEmpty())
        }
        fun release() {
            requireGrant()
            check(children(rootId).isEmpty())
            resolver.releasePersistableUriPermission(tree, RW)
            check(grants(context) == baseline)
        }
        private data class Row(
            val id: String,
            val name: String,
            val directory: Boolean,
            val bytes: Long?,
            val markerSha256: String? = null,
        )
    }

    companion object {
        private const val AUDIT = "app.yomitori.yakuyomi.audit"
        private const val AUTHORITY = "com.android.externalstorage.documents"
        private const val MAX_MARKER_BYTES = 4096L
        private const val RW =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private data class Grant(
            val uri: String,
            val read: Boolean,
            val write: Boolean,
            val time: Long,
        )
        private fun grants(context: Context): Set<Grant> =
            context.contentResolver.persistedUriPermissions
                .also { check(it.size <= 256) }.map {
                    Grant(
                        it.uri.toString(),
                        it.isReadPermission,
                        it.isWritePermission,
                        it.persistedTime,
                    )
                }.toSet()
        private fun preferences(context: Context): Map<String, *> =
            PreferenceManager.getDefaultSharedPreferences(context).all.mapValues { (_, value) ->
                if (value is Set<*>) value.toSet() else value
            }

        // AndroidPreference.get() deletes an entry when its stored type is invalid.
        private fun storedString(context: Context, key: String): String =
            checkNotNull(PreferenceManager.getDefaultSharedPreferences(context).all[key] as? String)

        private suspend fun restoreUnsetStorage(
            context: Context,
            storage: StorageManager,
            tree: SetupTree,
            baseline: Map<String, *>,
            report: JSONObject,
        ) {
            val preference = Injekt.get<StoragePreferences>().baseStorageDirectory
            val shared = PreferenceManager.getDefaultSharedPreferences(context)
            check(preference is AndroidPreference<*>)
            check(
                AndroidPreference::class.java.getDeclaredField("preferences")
                    .apply { isAccessible = true }.get(preference) === shared,
            ) { "ACTUAL_DEFAULT_PREFERENCE_BACKEND_REQUIRED" }
            check(preferences(context) - preference.key() == baseline)
            val present = preference.isSet()
            if (present) {
                tree.requireStoredValue(storedString(context, preference.key()))
                check(UniFile.fromUri(context, preference.defaultValue().toUri())?.exists() != true)
                val committed = shared.edit().remove(preference.key()).commit()
                if (committed) {
                    report.put(
                        "storagePreferenceRemoveCommitSuccesses",
                        report.getInt("storagePreferenceRemoveCommitSuccesses") + 1,
                    )
                }
                check(committed) { "OWNED_STORAGE_KEY_SYNCHRONOUS_REMOVE_REQUIRED" }
            }
            withTimeout(20_000) {
                while (preference.isSet() || preferences(context) != baseline ||
                    StorageManager::class.java.getDeclaredField("baseDir")
                        .apply { isAccessible = true }.get(storage) != null
                ) {
                    delay(25)
                }
            }
        }
        private fun requireModels(context: Context, preferences: TranslationPreferences) {
            check(TranslationEngineConfig.modelsResolvable(context))
            check(!TranslationEngineConfig.modelsOutdated(context))
            check(!TranslationEngineConfig.isProviderBaseMissing(preferences))
        }
        private fun modelMetadata(context: Context): Map<String, List<Long>> {
            val directory = TranslationEngineConfig.downloadedDir(context).canonicalFile
            check(
                directory.parentFile == context.filesDir.canonicalFile &&
                    directory.name == "models",
            )
            val files = checkNotNull(directory.listFiles())
            check(files.size <= 64 && files.all { it.isFile && it.canonicalFile == it })
            return files.associate { it.name to listOf(it.length(), it.lastModified()) }
        }
        private fun retainFailure(prior: Throwable?, next: Throwable): Throwable {
            if (prior == null || prior === next) return prior ?: next
            val critical = next is CancellationException || next is Error
            val previousCritical = prior is CancellationException || prior is Error
            return if (critical && !previousCritical) {
                next.apply { addSuppressed(prior) }
            } else {
                prior.apply { addSuppressed(next) }
            }
        }
        private suspend fun awaitIdle(context: Context) {
            withTimeout(120_000) {
                while (true) {
                    val noActivity = withContext(Dispatchers.Main.immediate) {
                        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                        Stage.values().filter { it != Stage.DESTROYED }.all {
                            monitor.getActivitiesInStage(it).isEmpty()
                        }
                    }
                    if (noActivity) {
                        val idle = try {
                            NativeDiagnosticIdleGuard.requireIdle(context)
                            true
                        } catch (error: IllegalStateException) {
                            if (error is CancellationException) throw error
                            false
                        }
                        if (idle) return@withTimeout
                    }
                    delay(100)
                }
            }
        }
    }
}
