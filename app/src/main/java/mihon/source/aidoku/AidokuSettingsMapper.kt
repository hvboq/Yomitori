package mihon.source.aidoku

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.text.InputType
import androidx.core.net.toUri
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import dev.icerock.moko.resources.StringResource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.util.Locale

internal object AidokuSettingsMapper {

    fun populatePreferenceScreen(
        screen: PreferenceScreen,
        manifest: AixSourceJson,
        settings: List<AixSettingDef>,
        defaultsStore: AidokuDefaultsStore,
        prefs: SharedPreferences,
        onNotification: (String) -> Unit,
    ) {
        val context = screen.context

        // Synthesized language & baseUrl selectors matching AidokuRunner
        val languages = manifest.info.languages
        if (languages.size > 1) {
            val langTitles = languages.map { code ->
                val loc = Locale.forLanguageTag(code.replace('_', '-'))
                val display = loc.displayName.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
                if (display != null) "$display ($code)" else code
            }.toTypedArray()
            val langValues = languages.toTypedArray()

            if (manifest.config?.isSingleLanguageSelect == true) {
                ListPreference(context).apply {
                    key = "language"
                    title = resolveString(context, MR.strings.aix_setting_language, "Language")
                    dialogTitle = title
                    entries = langTitles
                    entryValues = langValues
                    val current = (defaultsStore.getRaw("language") as? AidokuDefaultValue.Str)?.value
                        ?: languages.first()
                    setDefaultValue(current)
                    summaryProvider = listSummaryProvider(subtitle = null)
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setOnPreferenceChangeListener { _, newVal ->
                        val str = newVal as? String ?: return@setOnPreferenceChangeListener false
                        prefs.edit().putString("language", str).apply()
                        true
                    }
                }.let(screen::addPreference)
            } else {
                val noneLabel = resolveString(context, MR.strings.aix_setting_none, "None")
                val langTitleMap = langValues.indices.associate { langValues[it] to langTitles[it] }
                MultiSelectListPreference(context).apply {
                    key = "languages"
                    title = resolveString(context, MR.strings.aix_setting_languages, "Languages")
                    dialogTitle = title
                    entries = langTitles
                    entryValues = langValues
                    val current = (defaultsStore.getRaw("languages") as? AidokuDefaultValue.StrList)?.values
                        ?: listOf(languages.first())
                    setDefaultValue(current.toSet())
                    summary = current.map { langTitleMap[it] ?: it }.joinToString(", ").ifEmpty { noneLabel }
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setOnPreferenceChangeListener { _, newVal ->
                        @Suppress("UNCHECKED_CAST")
                        val selected = (newVal as? Set<String>) ?: return@setOnPreferenceChangeListener false
                        prefs.edit().putStringSet("languages", LinkedHashSet(selected)).apply()
                        summary = selected.map { langTitleMap[it] ?: it }.joinToString(", ").ifEmpty { noneLabel }
                        true
                    }
                }.let(screen::addPreference)
            }
        }

        val allUrls = manifest.info.allUrls
        if (manifest.config?.allowsBaseUrlSelect == true && allUrls.size > 1) {
            ListPreference(context).apply {
                key = "url"
                title = resolveString(context, MR.strings.aix_setting_base_url, "Base URL")
                dialogTitle = title
                entries = allUrls.toTypedArray()
                entryValues = allUrls.toTypedArray()
                val current = (defaultsStore.getRaw("url") as? AidokuDefaultValue.Str)?.value ?: allUrls.first()
                setDefaultValue(current)
                summaryProvider = listSummaryProvider(subtitle = null)
                isIconSpaceReserved = false
                isSingleLineTitle = false
                setOnPreferenceChangeListener { _, newVal ->
                    val str = newVal as? String ?: return@setOnPreferenceChangeListener false
                    prefs.edit().putString("url", str).apply()
                    true
                }
            }.let(screen::addPreference)
        }

        addSettingItems(
            container = screen,
            rootScreen = screen,
            items = settings,
            defaultsStore = defaultsStore,
            prefs = prefs,
            onNotification = onNotification,
        )
    }

    private fun addSettingItems(
        container: PreferenceGroup,
        rootScreen: PreferenceScreen,
        items: List<AixSettingDef>,
        defaultsStore: AidokuDefaultsStore,
        prefs: SharedPreferences,
        onNotification: (String) -> Unit,
    ) {
        val context = rootScreen.context
        for (def in items) {
            when (def.type) {
                "group", "page" -> {
                    if (container === rootScreen) {
                        val footerText = if (def.title.isNotBlank()) {
                            (def.subtitle ?: def.footer)?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        val category = PreferenceCategory(context).apply {
                            title = def.title.ifBlank { def.subtitle ?: def.footer ?: def.key }
                            isIconSpaceReserved = false
                            isSingleLineTitle = false
                        }
                        container.addPreference(category)
                        addSettingItems(
                            container = category,
                            rootScreen = rootScreen,
                            items = def.items,
                            defaultsStore = defaultsStore,
                            prefs = prefs,
                            onNotification = onNotification,
                        )
                        if (footerText != null) {
                            Preference(context).apply {
                                isSelectable = false
                                isPersistent = false
                                summary = footerText
                                isIconSpaceReserved = false
                                isSingleLineTitle = false
                            }.let(category::addPreference)
                        }
                    } else {
                        // AndroidX PreferenceCategory cannot nest another PreferenceCategory; flatten inline
                        addSettingItems(
                            container = container,
                            rootScreen = rootScreen,
                            items = def.items,
                            defaultsStore = defaultsStore,
                            prefs = prefs,
                            onNotification = onNotification,
                        )
                    }
                }
                "select", "picker" -> {
                    val values = def.values.ifEmpty { def.options }
                    if (values.isEmpty() || def.key.isBlank()) continue
                    val titles = def.titles?.takeIf { it.size == values.size } ?: values
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.Str)?.value
                        ?: (def.default as? JsonPrimitive)?.content
                        ?: values.first()
                    ListPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        entries = titles.toTypedArray()
                        entryValues = values.toTypedArray()
                        setDefaultValue(current)
                        summaryProvider = listSummaryProvider(def.subtitle)
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceChangeListener { _, newVal ->
                            val str = newVal as? String ?: return@setOnPreferenceChangeListener false
                            prefs.edit().putString(def.key, str).apply()
                            def.notification?.let(onNotification)
                            true
                        }
                    }.let(container::addPreference)
                }
                "multi-select" -> {
                    val values = def.values.ifEmpty { def.options }
                    if (values.isEmpty() || def.key.isBlank()) continue
                    val titles = def.titles?.takeIf { it.size == values.size } ?: values
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.StrList)?.values
                        ?: (def.default as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList()
                    val titleMap = values.indices.associate { values[it] to titles[it] }
                    val noneLabel = resolveString(context, MR.strings.aix_setting_none, "None")
                    MultiSelectListPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        entries = titles.toTypedArray()
                        entryValues = values.toTypedArray()
                        setDefaultValue(current.toSet())
                        summary =
                            current.map { titleMap[it] ?: it }.joinToString(", ").ifEmpty { def.subtitle ?: noneLabel }
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceChangeListener { _, newVal ->
                            @Suppress("UNCHECKED_CAST")
                            val selected = (newVal as? Set<String>) ?: return@setOnPreferenceChangeListener false
                            prefs.edit().putStringSet(def.key, LinkedHashSet(selected)).apply()
                            summary =
                                selected.map {
                                    titleMap[it] ?: it
                                }.joinToString(", ").ifEmpty { def.subtitle ?: noneLabel }
                            def.notification?.let(onNotification)
                            true
                        }
                    }.let(container::addPreference)
                }
                "switch" -> {
                    if (def.key.isBlank()) continue
                    val defaultBool = (def.default as? JsonPrimitive)?.booleanOrNull ?: false
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.Bool)?.value ?: defaultBool
                    SwitchPreferenceCompat(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        summary = def.subtitle
                        setDefaultValue(current)
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceChangeListener { _, newVal ->
                            val b = newVal as? Boolean ?: return@setOnPreferenceChangeListener false
                            prefs.edit().putBoolean(def.key, b).apply()
                            def.notification?.let(onNotification)
                            true
                        }
                    }.let(container::addPreference)
                }
                "text" -> {
                    if (def.key.isBlank()) continue
                    val isSecret = def.secure == true || isSensitiveSettingKey(def.key)
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.Str)?.value
                        ?: (def.default as? JsonPrimitive)?.content
                        ?: ""
                    val notSetLabel = resolveString(context, MR.strings.aix_setting_not_set, "Not set")
                    EditTextPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        dialogMessage = def.subtitle ?: def.placeholder
                        setDefaultValue(current)
                        summary = if (isSecret) {
                            if (current.isNotEmpty()) "••••••••" else (def.placeholder ?: notSetLabel)
                        } else {
                            current.ifEmpty { def.subtitle ?: def.placeholder ?: notSetLabel }
                        }
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnBindEditTextListener { editText ->
                            editText.hint = def.placeholder
                            if (isSecret) {
                                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            }
                        }
                        setOnPreferenceChangeListener { _, newVal ->
                            val str = newVal as? String ?: return@setOnPreferenceChangeListener false
                            prefs.edit().putString(def.key, str).apply()
                            summary = if (isSecret) {
                                if (str.isNotEmpty()) "••••••••" else (def.placeholder ?: notSetLabel)
                            } else {
                                str.ifEmpty { def.subtitle ?: def.placeholder ?: notSetLabel }
                            }
                            def.notification?.let(onNotification)
                            true
                        }
                    }.let(container::addPreference)
                }
                "segment" -> {
                    if (def.key.isBlank() || def.options.isEmpty()) continue
                    val currentIdx = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.IntVal)?.value
                        ?: (def.default as? JsonPrimitive)?.intOrNull
                        ?: 0
                    val entryValuesArr = Array(def.options.size) { it.toString() }
                    ListPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        entries = def.options.toTypedArray()
                        entryValues = entryValuesArr
                        setDefaultValue(currentIdx.coerceIn(0, def.options.lastIndex).toString())
                        summaryProvider = listSummaryProvider(def.subtitle)
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceChangeListener { _, newVal ->
                            val s = newVal as? String ?: return@setOnPreferenceChangeListener false
                            prefs.edit().putString(def.key, s).apply()
                            def.notification?.let(onNotification)
                            true
                        }
                    }.let(container::addPreference)
                }
                "stepper" -> {
                    if (def.key.isBlank()) continue
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.FloatVal)?.value
                        ?: (def.default as? JsonPrimitive)?.floatOrNull
                        ?: (def.minimumValue?.toFloat() ?: 0f)
                    val initialStr = if (current % 1f == 0f) current.toInt().toString() else current.toString()
                    EditTextPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        setDefaultValue(initialStr)
                        summary = listOfNotNull(
                            initialStr,
                            buildRangeSuffix(def.minimumValue, def.maximumValue),
                        ).joinToString(" ")
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnBindEditTextListener { editText ->
                            editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        }
                        setOnPreferenceChangeListener { pref, newVal ->
                            val raw = (newVal as? String)?.trim()?.toDoubleOrNull()
                                ?: return@setOnPreferenceChangeListener false
                            if (!raw.isFinite()) return@setOnPreferenceChangeListener false
                            val min = def.minimumValue ?: -Double.MAX_VALUE
                            val max = def.maximumValue ?: Double.MAX_VALUE
                            val lo = minOf(min, max)
                            val hi = maxOf(min, max)
                            val clamped = raw.coerceIn(lo, hi).toFloat()
                            val formatted = if (clamped % 1f == 0f) clamped.toInt().toString() else clamped.toString()
                            prefs.edit().putString(def.key, formatted).apply()
                            (pref as? EditTextPreference)?.text = formatted
                            summary = listOfNotNull(
                                formatted,
                                buildRangeSuffix(def.minimumValue, def.maximumValue),
                            ).joinToString(" ")
                            def.notification?.let(onNotification)
                            false
                        }
                    }.let(container::addPreference)
                }
                "editable-list" -> {
                    if (def.key.isBlank()) continue
                    val current = (defaultsStore.getRaw(def.key) as? AidokuDefaultValue.StrList)?.values
                        ?: (def.default as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList()
                    EditTextPreference(context).apply {
                        key = def.key
                        title = def.title.ifBlank { def.key }
                        dialogTitle = title
                        dialogMessage = listOfNotNull(
                            def.subtitle,
                            resolveString(context, MR.strings.aix_setting_one_entry_per_line, "One entry per line"),
                        ).joinToString("\n")
                        setDefaultValue(current.joinToString("\n"))
                        summary = resolveString(
                            context,
                            MR.strings.aix_setting_entries_count,
                            "%1\$d entries",
                            current.size,
                        )
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnBindEditTextListener { editText ->
                            editText.minLines = 3
                            editText.maxLines = 10
                            editText.hint = def.placeholder
                        }
                        setOnPreferenceChangeListener { pref, newVal ->
                            val raw = newVal as? String ?: return@setOnPreferenceChangeListener false
                            val lines = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                            val joined = lines.joinToString("\n")
                            prefs.edit().putString(def.key, joined).apply()
                            (pref as? EditTextPreference)?.text = joined
                            summary = resolveString(
                                context,
                                MR.strings.aix_setting_entries_count,
                                "%1\$d entries",
                                lines.size,
                            )
                            def.notification?.let(onNotification)
                            false
                        }
                    }.let(container::addPreference)
                }
                "link" -> {
                    val targetUrl = def.url?.trim()?.toHttpUrlOrNull()?.toString() ?: continue
                    Preference(context).apply {
                        title = def.title.ifBlank { targetUrl }
                        summary = def.subtitle ?: targetUrl
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceClickListener {
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW, targetUrl.toUri())
                                    .addCategory(Intent.CATEGORY_BROWSABLE)
                                context.startActivity(intent)
                            }
                            true
                        }
                    }.let(container::addPreference)
                }
                "button" -> {
                    Preference(context).apply {
                        if (def.key.isNotBlank()) key = def.key
                        title = def.title.ifBlank {
                            def.key.ifBlank { resolveString(context, MR.strings.aix_setting_action, "Action") }
                        }
                        summary = def.subtitle
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        setOnPreferenceClickListener {
                            val eventName = def.notification ?: def.key.takeIf { it.isNotBlank() }
                            if (eventName != null) {
                                onNotification(eventName)
                            }
                            true
                        }
                    }.let(container::addPreference)
                }
                "login" -> {
                    val safeUrl = def.url?.trim()?.toHttpUrlOrNull()?.toString()
                    val urlHost = safeUrl?.toUri()?.host?.takeIf { it.isNotBlank() }
                    Preference(context).apply {
                        if (def.key.isNotBlank()) key = def.key
                        title = def.title.ifBlank { resolveString(context, MR.strings.aix_setting_account, "Account") }
                        summary = if (urlHost != null) {
                            resolveString(
                                context,
                                MR.strings.aix_setting_external_login_unsupported_host,
                                "External account login is not supported in-app (%1\$s)",
                                urlHost,
                            )
                        } else {
                            resolveString(
                                context,
                                MR.strings.aix_setting_external_login_unsupported,
                                "External account login is not supported in-app",
                            )
                        }
                        isEnabled = safeUrl != null
                        isIconSpaceReserved = false
                        isSingleLineTitle = false
                        if (safeUrl != null) {
                            setOnPreferenceClickListener {
                                runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, safeUrl.toUri())
                                        .addCategory(Intent.CATEGORY_BROWSABLE)
                                    context.startActivity(intent)
                                }
                                true
                            }
                        }
                    }.let(container::addPreference)
                }
            }
        }
    }

    private fun resolveString(
        context: Context,
        resource: StringResource,
        fallback: String,
        vararg args: Any,
    ): String {
        val resolved = runCatching {
            if (args.isEmpty()) context.stringResource(resource) else context.stringResource(resource, *args)
        }.getOrNull()
        if (!resolved.isNullOrBlank()) return resolved
        return if (args.isEmpty()) fallback else String.format(Locale.ROOT, fallback, *args)
    }

    private fun listSummaryProvider(subtitle: String?): Preference.SummaryProvider<ListPreference> {
        val cleanSub = subtitle?.takeIf { it.isNotBlank() }
        return Preference.SummaryProvider { pref ->
            val selected = pref.entry?.toString() ?: pref.value.orEmpty()
            cleanSub?.let { "$it · $selected" } ?: selected
        }
    }

    private fun buildRangeSuffix(min: Double?, max: Double?): String? {
        if (min == null && max == null) return null
        return buildString {
            append("(")
            min?.let { append(if (it % 1.0 == 0.0) it.toInt() else it) }
            append("..")
            max?.let { append(if (it % 1.0 == 0.0) it.toInt() else it) }
            append(")")
        }
    }

    private fun isSensitiveSettingKey(key: String): Boolean {
        val compact = key.lowercase(Locale.ROOT).replace("_", "").replace("-", "")
        return compact.contains("password") ||
            compact.contains("passhash") ||
            compact.contains("token") ||
            compact.contains("cookie") ||
            compact.contains("secret") ||
            compact.contains("apikey")
    }
}
