package mihon.source.aidoku

import android.content.SharedPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object AixTestHelpers {
    val SIX_WORKSPACE_AIX_FILES = listOf(
        "ja.mangamura.aix",
        "ja.rawkuma.aix",
        "ko.eleventoon.aix",
        "multi.ehentai.aix",
        "multi.hitomi.aix",
        "multi.mangadex.aix",
    )

    fun findWorkspaceAixFile(name: String): File? {
        val cwd = File(".").canonicalFile
        val root = generateSequence(cwd) { it.parentFile }
            .firstOrNull { dir -> File(dir, name).isFile }
            ?: return null
        return File(root, name)
    }

    fun resolveWorkspaceAixFile(name: String): File {
        return findWorkspaceAixFile(name)
            ?: error("Could not find $name walking up from ${File(".").canonicalFile}")
    }

    fun buildMinimalAidokuWasm(includeAllRequiredExports: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        // Magic + Version 1
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))

        // Type section (id = 1)
        val types = ByteArrayOutputStream().apply {
            write(4) // 4 types
            write(byteArrayOf(0x60, 0x00, 0x00)) // 0: () -> ()
            write(byteArrayOf(0x60, 0x01, 0x7f, 0x00)) // 1: (i32) -> ()
            write(byteArrayOf(0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f)) // 2: (i32, i32) -> i32
            write(byteArrayOf(0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f)) // 3: (i32, i32, i32) -> i32
        }.toByteArray()
        writeSection(out, 1, types)

        // Function section (id = 3)
        val funcs = byteArrayOf(
            5, // 5 functions
            0, // fn 0 -> type 0 (start)
            1, // fn 1 -> type 1 (free_result)
            3, // fn 2 -> type 3 (get_search_manga_list)
            3, // fn 3 -> type 3 (get_manga_update)
            2, // fn 4 -> type 2 (get_page_list)
        )
        writeSection(out, 3, funcs)

        // Memory section (id = 5): 1 memory, min=1 page
        writeSection(out, 5, byteArrayOf(1, 0x00, 0x01))

        // Export section (id = 7)
        val exports = ByteArrayOutputStream().apply {
            val fnExports = mutableListOf(
                "start" to 0,
                "free_result" to 1,
                "get_manga_update" to 3,
                "get_page_list" to 4,
            )
            if (includeAllRequiredExports) {
                fnExports.add("get_search_manga_list" to 2)
            }
            write(fnExports.size + 1)
            writeExport(this, "memory", 0x02, 0)
            for ((name, idx) in fnExports) {
                writeExport(this, name, 0x00, idx)
            }
        }.toByteArray()
        writeSection(out, 7, exports)

        // Code section (id = 10)
        val code = ByteArrayOutputStream().apply {
            write(5) // 5 bodies
            write(byteArrayOf(0x02, 0x00, 0x0b)) // fn 0: nop
            write(byteArrayOf(0x02, 0x00, 0x0b)) // fn 1: nop
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // fn 2: i32.const -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // fn 3: i32.const -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // fn 4: i32.const -2
        }.toByteArray()
        writeSection(out, 10, code)

        return out.toByteArray()
    }

    fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun writeSection(out: ByteArrayOutputStream, id: Int, payload: ByteArray) {
        out.write(id)
        writeVarUInt(out, payload.size)
        out.write(payload)
    }

    private fun writeExport(out: ByteArrayOutputStream, name: String, kind: Int, index: Int) {
        val bytes = name.toByteArray(Charsets.UTF_8)
        writeVarUInt(out, bytes.size)
        out.write(bytes)
        out.write(kind)
        writeVarUInt(out, index)
    }

    private fun writeVarUInt(out: ByteArrayOutputStream, v: Int) {
        var value = v
        while (true) {
            val b = value and 0x7f
            value = value ushr 7
            if (value == 0) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}

internal class InMemorySharedPreferences : SharedPreferences {
    private val store = ConcurrentHashMap<String, Any>()
    private val listeners = ConcurrentHashMap.newKeySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = HashMap(store)

    override fun getString(key: String?, defValue: String?): String? {
        val v = key?.let { store[it] } ?: return defValue
        return v as? String ?: defValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        val v = key?.let { store[it] } ?: return defValues
        return (v as? Set<String>)?.toMutableSet() ?: defValues
    }

    override fun getInt(key: String?, defValue: Int): Int {
        val v = key?.let { store[it] } ?: return defValue
        return v as? Int ?: defValue
    }

    override fun getLong(key: String?, defValue: Long): Long {
        val v = key?.let { store[it] } ?: return defValue
        return v as? Long ?: defValue
    }

    override fun getFloat(key: String?, defValue: Float): Float {
        val v = key?.let { store[it] } ?: return defValue
        return v as? Float ?: defValue
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        val v = key?.let { store[it] } ?: return defValue
        return v as? Boolean ?: defValue
    }

    override fun contains(key: String?): Boolean = key != null && store.containsKey(key)

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        listener?.let { listeners.add(it) }
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        listener?.let { listeners.remove(it) }
    }

    private inner class EditorImpl : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearFirst = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = values?.let { LinkedHashSet(it) }
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = null
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearFirst = true
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clearFirst) store.clear()
            for ((k, v) in pending) {
                if (v == null) store.remove(k) else store[k] = v
                listeners.forEach { it.onSharedPreferenceChanged(this@InMemorySharedPreferences, k) }
            }
        }
    }
}
