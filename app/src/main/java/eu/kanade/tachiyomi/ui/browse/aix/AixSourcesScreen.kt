package eu.kanade.tachiyomi.ui.browse.aix

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesScreen
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import mihon.source.aidoku.AixInstalledPackage
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction

class AixSourcesScreen(
    private val initialUri: String? = null,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val viewModel = viewModel<AixSourcesViewModel>()
        val state by viewModel.state.collectAsState()
        val snackbarHostState = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()

        var pendingUninstall by remember { mutableStateOf<AixInstalledPackage?>(null) }
        var handledInitialUri by rememberSaveable(initialUri) { mutableStateOf(false) }

        val pickAixLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenMultipleDocuments(),
        ) { uris ->
            if (uris.isNotEmpty()) {
                viewModel.importUris(uris)
            }
        }

        LaunchedEffect(initialUri) {
            if (!handledInitialUri && !initialUri.isNullOrBlank()) {
                handledInitialUri = true
                viewModel.importInitialUri(initialUri)
            }
        }

        LaunchedEffect(Unit) {
            viewModel.events.collect { event ->
                val message = when (event) {
                    is AixSourcesViewModel.Event.ImportSuccess -> {
                        context.stringResource(MR.strings.aix_sources_import_success, event.name, event.version)
                    }
                    is AixSourcesViewModel.Event.ImportFailed -> {
                        context.stringResource(MR.strings.aix_sources_import_failed, event.reason)
                    }
                    is AixSourcesViewModel.Event.Uninstalled -> {
                        context.stringResource(MR.strings.aix_sources_uninstalled, event.name)
                    }
                }
                snackbarHostState.showSnackbar(message)
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.aix_sources_title),
                    navigateUp = navigator::pop,
                    actions = {
                        IconButton(
                            onClick = { pickAixLauncher.launch(arrayOf("*/*")) },
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = stringResource(MR.strings.aix_sources_add),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
            floatingActionButton = {
                FloatingActionButton(
                    onClick = { pickAixLauncher.launch(arrayOf("*/*")) },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = stringResource(MR.strings.aix_sources_add),
                    )
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { contentPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
            ) {
                if (state.isImporting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                if (state.packages.isEmpty()) {
                    EmptyScreen(
                        stringRes = MR.strings.aix_sources_empty,
                        actions = listOf(
                            EmptyScreenAction(
                                stringRes = MR.strings.aix_sources_add,
                                icon = Icons.Outlined.Add,
                                onClick = { pickAixLauncher.launch(arrayOf("*/*")) },
                            ),
                        ),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 88.dp),
                    ) {
                        items(
                            items = state.packages,
                            key = { it.sourceId },
                        ) { pkg ->
                            val icon = remember(pkg.sourceId, pkg.sha256) { viewModel.getIcon(pkg.sourceId) }
                            val isHiddenNsfw = pkg.isPrimarilyNsfw && !state.showNsfwSources
                            val hiddenMessage = stringResource(MR.strings.aix_sources_nsfw_hidden_hint)
                            AixPackageItem(
                                pkg = pkg,
                                icon = icon,
                                isHiddenNsfw = isHiddenNsfw,
                                onClick = {
                                    if (isHiddenNsfw) {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(hiddenMessage)
                                        }
                                    } else {
                                        navigator.push(
                                            BrowseSourceScreen(
                                                pkg.sourceId,
                                                BrowseSourceViewModel.Listing.Popular.query,
                                            ),
                                        )
                                    }
                                },
                                onClickSettings = {
                                    if (isHiddenNsfw) {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(hiddenMessage)
                                        }
                                    } else {
                                        navigator.push(SourcePreferencesScreen(pkg.sourceId))
                                    }
                                },
                                onClickUninstall = {
                                    pendingUninstall = pkg
                                },
                            )
                        }
                    }
                }
            }
        }

        pendingUninstall?.let { pkg ->
            AlertDialog(
                onDismissRequest = { pendingUninstall = null },
                title = { Text(text = stringResource(MR.strings.aix_sources_uninstall_title)) },
                text = {
                    Text(
                        text = stringResource(
                            MR.strings.aix_sources_uninstall_confirm,
                            pkg.name,
                            pkg.aidokuId,
                        ),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            viewModel.uninstall(pkg)
                            pendingUninstall = null
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_remove))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingUninstall = null }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        state.pendingExternalImport?.let { pending ->
            val preview = pending.preview
            val existing = preview.existingPackage
            val isReplacement = existing != null
            var clearPreferences by remember(preview.sha256, preview.sourceId) {
                mutableStateOf(existing != null && existing.sha256 != preview.sha256)
            }
            val shortHash = preview.sha256.take(16)
            AlertDialog(
                onDismissRequest = viewModel::dismissPendingExternalImport,
                title = {
                    Text(
                        text = stringResource(
                            if (isReplacement) {
                                MR.strings.aix_sources_replace_confirm_title
                            } else {
                                MR.strings.aix_sources_install_confirm_title
                            },
                        ),
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = if (existing != null) {
                                stringResource(
                                    MR.strings.aix_sources_replace_confirm_body,
                                    preview.name,
                                    preview.aidokuId,
                                    existing.version,
                                    preview.version,
                                    shortHash,
                                )
                            } else {
                                stringResource(
                                    MR.strings.aix_sources_install_confirm_body,
                                    preview.name,
                                    preview.aidokuId,
                                    preview.version,
                                    shortHash,
                                )
                            },
                        )
                        if (isReplacement) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { clearPreferences = !clearPreferences },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = clearPreferences,
                                    onCheckedChange = { clearPreferences = it },
                                )
                                Text(
                                    text = stringResource(MR.strings.aix_sources_replace_clear_prefs),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.confirmPendingExternalImport(clearPreferences = clearPreferences) },
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::dismissPendingExternalImport) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun AixPackageItem(
    pkg: AixInstalledPackage,
    icon: androidx.compose.ui.graphics.ImageBitmap?,
    isHiddenNsfw: Boolean,
    onClick: () -> Unit,
    onClickSettings: () -> Unit,
    onClickUninstall: () -> Unit,
) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = {
            if (icon != null) {
                Image(
                    bitmap = icon,
                    contentDescription = pkg.name,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Extension,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        headlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = pkg.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (pkg.isPrimarilyNsfw) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            text = stringResource(MR.strings.aix_sources_nsfw_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        MR.strings.aix_sources_meta,
                        pkg.aidokuId,
                        pkg.version,
                        pkg.effectiveLang,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isHiddenNsfw) {
                    Text(
                        text = stringResource(MR.strings.aix_sources_nsfw_hidden_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        trailingContent = {
            Row {
                if (pkg.hasConfigurableSettings) {
                    IconButton(onClick = onClickSettings) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(MR.strings.action_settings),
                        )
                    }
                }
                IconButton(onClick = onClickUninstall) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = stringResource(MR.strings.action_remove),
                    )
                }
            }
        },
    )
}
