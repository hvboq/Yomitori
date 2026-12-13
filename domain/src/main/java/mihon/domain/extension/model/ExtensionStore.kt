package mihon.domain.extension.model

data class ExtensionStore(
    val indexUrl: String,
    val name: String,
    val badgeLabel: String,
    val signingKey: String,
    val contact: Contact,
    val isLegacy: Boolean,
    val extensionListUrl: String?,
    val isSigningKeyTrusted: Boolean = false,
    val pendingSigningKey: String? = null,
) {
    val hasValidSigningKey: Boolean
        get() = isValidSigningKey(signingKey)

    val hasPendingSigningKey: Boolean
        get() = isValidSigningKey(pendingSigningKey) && pendingSigningKey != signingKey

    val approvableSigningKey: String?
        get() = when {
            !isSigningKeyTrusted && hasValidSigningKey -> signingKey
            isSigningKeyTrusted && hasPendingSigningKey -> pendingSigningKey
            else -> null
        }

    data class Contact(
        val website: String,
        val discord: String?,
    )

    companion object {
        const val NO_SIGNING_KEY = "NO_SIGNING_KEY"

        private val sha256 = Regex("[0-9A-Fa-f]{64}")

        fun isValidSigningKey(signingKey: String?): Boolean = signingKey != null && sha256.matches(signingKey)
    }
}
