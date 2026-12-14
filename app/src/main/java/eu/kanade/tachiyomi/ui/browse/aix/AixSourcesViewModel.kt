package eu.kanade.tachiyomi.ui.browse.aix

import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import logcat.LogPriority
import mihon.core.viewmodel.StateViewModel
import mihon.source.aidoku.AixImportPreview
import mihon.source.aidoku.AixInstalledPackage
import mihon.source.aidoku.AixSourceManager
import mihon.source.aidoku.AixUriPolicy
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicInteger

class AixSourcesViewModel(
    private val app: Application = Injekt.get(),
    private val aixSourceManager: AixSourceManager = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
) : StateViewModel<AixSourcesViewModel.State>(State()) {

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()
    private val activeImports = AtomicInteger(0)

    init {
        viewModelScope.launchIO {
            combine(
                aixSourceManager.installedPackagesFlow,
                sourcePreferences.showNsfwSource.changes(),
            ) { packages, showNsfw ->
                packages.sortedBy { it.name.lowercase() } to showNsfw
            }.collectLatest { (packages, showNsfw) ->
                mutableState.update {
                    it.copy(
                        packages = packages,
                        showNsfwSources = showNsfw,
                    )
                }
            }
        }
    }

    fun getIcon(sourceId: Long) = aixSourceManager.getIconForSource(sourceId)

    fun importInitialUri(uriString: String) {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
        viewModelScope.launchIO {
            if (!AixUriPolicy.isSafeExternalAixUri(app, uri)) {
                _events.send(Event.ImportFailed(app.stringResource(MR.strings.aix_sources_unsafe_uri)))
                return@launchIO
            }
            try {
                val preview = aixSourceManager.inspectFromUri(uri)
                mutableState.update {
                    it.copy(pendingExternalImport = PendingExternalImport(uri = uri, preview = preview))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to inspect external .aix package from $uri" }
                _events.send(Event.ImportFailed(e.message ?: e::class.java.simpleName))
            }
        }
    }

    fun dismissPendingExternalImport() {
        mutableState.update { it.copy(pendingExternalImport = null) }
    }

    fun confirmPendingExternalImport(clearPreferences: Boolean) {
        val pending = state.value.pendingExternalImport ?: return
        mutableState.update { it.copy(pendingExternalImport = null) }
        importUris(
            uris = listOf(pending.uri),
            clearExistingPreferences = clearPreferences,
            expectedSha256 = pending.preview.sha256,
        )
    }

    fun importUris(
        uris: List<Uri>,
        clearExistingPreferences: Boolean = false,
        expectedSha256: String? = null,
    ) {
        if (uris.isEmpty()) return
        activeImports.incrementAndGet()
        mutableState.update { it.copy(isImporting = true) }
        viewModelScope.launchIO {
            try {
                for (uri in uris) {
                    try {
                        val pkg = aixSourceManager.importFromUri(
                            uri = uri,
                            clearExistingPreferences = clearExistingPreferences,
                            expectedSha256 = expectedSha256,
                        )
                        _events.send(Event.ImportSuccess(pkg.name, pkg.version))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e) { "Failed to import .aix package from $uri" }
                        _events.send(Event.ImportFailed(e.message ?: e::class.java.simpleName))
                    }
                }
            } finally {
                if (activeImports.decrementAndGet() <= 0) {
                    mutableState.update { it.copy(isImporting = false) }
                }
            }
        }
    }

    fun uninstall(pkg: AixInstalledPackage) {
        viewModelScope.launchIO {
            val removed = aixSourceManager.uninstall(pkg.sourceId)
            if (removed) {
                _events.send(Event.Uninstalled(pkg.name))
            }
        }
    }

    data class PendingExternalImport(
        val uri: Uri,
        val preview: AixImportPreview,
    )

    data class State(
        val packages: List<AixInstalledPackage> = emptyList(),
        val showNsfwSources: Boolean = true,
        val isImporting: Boolean = false,
        val pendingExternalImport: PendingExternalImport? = null,
    )

    sealed interface Event {
        data class ImportSuccess(val name: String, val version: Int) : Event
        data class ImportFailed(val reason: String) : Event
        data class Uninstalled(val name: String) : Event
    }
}
