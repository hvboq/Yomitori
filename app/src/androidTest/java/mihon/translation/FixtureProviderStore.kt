package mihon.translation

import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore

/**
 * `isProviderConfigurationMissing` rejects a base-less editable provider (default `custom`) before
 * model resolution or page I/O, so fixtures that drive the public translate path must carry provider
 * values. `.invalid` is RFC 2606 reserved and never routable; the pair lives only in this in-memory
 * store and is not a user endpoint or model.
 */
internal fun fixtureProviderStore(tag: String): PreferenceStore {
    val values = mapOf(
        "translation_provider" to "custom",
        "translation_api_base" to "https://$tag.invalid/v1/",
        "translation_model" to "$tag-observer-only",
    )
    return object : PreferenceStore by InMemoryPreferenceStore(
        values.asSequence().map { (key, value) ->
            InMemoryPreferenceStore.InMemoryPreference(key, value, value)
        },
    ) {
        override fun getAll(): Map<String, *> = values.toMap()
    }
}
