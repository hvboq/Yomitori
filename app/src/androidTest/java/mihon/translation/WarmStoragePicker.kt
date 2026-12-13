package mihon.translation

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.core.net.toUri
import androidx.test.core.app.ActivityScenario
import eu.kanade.presentation.more.settings.screen.SettingsDataScreen
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.testprovider.HitomiOemPickerActivity
import tachiyomi.core.common.preference.Preference
import java.util.UUID

/** The host creates and later removes this empty folder. The picker writes an isolated preference. */
internal suspend fun withPickedEmptyModelFolder(
    context: Context,
    preference: Preference<String>,
    runId: String,
    checkService: suspend () -> Unit,
) {
    val uuid = UUID.fromString(runId)
    require(uuid.toString() == runId && context.packageName == "app.yomitori.yakuyomi.audit")
    val session = HitomiOemPickerActivity.Session(uuid)
    val authority = "com.android.externalstorage.documents"
    val root = "primary:Download/${session.folderName}"
    val tree = DocumentsContract.buildTreeDocumentUri(authority, root)
    val resolver = context.contentResolver
    fun grants() = resolver.persistedUriPermissions.associate {
        it.uri to Triple(it.isReadPermission, it.isWritePermission, it.persistedTime)
    }
    fun requireEmptyTree() {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root)
        resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null).use {
            check(it != null && it.count == 0)
        }
    }
    val originalGrants = grants()
    val original = preference.get()
    check(tree !in originalGrants && preference.isSet())
    HitomiOemPickerActivity.install(session)
    try {
        val intent = Intent(context, HitomiOemPickerActivity::class.java)
            .putExtra(HitomiOemPickerActivity.EXTRA_SESSION, runId)
        val prewarm = HitomiOemPrewarmLease()
        try {
            ActivityScenario.launch<HitomiOemPickerActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        val picker = SettingsDataScreen.storageLocationPicker(preference)
                        LaunchedEffect(Unit) { picker.launch(DocumentsContract.buildDocumentUri(authority, root)) }
                    }
                }
                withTimeout(60_000) { while (preference.get() == original) delay(100) }
            }
        } finally {
            withContext(NonCancellable) {
                prewarm.awaitHostBackground()
                prewarm.restore()
            }
        }
        val selected = preference.get().toUri()
        check(selected == DocumentsContract.buildDocumentUriUsingTree(tree, root))
        val acquired = grants()
        check(acquired - tree == originalGrants && acquired[tree]?.let { it.first && it.second } == true)
        requireEmptyTree()
        checkService()
    } finally {
        try {
            preference.set(original)
            val grant = grants()[tree]
            if (grant != null) {
                try {
                    requireEmptyTree()
                } finally {
                    val read = if (grant.first) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0
                    val write = if (grant.second) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
                    resolver.releasePersistableUriPermission(tree, read or write)
                }
            }
            check(grants() == originalGrants)
        } finally {
            HitomiOemPickerActivity.uninstall(session)
        }
    }
}
