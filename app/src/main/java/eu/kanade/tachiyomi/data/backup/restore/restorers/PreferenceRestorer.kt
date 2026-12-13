package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import android.util.Log
import eu.kanade.tachiyomi.data.backup.SourcePreferenceBackupPolicy
import eu.kanade.tachiyomi.data.backup.TranslationCredentialBackupPolicy
import eu.kanade.tachiyomi.data.backup.TranslationSettingsRestoreFence
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.library.LibraryUpdateJob
import eu.kanade.tachiyomi.source.sourcePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.plusAssign
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class PreferenceRestorer(
    private val context: Context,
    private val getCategories: GetCategories = Injekt.get(),
    private val preferenceStore: PreferenceStore = Injekt.get(),
    private val sourcePreferenceStoreResolver: (String) -> PreferenceStore = {
        AndroidPreferenceStore(context, sourcePreferences(it))
    },
    private val onAppPreferencesRestored: () -> Unit = {
        LibraryUpdateJob.setupTask(context)
        BackupCreateJob.setupTask(context)
    },
) {
    suspend fun restoreApp(
        preferences: List<BackupPreference>,
        backupCategories: List<BackupCategory>?,
        includePrivatePreferences: Boolean = false,
    ) {
        TranslationSettingsRestoreFence.application.beginRestore().use {
            currentCoroutineContext().ensureActive()
            restorePreferences(
                toRestore = TranslationCredentialBackupPolicy.prepareRestore(
                    preferences = preferences,
                    store = preferenceStore,
                    includePrivatePreferences = includePrivatePreferences,
                ),
                preferenceStore = preferenceStore,
                backupCategories = backupCategories,
                includePrivatePreferences = includePrivatePreferences,
                sensitiveKeys = DEVICE_SECURITY_AND_DIAGNOSTIC_KEYS,
            )
            currentCoroutineContext().ensureActive()
            onAppPreferencesRestored()
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun restoreSource(
        preferences: List<BackupSourcePreferences>,
        includePrivatePreferences: Boolean = false,
    ) {
        preferences.forEach {
            // A backup must not select arbitrary preference files, including app credentials.
            if (!SourcePreferenceBackupPolicy.isValidSourceKey(it.sourceKey)) return@forEach
            val sourcePrefs = sourcePreferenceStoreResolver(it.sourceKey)
            restorePreferences(
                toRestore = SourcePreferenceBackupPolicy.prepareSourceRestore(
                    preferences = it.prefs,
                    store = sourcePrefs,
                    includePrivatePreferences = includePrivatePreferences,
                ),
                preferenceStore = sourcePrefs,
                includePrivatePreferences = includePrivatePreferences,
            )
        }
    }

    private suspend fun restorePreferences(
        toRestore: List<BackupPreference>,
        preferenceStore: PreferenceStore,
        backupCategories: List<BackupCategory>? = null,
        includePrivatePreferences: Boolean = false,
        sensitiveKeys: Set<String> = emptySet(),
    ) {
        val allCategories = if (backupCategories != null) getCategories.await() else emptyList()
        val categoriesByName = allCategories.associateBy { it.name }
        val backupCategoriesById = backupCategories?.associateBy { it.id.toString() }.orEmpty()
        val prefs = preferenceStore.getAll()
        toRestore.forEach { (key, value) ->
            if (Preference.isAppState(key)) return@forEach
            if (!includePrivatePreferences && (Preference.isPrivate(key) || key in sensitiveKeys)) return@forEach
            try {
                when (value) {
                    is IntPreferenceValue -> {
                        if (prefs[key] is Int?) {
                            val newValue = if (key == LibraryPreferences.DEFAULT_CATEGORY_PREF_KEY) {
                                if (value.value <= 0) {
                                    value.value
                                } else {
                                    backupCategoriesById[value.value.toString()]
                                        ?.let { categoriesByName[it.name]?.id?.toInt() }
                                }
                            } else {
                                value.value
                            }

                            newValue?.let { preferenceStore.getInt(key).set(it) }
                        }
                    }
                    is LongPreferenceValue -> {
                        if (prefs[key] is Long?) {
                            preferenceStore.getLong(key).set(value.value)
                        }
                    }
                    is FloatPreferenceValue -> {
                        if (prefs[key] is Float?) {
                            preferenceStore.getFloat(key).set(value.value)
                        }
                    }
                    is StringPreferenceValue -> {
                        if (prefs[key] is String?) {
                            preferenceStore.getString(key).set(value.value)
                        }
                    }
                    is BooleanPreferenceValue -> {
                        if (prefs[key] is Boolean?) {
                            preferenceStore.getBoolean(key).set(value.value)
                        }
                    }
                    is StringSetPreferenceValue -> {
                        if (prefs[key] is Set<*>?) {
                            val restored = restoreCategoriesPreference(
                                key = key,
                                value = value.value,
                                preferenceStore = preferenceStore,
                                categoriesRestored = backupCategories != null,
                                backupCategoriesById = backupCategoriesById,
                                categoriesByName = categoriesByName,
                            )
                            if (!restored) preferenceStore.getStringSet(key).set(value.value)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("PreferenceRestorer", "Failed to restore preference <$key>", e)
            }
        }
    }

    private fun restoreCategoriesPreference(
        key: String,
        value: Set<String>,
        preferenceStore: PreferenceStore,
        categoriesRestored: Boolean,
        backupCategoriesById: Map<String, BackupCategory>,
        categoriesByName: Map<String, Category>,
    ): Boolean {
        val categoryPreferences = LibraryPreferences.categoryPreferenceKeys +
            DownloadPreferences.categoryPreferenceKeys +
            TranslationPreferences.categoryPreferenceKeys
        if (key !in categoryPreferences) return false
        if (!categoriesRestored) return true

        val uncategorizedId = Category.UNCATEGORIZED_ID.toString()
        val ids = value.mapNotNullTo(LinkedHashSet()) { id ->
            if (id == uncategorizedId) {
                uncategorizedId
            } else {
                backupCategoriesById[id]?.name?.let { name ->
                    categoriesByName[name]?.id?.toString()
                }
            }
        }

        preferenceStore.getStringSet(key).set(ids)
        return true
    }

    private companion object {
        val DEVICE_SECURITY_AND_DIAGNOSTIC_KEYS = setOf(
            "use_biometric_lock",
            "lock_app_after",
            "secure_screen_v2",
            "hide_notification_content",
            "verbose_logging",
            "translation_diagnostic_log",
            "doh_provider",
            "translation_privacy_ack",
            "translation_enabled",
            "translation_live",
            "extension_installer",
        )
    }
}
