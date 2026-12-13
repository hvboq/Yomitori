package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import mihon.data.extension.model.sanitizeExtensionContactUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.data.Database
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class ExtensionStoreRestorer(
    private val database: Database = Injekt.get(),
) {

    suspend operator fun invoke(
        backupStore: BackupExtensionStore,
    ) {
        val indexUrl = requireHttpsStoreUrl(backupStore.indexUrl, "indexUrl")
        val extensionListUrl = backupStore.extensionListUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { requireHttpsStoreUrl(it, "extensionListUrl") }
        database.extension_storeQueries.upsertUntrustedFromBackup(
            indexUrl = indexUrl,
            name = backupStore.name,
            badgeLabel = backupStore.badgeLabel ?: backupStore.name,
            signingKey = backupStore.signingKey.trim(),
            contactWebsite = sanitizeExtensionContactUrl(backupStore.contactWebsite).orEmpty(),
            contactDiscord = sanitizeExtensionContactUrl(backupStore.contactDiscord),
            isLegacy = backupStore.isLegacy ?: true,
            extensionListUrl = extensionListUrl,
        )
    }

    private fun requireHttpsStoreUrl(rawUrl: String, fieldName: String): String {
        require(!rawUrl.any { it.isISOControl() }) {
            "Extension store $fieldName is not valid"
        }
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) {
            "Extension store $fieldName is not valid"
        }
        require(!trimmed.contains('#')) {
            "Extension store $fieldName must not contain a fragment"
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Extension store $fieldName is not valid")
        require(parsed.isHttps && parsed.host.isNotBlank()) {
            "Extension store $fieldName must use HTTPS"
        }
        require(parsed.encodedUsername.isEmpty() && parsed.encodedPassword.isEmpty()) {
            "Extension store $fieldName must not contain userinfo"
        }
        return trimmed
    }
}
