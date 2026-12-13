package eu.kanade.presentation.manga.components

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.data.translation.GlossaryEditorSnapshot
import eu.kanade.tachiyomi.data.translation.GlossaryError
import eu.kanade.tachiyomi.data.translation.GlossarySaveResult
import eu.kanade.tachiyomi.data.translation.GlossaryStoreException
import eu.kanade.tachiyomi.data.translation.GlossaryTextFormat
import eu.kanade.tachiyomi.data.translation.MangaGlossaryKey
import eu.kanade.tachiyomi.data.translation.MangaTranslationGlossaryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.GlossaryValidationException
import li.joye.yakuyomi.engine.TranslationPromptOptions
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal class SettingsTranslationGlossaryViewModel : ViewModel() {
    var editor by mutableStateOf<GlossaryEditorState?>(null)
}

internal class GlossaryEditorState(val key: MangaGlossaryKey?) {
    var snapshot by mutableStateOf<GlossaryEditorSnapshot?>(null)
    var terms by mutableStateOf(emptyList<GlossaryEntry>())
    var style by mutableStateOf("")
    var revision by mutableStateOf<String?>(null)
    var editing by mutableStateOf<Int?>(null)
    var returnFocus by mutableStateOf(false)
    var source by mutableStateOf("")
    var target by mutableStateOf("")
    var note by mutableStateOf("")
    var bulk by mutableStateOf<String?>(null)
    var imported by mutableStateOf<GlossaryTextFormat.Result?>(null)
    var exporting by mutableStateOf(false)
    var defaultsVisible by mutableStateOf(false)
    var clear by mutableStateOf(false)
    var discard by mutableStateOf(false)
    var error by mutableStateOf<StringResource?>(null)
    var validation by mutableStateOf<GlossaryValidationException?>(null)
    var reload by mutableStateOf(0)
    var saving by mutableStateOf(false)
    private var original = TranslationPromptOptions.EMPTY
    val dirty get() = terms != original.glossary || style != original.styleNote || editing != null || bulk != null

    fun loaded(value: GlossaryEditorSnapshot) {
        if (snapshot == null) {
            original = value.own
            terms = original.glossary
            style = original.styleNote
            revision = value.revision
        }
        snapshot = value
    }

    fun adoptAfterUnconfirmedSave(attempted: TranslationPromptOptions, value: GlossaryEditorSnapshot) {
        snapshot = value
        if (value.own != attempted) {
            error = MR.strings.translation_glossary_conflict
            return
        }
        original = value.own
        revision = value.revision
    }

    fun edit(index: Int, entry: GlossaryEntry? = null) {
        returnFocus = true
        editing = index
        source = entry?.source.orEmpty()
        target = entry?.target.orEmpty()
        note = entry?.note.orEmpty()
        error = null
        validation = null
    }

    fun acceptRow() {
        val index = editing ?: return
        val updated = terms.toMutableList()
        val row = GlossaryEntry(source, target, note)
        if (index == updated.size) updated.add(row) else updated[index] = row
        terms = TranslationPromptOptions(updated).glossary
        editing = null
        error = null
        validation = null
    }

    fun applyImport() {
        imported?.terms?.let {
            terms = it
            imported = null
            bulk = null
            error = null
            validation = null
        }
    }

    fun clearDraft() {
        terms = emptyList()
        style = ""
        clear = false
        error = null
        validation = null
    }
}

private fun validationReason(reason: String) = when (reason) {
    "invalid_line" -> MR.strings.translation_glossary_invalid_line
    "required" -> MR.strings.translation_glossary_required
    "encoding" -> MR.strings.translation_glossary_invalid_text
    "duplicate" -> MR.strings.translation_glossary_duplicate
    else -> MR.strings.translation_glossary_limit
}

@Composable
private fun validationMessage(field: String, reason: String): String {
    val label = when (field) {
        "source" -> MR.strings.translation_glossary_source
        "target" -> MR.strings.translation_glossary_target
        "note" -> MR.strings.translation_glossary_note
        "style" -> MR.strings.translation_glossary_style
        else -> null
    }
    val message = stringResource(validationReason(reason))
    return if (label == null) message else stringResource(label) + " · " + message
}

@Composable
internal fun TranslationGlossaryEditor(state: GlossaryEditorState, onClose: () -> Unit) {
    val store = remember { Injekt.get<MangaTranslationGlossaryStore>() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    fun dismiss() {
        if (!state.saving) {
            if (state.dirty) state.discard = true else onClose()
        }
    }
    LaunchedEffect(state, state.reload) {
        try {
            store.observeEditor(state.key).collect { state.loaded(it) }
        } catch (failure: GlossaryStoreException) {
            state.error = if (failure.error == GlossaryError.FUTURE_SCHEMA) {
                MR.strings.translation_glossary_unsupported_version
            } else {
                MR.strings.translation_glossary_read_error
            }
        }
    }
    // The screen ViewModel owns every draft. The dialog must never snapshot term values into a Bundle.
    AdaptiveSheet(onDismissRequest = ::dismiss, enableImplicitDismiss = false) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Column(Modifier.fillMaxWidth().imePadding().padding(16.dp)) {
                val global = state.key == null
                val title = if (global) {
                    MR.strings.translation_glossary_default_title
                } else {
                    MR.strings.translation_glossary_title
                }
                val clearLabel = if (global) {
                    MR.strings.translation_glossary_clear_global
                } else {
                    MR.strings.translation_glossary_clear_manga
                }
                Text(
                    stringResource(title),
                    style = MaterialTheme.typography.titleLarge,
                )
                val snapshot = state.snapshot
                val rowEditor = state.editing != null
                val bulkEditor = state.bulk != null
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (rowEditor) {
                        val focus = remember { FocusRequester() }
                        LaunchedEffect(state.editing) { focus.requestFocus() }
                        GlossaryField(state.source, {
                            state.source = it
                        }, MR.strings.translation_glossary_source, Modifier.focusRequester(focus))
                        GlossaryField(state.target, { state.target = it }, MR.strings.translation_glossary_target)
                        GlossaryField(state.note, { state.note = it }, MR.strings.translation_glossary_note)
                    } else if (bulkEditor) {
                        GlossaryField(state.bulk.orEmpty(), {
                            state.bulk = it
                            state.imported = null
                        }, MR.strings.translation_glossary_bulk_label, limit = MangaTranslationGlossaryStore.MAX_FILE)
                        Text(stringResource(MR.strings.translation_glossary_bulk_hint))
                        state.imported?.let { result ->
                            for (issue in result.issues) {
                                ErrorText(
                                    stringResource(
                                        MR.strings.translation_glossary_bulk_error,
                                        issue.line,
                                        validationMessage(issue.field, issue.reason),
                                    ),
                                )
                            }
                            if (result.additionalErrors >
                                0
                            ) {
                                ErrorText(
                                    stringResource(
                                        MR.strings.translation_glossary_more_errors,
                                        result.additionalErrors,
                                    ),
                                )
                            }
                        }
                    } else if (state.exporting) {
                        val formatted = remember(state.terms) { GlossaryTextFormat.format(state.terms) }
                        SelectionContainer { Text(formatted) }
                        TextButton(onClick = {
                            val clip = ClipData.newPlainText("", formatted)
                            clip.description.extras =
                                PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                        }) { Text(stringResource(MR.strings.copy)) }
                    } else if (snapshot != null) {
                        val draft = remember(state.terms, state.style) {
                            try {
                                TranslationPromptOptions(state.terms, state.style)
                            } catch (_: GlossaryValidationException) {
                                null
                            }
                        }
                        if (draft != null && !global) {
                            val summary = remember(snapshot, draft) { snapshot.preview(draft).second }
                            Text(
                                stringResource(
                                    MR.strings.translation_glossary_scope_summary,
                                    summary.local,
                                    summary.inherited,
                                    summary.overridden,
                                ),
                            )
                            if (summary.omitted >
                                0
                            ) {
                                Text(stringResource(MR.strings.translation_glossary_omitted, summary.omitted))
                            }
                            if (summary.inheritedStyle) {
                                Text(
                                    stringResource(MR.strings.translation_glossary_style_inherited),
                                )
                            }
                            if (summary.localStyle) Text(stringResource(MR.strings.translation_glossary_style_override))
                            if (!snapshot.defaults.isEmpty()) {
                                GlossaryButton(MR.strings.translation_glossary_defaults_preview) {
                                    state.defaultsVisible =
                                        !state.defaultsVisible
                                }
                            }
                            if (state.defaultsVisible) {
                                Text(snapshot.defaults.styleNote)
                                snapshot.defaults.glossary.forEach { entry ->
                                    Text("${entry.source} = ${entry.target}")
                                    if (state.terms.none { it.sourceKey == entry.sourceKey }) {
                                        GlossaryButton(MR.strings.translation_glossary_override_term) {
                                            state.edit(state.terms.size, entry)
                                        }
                                    }
                                }
                            }
                        }
                        if (state.terms.isEmpty()) Text(stringResource(MR.strings.translation_glossary_empty))
                        state.terms.forEachIndexed { index, entry ->
                            Text("${entry.source} = ${entry.target}")
                            if (entry.note.isNotEmpty()) Text(entry.note)
                            Row {
                                TextButton(onClick = { state.edit(index, entry) }) {
                                    Text(
                                        stringResource(
                                            MR.strings.translation_glossary_edit_term,
                                            index + 1,
                                        ),
                                    )
                                }
                                TextButton(onClick = {
                                    state.terms = state.terms - entry
                                    state.returnFocus = true
                                }) {
                                    Text(
                                        stringResource(
                                            MR.strings.translation_glossary_delete_term,
                                            index + 1,
                                        ),
                                    )
                                }
                            }
                        }
                        val addFocus = remember { FocusRequester() }
                        LaunchedEffect(state.returnFocus) {
                            if (state.returnFocus) {
                                addFocus.requestFocus()
                                state.returnFocus = false
                            }
                        }
                        TextButton(onClick = {
                            state.edit(state.terms.size)
                        }, modifier = Modifier.focusRequester(addFocus)) {
                            Text(stringResource(MR.strings.translation_glossary_add_term))
                        }
                        GlossaryField(state.style, { state.style = it }, MR.strings.translation_glossary_style)
                        Text(stringResource(MR.strings.translation_glossary_style_hint))
                        GlossaryButton(MR.strings.translation_glossary_import_terms) { state.bulk = "" }
                        GlossaryButton(MR.strings.translation_glossary_export_terms) { state.exporting = true }
                        GlossaryButton(
                            clearLabel,
                        ) {
                            state.clear =
                                true
                        }
                        Text(stringResource(MR.strings.translation_glossary_storage_help))
                        Text(stringResource(MR.strings.translation_glossary_applies_next))
                        Text(stringResource(MR.strings.translation_glossary_disclosure))
                    } else if (state.error == null) {
                        CircularProgressIndicator()
                    }
                    state.error?.let { reason ->
                        val validation = state.validation?.takeIf { validationReason(it.reason) == reason }
                        if (validation == null) {
                            ErrorText(stringResource(reason))
                        } else {
                            val message = validationMessage(validation.field, validation.reason)
                            val rows = listOfNotNull(validation.previousRow, validation.row)
                            if (rows.isEmpty()) ErrorText(message)
                            for (row in rows) {
                                ErrorText(stringResource(MR.strings.translation_glossary_bulk_error, row, message))
                            }
                        }
                        if (!rowEditor && !bulkEditor) {
                            GlossaryButton(MR.strings.translation_glossary_reload) {
                                state.snapshot = null
                                state.error = null
                                state.validation = null
                                state.reload++
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(enabled = !state.saving, onClick = {
                        when {
                            rowEditor -> {
                                state.editing = null
                                state.error = null
                                state.validation = null
                            }
                            bulkEditor -> {
                                state.bulk = null
                                state.imported = null
                            }
                            state.exporting -> state.exporting = false
                            else -> dismiss()
                        }
                    }) { Text(stringResource(MR.strings.action_cancel)) }
                    if (!state.exporting) {
                        TextButton(enabled = snapshot != null && !state.saving, onClick = {
                            try {
                                state.validation = null
                                when {
                                    rowEditor -> state.acceptRow()
                                    bulkEditor -> if (state.imported?.terms == null) {
                                        state.imported = GlossaryTextFormat.parse(state.bulk.orEmpty())
                                    } else {
                                        state.applyImport()
                                    }
                                    else -> {
                                        val options = TranslationPromptOptions(state.terms, state.style)
                                        state.error = null
                                        state.saving = true
                                        scope.launch {
                                            try {
                                                when (store.save(state.key, state.revision, options)) {
                                                    GlossarySaveResult.SAVED -> onClose()
                                                    GlossarySaveResult.CONFLICT -> {
                                                        state.validation = null
                                                        state.error = MR.strings.translation_glossary_conflict
                                                    }
                                                    GlossarySaveResult.DURABILITY_UNCONFIRMED -> {
                                                        state.validation = null
                                                        state.error = MR.strings.translation_glossary_save_error
                                                        try {
                                                            state.adoptAfterUnconfirmedSave(
                                                                options,
                                                                store.openEditor(state.key),
                                                            )
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (_: GlossaryStoreException) {
                                                        }
                                                    }
                                                }
                                            } catch (failure: GlossaryStoreException) {
                                                state.validation = null
                                                state.error =
                                                    if (failure.error ==
                                                        GlossaryError.FUTURE_SCHEMA
                                                    ) {
                                                        MR.strings.translation_glossary_unsupported_version
                                                    } else {
                                                        MR.strings.translation_glossary_save_error
                                                    }
                                            } finally {
                                                state.saving = false
                                            }
                                        }
                                    }
                                }
                            } catch (error: GlossaryValidationException) {
                                state.validation = error
                                state.error = validationReason(error.reason)
                            }
                        }) {
                            val parsed = state.imported?.terms
                            Text(
                                when {
                                    bulkEditor && parsed != null -> stringResource(
                                        MR.strings.translation_glossary_bulk_preview,
                                        parsed.size,
                                    )
                                    bulkEditor -> stringResource(MR.strings.translation_glossary_import_terms)
                                    rowEditor -> stringResource(MR.strings.action_ok)
                                    else -> stringResource(MR.strings.action_save)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
    if (state.discard || state.clear) {
        val discard = state.discard
        fun cancel() {
            state.discard = false
            state.clear = false
        }
        AlertDialog(
            onDismissRequest = ::cancel,
            text = {
                Text(
                    stringResource(
                        when {
                            discard -> MR.strings.translation_glossary_discard
                            state.key == null -> MR.strings.translation_glossary_clear_global_body
                            else -> MR.strings.translation_glossary_clear_manga_body
                        },
                    ),
                )
            },
            dismissButton = { GlossaryButton(MR.strings.action_cancel, ::cancel) },
            confirmButton = {
                GlossaryButton(
                    if (discard) MR.strings.translation_glossary_discard_action else MR.strings.action_clear,
                ) {
                    if (discard) onClose() else state.clearDraft()
                }
            },
        )
    }
}

@Composable
private fun GlossaryField(
    value: String,
    change: (String) -> Unit,
    label: StringResource,
    modifier: Modifier = Modifier,
    limit: Int = 4096,
) {
    val fieldLabel = stringResource(label)
    var oversized by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = {
            oversized = it.length > limit
            if (!oversized) change(it)
        },
        isError = oversized,
        supportingText = if (oversized) {
            { ErrorText(stringResource(MR.strings.translation_glossary_limit)) }
        } else {
            null
        },
        modifier = modifier.fillMaxWidth().semantics { contentDescription = fieldLabel },
        label = { Text(fieldLabel) },
    )
}

@Composable
private fun ErrorText(message: String) {
    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun GlossaryButton(label: StringResource, action: () -> Unit) {
    TextButton(onClick = action) { Text(stringResource(label)) }
}
