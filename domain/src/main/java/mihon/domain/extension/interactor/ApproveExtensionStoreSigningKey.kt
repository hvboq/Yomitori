package mihon.domain.extension.interactor

import mihon.domain.extension.repository.ExtensionStoreRepository

class ApproveExtensionStoreSigningKey(
    private val repository: ExtensionStoreRepository,
) {
    suspend operator fun invoke(indexUrl: String, expectedSigningKey: String): Result<Unit> {
        return repository.approveSigningKey(indexUrl, expectedSigningKey)
    }
}
