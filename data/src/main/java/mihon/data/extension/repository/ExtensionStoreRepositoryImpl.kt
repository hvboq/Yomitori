package mihon.data.extension.repository

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import mihon.data.extension.service.ExtensionStoreService
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.data.subscribeToOne
import kotlin.coroutines.cancellation.CancellationException

class ExtensionStoreRepositoryImpl(
    private val service: ExtensionStoreService,
    private val database: Database,
) : ExtensionStoreRepository {
    override suspend fun insert(indexUrl: String): Result<Unit> {
        val fetched = service.fetch(indexUrl).getOrElse { return Result.failure(it) }
        val normalizedKey = fetched.signingKey.trim().lowercase()

        return runTransactionResult {
            val existingAtRequested = if (indexUrl != fetched.indexUrl) getOrNull(indexUrl) else null
            if (existingAtRequested != null && !existingAtRequested.matchesPinnedKey(normalizedKey)) {
                throw IllegalStateException("Extension store already exists")
            }

            val existingAtFetched = getOrNull(fetched.indexUrl)
            if (existingAtFetched != null && !existingAtFetched.matchesPinnedKey(normalizedKey)) {
                val message = if (existingAtFetched.isSigningKeyTrusted) {
                    "Extension store already exists with a different signing key"
                } else {
                    "Extension store already exists"
                }
                throw IllegalStateException(message)
            }

            saveStore(
                fetched.copy(
                    signingKey = normalizedKey,
                    isSigningKeyTrusted = ExtensionStore.isValidSigningKey(normalizedKey),
                    pendingSigningKey = null,
                ),
            )
            if (existingAtRequested != null && existingAtRequested.indexUrl != fetched.indexUrl) {
                database.extension_storeQueries.delete(existingAtRequested.indexUrl)
            }
        }
    }

    override suspend fun insertFromPreference(indexUrl: String, name: String) {
        database.transaction {
            if (getOrNull(indexUrl) != null) return@transaction
            saveStore(
                ExtensionStore(
                    indexUrl = indexUrl,
                    name = name,
                    badgeLabel = name,
                    signingKey = ExtensionStore.NO_SIGNING_KEY,
                    contact = ExtensionStore.Contact(website = indexUrl, discord = null),
                    isLegacy = false,
                    extensionListUrl = null,
                    isSigningKeyTrusted = false,
                    pendingSigningKey = null,
                ),
            )
        }
    }

    override suspend fun refreshAll() {
        try {
            getAll().forEach { store ->
                service.fetch(store.indexUrl)
                    .onSuccess { fetched ->
                        try {
                            applyRefresh(store, fetched)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) {
                                "Failed to refresh extension store '${store.name} (${redactUrl(store.indexUrl)})'"
                            }
                        }
                    }
                    .onFailure {
                        logcat(LogPriority.ERROR, it) {
                            "Failed to refresh extension store '${store.name} (${redactUrl(store.indexUrl)})'"
                        }
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
        }
    }

    override suspend fun approveSigningKey(indexUrl: String, expectedSigningKey: String): Result<Unit> {
        if (!ExtensionStore.isValidSigningKey(expectedSigningKey)) {
            return Result.failure(IllegalArgumentException("Extension store signing key is invalid"))
        }

        return runTransactionResult {
            val current = getOrNull(indexUrl) ?: throw IllegalStateException("Extension store not found")
            if (current.approvableSigningKey != expectedSigningKey) {
                throw IllegalStateException("Extension store signing key changed before approval")
            }

            saveStore(
                current.copy(
                    signingKey = expectedSigningKey.lowercase(),
                    isSigningKeyTrusted = true,
                    pendingSigningKey = null,
                ),
            )
        }
    }

    private suspend fun applyRefresh(initial: ExtensionStore, fetched: ExtensionStore) {
        val fetchedKey = fetched.signingKey.trim().lowercase()
        val fetchedValid = ExtensionStore.isValidSigningKey(fetchedKey)

        database.transaction {
            val current = getOrNull(initial.indexUrl) ?: return@transaction
            if (current != initial) return@transaction

            val isTrusted = current.isSigningKeyTrusted
            if (isTrusted && (!fetchedValid || fetchedKey != current.signingKey)) {
                saveStore(current.copy(pendingSigningKey = fetchedKey.takeIf { fetchedValid }))
                logcat(LogPriority.WARN) {
                    "Extension store '${current.name} (${redactUrl(current.indexUrl)})' " +
                        "signing key changed; keeping pinned key"
                }
                return@transaction
            }

            val nextKey = if (isTrusted) current.signingKey else fetchedKey
            val migrating = fetched.indexUrl != current.indexUrl
            val target = if (migrating) getOrNull(fetched.indexUrl) else current
            if (migrating && target != null && (!isTrusted || target.signingKey != nextKey)) {
                logcat(LogPriority.WARN) {
                    "Refusing to migrate extension store '${redactUrl(current.indexUrl)}' " +
                        "to existing '${redactUrl(fetched.indexUrl)}'"
                }
                return@transaction
            }

            saveStore(
                fetched.copy(
                    signingKey = nextKey,
                    isSigningKeyTrusted = isTrusted,
                    pendingSigningKey = null,
                ),
            )
            if (migrating) {
                database.extension_storeQueries.delete(current.indexUrl)
            }
        }
    }

    private suspend fun runTransactionResult(block: suspend () -> Unit): Result<Unit> {
        return try {
            database.transaction { block() }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun getOrNull(indexUrl: String): ExtensionStore? {
        return database.extension_storeQueries.get(indexUrl, ::extensionStoreMapper).awaitAsOneOrNull()
    }

    private suspend fun saveStore(store: ExtensionStore) {
        database.extension_storeQueries.save(
            indexUrl = store.indexUrl,
            name = store.name,
            badgeLabel = store.badgeLabel,
            signingKey = store.signingKey,
            contactWebsite = store.contact.website,
            contactDiscord = store.contact.discord,
            isLegacy = store.isLegacy,
            extensionListUrl = store.extensionListUrl,
            isSigningKeyTrusted = store.isSigningKeyTrusted,
            pendingSigningKey = store.pendingSigningKey,
        )
    }

    private fun ExtensionStore.matchesPinnedKey(key: String): Boolean {
        return isSigningKeyTrusted && signingKey == key
    }

    override suspend fun fetchExtensions(): List<Extension.Available> {
        return try {
            supervisorScope {
                getAll().map { store ->
                    async {
                        service.getExtensions(store).onFailure {
                            this@ExtensionStoreRepositoryImpl.logcat(LogPriority.ERROR, it) {
                                "Failed to fetch extensions for store '${store.name} (${redactUrl(store.indexUrl)})'"
                            }
                        }
                    }
                }
                    .awaitAll()
                    .flatMap { it.getOrDefault(emptyList()) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            emptyList()
        }
    }

    override suspend fun getAll(): List<ExtensionStore> {
        return database.extension_storeQueries.getAll(::extensionStoreMapper).awaitAsList()
    }

    override fun getAllAsFlow(): Flow<List<ExtensionStore>> {
        return database.extension_storeQueries.getAll(::extensionStoreMapper).subscribeToList()
    }

    override fun getCountAsFlow(): Flow<Long> {
        return database.extension_storeQueries
            .getCount()
            .subscribeToOne()
    }

    override suspend fun remove(indexUrl: String) {
        database.extension_storeQueries.delete(indexUrl)
    }

    private fun extensionStoreMapper(
        indexUrl: String,
        name: String,
        badgeLabel: String,
        signingKey: String,
        contactWebsite: String,
        contactDiscord: String?,
        isLegacy: Boolean,
        extensionListUrl: String?,
        isSigningKeyTrusted: Boolean,
        pendingSigningKey: String?,
    ): ExtensionStore = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = badgeLabel,
        signingKey = signingKey,
        contact = ExtensionStore.Contact(
            website = contactWebsite,
            discord = contactDiscord,
        ),
        isLegacy = isLegacy,
        extensionListUrl = extensionListUrl,
        isSigningKeyTrusted = isSigningKeyTrusted,
        pendingSigningKey = pendingSigningKey,
    )

    companion object {
        fun redactUrl(rawUrl: String): String {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return "<invalid-url>"
            return parsed.newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }
    }
}
