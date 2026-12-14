package mihon.source.aidoku

import android.content.SharedPreferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal sealed interface AidokuDefaultValue {
    data class Data(val bytes: ByteArray) : AidokuDefaultValue
    data class Bool(val value: Boolean) : AidokuDefaultValue
    data class IntVal(val value: Int) : AidokuDefaultValue
    data class FloatVal(val value: Float) : AidokuDefaultValue
    data class Str(val value: String) : AidokuDefaultValue
    data class StrList(val values: List<String>) : AidokuDefaultValue
}

internal interface AidokuDefaultsBackend {
    fun get(key: String): AidokuDefaultValue?
    fun set(key: String, value: AidokuDefaultValue?)
}

internal class InMemoryAidokuDefaultsBackend : AidokuDefaultsBackend {
    private val map = ConcurrentHashMap<String, AidokuDefaultValue>()

    override fun get(key: String): AidokuDefaultValue? = map[key]

    override fun set(key: String, value: AidokuDefaultValue?) {
        if (value == null) {
            map.remove(key)
        } else {
            map[key] = value
        }
    }
}

/**
 * Bridges Aidoku WASM `defaults` host module to Android `SharedPreferences`, sharing the exact
 * `source_<id>` preference file used by `ConfigurableSource` while preserving binary/array ordering
 * for runtime-only internal keys.
 */
internal class SharedPreferencesAidokuDefaultsBackend(
    private val prefs: SharedPreferences,
    manifest: AixSourceJson,
    settings: List<AixSettingDef>,
) : AidokuDefaultsBackend {

    private val schemaTypes = LinkedHashMap<String, String>()

    init {
        collectSchemaTypes(settings)
        // Synthesized settings from AidokuRunner
        val languages = manifest.info.languages
        if (languages.size > 1) {
            if (manifest.config?.isSingleLanguageSelect == true) {
                schemaTypes["language"] = "select"
            } else {
                schemaTypes["languages"] = "multi-select"
            }
        }
        if (manifest.config?.allowsBaseUrlSelect == true && manifest.info.allUrls.size > 1) {
            schemaTypes["url"] = "select"
        }
    }

    private fun collectSchemaTypes(defs: List<AixSettingDef>) {
        for (def in defs) {
            when (def.type) {
                "group", "page" -> collectSchemaTypes(def.items)
                else -> if (def.key.isNotBlank()) {
                    schemaTypes[def.key] = def.type
                }
            }
        }
    }

    override fun get(key: String): AidokuDefaultValue? {
        // Explicit runtime override blob takes precedence for non-UI keys
        val rtKey = RT_PREFIX + key
        if (key !in schemaTypes && prefs.contains(rtKey)) {
            prefs.getString(rtKey, null)?.let { decodeRuntimeBlob(it)?.let { value -> return value } }
        }

        val uiType = schemaTypes[key]
        if (uiType != null && prefs.contains(key)) {
            return readUiKey(key, uiType)
        }

        // Cross-lookup convenience: if a source asks for `language` when `languages` is set (or vice versa)
        if (key == "language" && "languages" in schemaTypes && prefs.contains("languages")) {
            val list = readUiKey("languages", "multi-select") as? AidokuDefaultValue.StrList
            return list?.values?.firstOrNull()?.let { AidokuDefaultValue.Str(it) }
        }
        if (key == "languages" && "language" in schemaTypes && prefs.contains("language")) {
            val single = readUiKey("language", "select") as? AidokuDefaultValue.Str
            return single?.let { AidokuDefaultValue.StrList(if (it.value.isBlank()) emptyList() else listOf(it.value)) }
        }

        if (prefs.contains(rtKey)) {
            prefs.getString(rtKey, null)?.let { decodeRuntimeBlob(it)?.let { value -> return value } }
        }

        if (!prefs.contains(key)) return null
        return when (val raw = prefs.all[key]) {
            is Boolean -> AidokuDefaultValue.Bool(raw)
            is Int -> AidokuDefaultValue.IntVal(raw)
            is Long -> AidokuDefaultValue.IntVal(raw.toInt())
            is Float -> AidokuDefaultValue.FloatVal(raw)
            is String -> AidokuDefaultValue.Str(raw)
            is Set<*> -> AidokuDefaultValue.StrList(raw.filterIsInstance<String>())
            else -> null
        }
    }

    private fun readUiKey(key: String, uiType: String): AidokuDefaultValue? {
        return try {
            when (uiType) {
                "switch" -> AidokuDefaultValue.Bool(prefs.getBoolean(key, false))
                "select", "picker", "text" -> prefs.getString(key, null)?.let { AidokuDefaultValue.Str(it) }
                "multi-select" -> {
                    val set = prefs.getStringSet(key, null) ?: return null
                    AidokuDefaultValue.StrList(set.toList())
                }
                "editable-list" -> {
                    val raw = prefs.getString(key, null) ?: return null
                    val lines = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                    AidokuDefaultValue.StrList(lines)
                }
                "segment" -> {
                    val idx = prefs.getString(key, null)?.toIntOrNull() ?: return null
                    AidokuDefaultValue.IntVal(idx)
                }
                "stepper" -> {
                    val num = prefs.getString(key, null)?.toFloatOrNull() ?: return null
                    AidokuDefaultValue.FloatVal(num)
                }
                else -> prefs.getString(key, null)?.let { AidokuDefaultValue.Str(it) }
            }
        } catch (_: ClassCastException) {
            when (val raw = prefs.all[key]) {
                is Boolean -> AidokuDefaultValue.Bool(raw)
                is Int -> AidokuDefaultValue.IntVal(raw)
                is Long -> AidokuDefaultValue.IntVal(raw.toInt())
                is Float -> AidokuDefaultValue.FloatVal(raw)
                is String -> AidokuDefaultValue.Str(raw)
                is Set<*> -> AidokuDefaultValue.StrList(raw.filterIsInstance<String>())
                else -> prefs.getString(RT_PREFIX + key, null)?.let(::decodeRuntimeBlob)
            }
        }
    }

    override fun set(key: String, value: AidokuDefaultValue?) {
        val editor = prefs.edit()
        val rtKey = RT_PREFIX + key
        if (value == null) {
            editor.remove(key)
            editor.remove(rtKey)
            editor.apply()
            return
        }

        val uiType = schemaTypes[key]
        if (uiType != null) {
            var wroteUi = false
            when (uiType) {
                "switch" -> if (value is AidokuDefaultValue.Bool) {
                    editor.putBoolean(key, value.value)
                    wroteUi = true
                }
                "select", "picker", "text" -> if (value is AidokuDefaultValue.Str) {
                    editor.putString(key, value.value)
                    wroteUi = true
                }
                "multi-select" -> if (value is AidokuDefaultValue.StrList) {
                    editor.putStringSet(
                        key,
                        LinkedHashSet(value.values),
                    )
                    wroteUi = true
                }
                "editable-list" -> if (value is AidokuDefaultValue.StrList) {
                    editor.putString(
                        key,
                        value.values.joinToString("\n"),
                    )
                    wroteUi = true
                }
                "segment" -> when (value) {
                    is AidokuDefaultValue.IntVal -> {
                        editor.putString(key, value.value.toString())
                        wroteUi = true
                    }
                    is AidokuDefaultValue.Str -> {
                        editor.putString(key, value.value)
                        wroteUi = true
                    }
                    else -> Unit
                }
                "stepper" -> when (value) {
                    is AidokuDefaultValue.FloatVal -> {
                        editor.putString(key, value.value.toString())
                        wroteUi = true
                    }
                    is AidokuDefaultValue.IntVal -> {
                        editor.putString(key, value.value.toString())
                        wroteUi = true
                    }
                    is AidokuDefaultValue.Str -> {
                        editor.putString(key, value.value)
                        wroteUi = true
                    }
                    else -> Unit
                }
                else -> editor.putString(rtKey, encodeRuntimeBlob(value))
            }
            if (wroteUi) {
                editor.remove(rtKey)
            } else if (uiType in
                setOf("switch", "select", "picker", "text", "multi-select", "editable-list", "segment", "stepper")
            ) {
                editor.putString(rtKey, encodeRuntimeBlob(value))
            }
        } else {
            editor.putString(rtKey, encodeRuntimeBlob(value))
        }
        editor.apply()
    }

    private fun encodeRuntimeBlob(value: AidokuDefaultValue): String {
        val w = PostcardWriter()
        when (value) {
            is AidokuDefaultValue.Data -> {
                w.writeU8(0)
                w.writeRawBytes(value.bytes)
            }
            is AidokuDefaultValue.Bool -> {
                w.writeU8(1)
                w.writeBool(value.value)
            }
            is AidokuDefaultValue.IntVal -> {
                w.writeU8(2)
                w.writeVarInt(value.value)
            }
            is AidokuDefaultValue.FloatVal -> {
                w.writeU8(3)
                w.writeF32(value.value)
            }
            is AidokuDefaultValue.Str -> {
                w.writeU8(4)
                w.writeString(value.value)
            }
            is AidokuDefaultValue.StrList -> {
                w.writeU8(5)
                w.writeList(value.values) { w.writeString(it) }
            }
        }
        return Base64.getEncoder().encodeToString(w.toByteArray())
    }

    private fun decodeRuntimeBlob(blob: String): AidokuDefaultValue? {
        val raw = runCatching { Base64.getDecoder().decode(blob) }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        val tag = raw[0].toInt() and 0xff
        val payload = raw.copyOfRange(1, raw.size)
        return runCatching {
            when (tag) {
                0 -> AidokuDefaultValue.Data(payload)
                1 -> AidokuDefaultValue.Bool(AidokuPostcard.decodeBool(payload))
                2 -> AidokuDefaultValue.IntVal(AidokuPostcard.decodeI32(payload))
                3 -> AidokuDefaultValue.FloatVal(AidokuPostcard.decodeF32(payload))
                4 -> AidokuDefaultValue.Str(AidokuPostcard.decodeString(payload))
                5 -> AidokuDefaultValue.StrList(AidokuPostcard.decodeStringList(payload))
                else -> null
            }
        }.getOrNull()
    }

    companion object {
        internal const val RT_PREFIX = "__aidoku_rt_"
    }
}

internal class AidokuDefaultsStore(
    private val backend: AidokuDefaultsBackend,
    private val manifest: AixSourceJson,
    private val settings: List<AixSettingDef>,
    private val deviceLanguage: String = Locale.getDefault().language,
) {
    init {
        seedDefaultsIfAbsent()
    }

    fun getEncoded(key: String): ByteArray? {
        return when (val value = backend.get(key)) {
            is AidokuDefaultValue.Data -> value.bytes
            is AidokuDefaultValue.Bool -> PostcardWriter(4).apply { writeBool(value.value) }.toByteArray()
            is AidokuDefaultValue.IntVal -> PostcardWriter(8).apply { writeVarInt(value.value) }.toByteArray()
            is AidokuDefaultValue.FloatVal -> PostcardWriter(8).apply { writeF32(value.value) }.toByteArray()
            is AidokuDefaultValue.Str -> AidokuPostcard.encodeString(value.value)
            is AidokuDefaultValue.StrList -> AidokuPostcard.encodeStringList(value.values)
            null -> null
        }
    }

    fun getRaw(key: String): AidokuDefaultValue? = backend.get(key)

    fun setFromWasm(key: String, kind: Int, data: ByteArray?): Boolean {
        return when (kind) {
            6 -> {
                backend.set(key, null)
                true
            }
            0 -> {
                val bytes = data ?: return false
                backend.set(key, AidokuDefaultValue.Data(bytes))
                true
            }
            1 -> {
                val b = data?.let { runCatching { AidokuPostcard.decodeBool(it) }.getOrNull() } ?: return false
                backend.set(key, AidokuDefaultValue.Bool(b))
                true
            }
            2 -> {
                val i = data?.let { runCatching { AidokuPostcard.decodeI32(it) }.getOrNull() } ?: return false
                backend.set(key, AidokuDefaultValue.IntVal(i))
                true
            }
            3 -> {
                val f = data?.let { runCatching { AidokuPostcard.decodeF32(it) }.getOrNull() } ?: return false
                backend.set(key, AidokuDefaultValue.FloatVal(f))
                true
            }
            4 -> {
                val s = data?.let { runCatching { AidokuPostcard.decodeString(it) }.getOrNull() } ?: return false
                backend.set(key, AidokuDefaultValue.Str(s))
                true
            }
            5 -> {
                val list = data?.let { runCatching { AidokuPostcard.decodeStringList(it) }.getOrNull() } ?: return false
                backend.set(key, AidokuDefaultValue.StrList(list))
                true
            }
            else -> false
        }
    }

    private fun seedDefaultsIfAbsent() {
        // 1. Extra settings from source.json (language / languages / baseUrl)
        val languages = manifest.info.languages
        if (languages.size > 1) {
            val matching = languages.filter {
                it.equals(deviceLanguage, ignoreCase = true) ||
                    it.substringBefore('-').equals(deviceLanguage, ignoreCase = true)
            }
            if (manifest.config?.isSingleLanguageSelect == true) {
                if (backend.get("language") == null) {
                    val defLang = languages.firstOrNull { it.equals("all", ignoreCase = true) }
                        ?: matching.firstOrNull()
                        ?: languages.first()
                    backend.set("language", AidokuDefaultValue.Str(defLang))
                }
            } else {
                if (backend.get("languages") == null) {
                    val defLangs = when {
                        matching.isNotEmpty() -> matching
                        languages.any {
                            it.equals("en", ignoreCase = true)
                        } -> listOf(languages.first { it.equals("en", ignoreCase = true) })
                        else -> listOf(languages.first())
                    }
                    backend.set("languages", AidokuDefaultValue.StrList(defLangs))
                }
            }
        } else if (languages.size == 1) {
            val single = languages.first()
            if (backend.get("language") == null) {
                backend.set("language", AidokuDefaultValue.Str(single))
            }
            if (backend.get("languages") == null) {
                backend.set("languages", AidokuDefaultValue.StrList(listOf(single)))
            }
        }

        val allUrls = manifest.info.allUrls
        if (allUrls.isNotEmpty() && backend.get("url") == null) {
            backend.set("url", AidokuDefaultValue.Str(allUrls.first()))
        }

        // 2. Settings from settings.json
        seedList(settings)
    }

    private fun seedList(defs: List<AixSettingDef>) {
        for (def in defs) {
            when (def.type) {
                "group", "page" -> seedList(def.items)
                else -> {
                    val key = def.key
                    if (key.isBlank() || backend.get(key) != null) continue
                    val defaultVal = extractSettingDefault(def)
                    if (defaultVal != null) {
                        backend.set(key, defaultVal)
                    }
                }
            }
        }
    }

    companion object {
        fun extractSettingDefault(def: AixSettingDef): AidokuDefaultValue? {
            val elem = def.default
            return when (def.type) {
                "select", "picker" -> {
                    val s = (elem as? JsonPrimitive)?.content ?: def.values.firstOrNull()
                    s?.let { AidokuDefaultValue.Str(it) }
                }
                "multi-select", "editable-list" -> {
                    val arr = (elem as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                    arr?.let { AidokuDefaultValue.StrList(it) }
                }
                "switch" -> {
                    val b = (elem as? JsonPrimitive)?.booleanOrNull ?: false
                    AidokuDefaultValue.Bool(b)
                }
                "segment" -> {
                    val i = (elem as? JsonPrimitive)?.intOrNull ?: 0
                    AidokuDefaultValue.IntVal(i)
                }
                "stepper" -> {
                    val f = (elem as? JsonPrimitive)?.floatOrNull ?: def.minimumValue?.toFloat()
                    f?.let { AidokuDefaultValue.FloatVal(it) }
                }
                "text" -> {
                    val s = (elem as? JsonPrimitive)?.content
                    s?.let { AidokuDefaultValue.Str(it) }
                }
                else -> null
            }
        }
    }
}
