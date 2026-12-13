package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class DownloadPendingDeleterTest {

    @Test
    fun peekPreservesEntriesAndRemoveChaptersPrunesOnlySelectedIds() {
        val prefs = inMemorySharedPreferences()
        val deleter = DownloadPendingDeleter(contextFor(prefs), Json)
        val mangaA = Manga.create().copy(id = 10L, source = 100L, title = "Manga A", url = "/a")
        val mangaB = Manga.create().copy(id = 20L, source = 200L, title = "Manga B", url = "/b")
        val ch1 = Chapter.create().copy(id = 1L, mangaId = 10L, name = "Ch 1", url = "/a/1")
        val ch2 = Chapter.create().copy(id = 2L, mangaId = 10L, name = "Ch 2", url = "/a/2")
        val ch3 = Chapter.create().copy(id = 3L, mangaId = 20L, name = "Ch 3", url = "/b/3")

        deleter.addChapters(listOf(ch1, ch2), mangaA)
        deleter.addChapters(listOf(ch3), mangaB)

        // Peek must not clear persisted pending deletions.
        val firstPeek = deleter.peekPendingChapters()
        assertEquals(setOf(1L, 2L), firstPeek.entries.first { it.key.id == 10L }.value.map { it.id }.toSet())
        assertEquals(setOf(3L), firstPeek.entries.first { it.key.id == 20L }.value.map { it.id }.toSet())
        assertEquals(2, deleter.peekPendingChapters().size)

        // Re-downloading ch1 removes only ch1 while keeping ch2 and mangaB intact.
        deleter.removeChapters(listOf(1L), mangaA.id)
        val afterPrune = deleter.peekPendingChapters()
        assertEquals(listOf(2L), afterPrune.entries.first { it.key.id == 10L }.value.map { it.id })
        assertEquals(listOf(3L), afterPrune.entries.first { it.key.id == 20L }.value.map { it.id })

        // Removing the last chapter of mangaA removes its key completely.
        deleter.removeChapters(listOf(2L), mangaA.id)
        val afterSecondPrune = deleter.peekPendingChapters()
        assertEquals(setOf(20L), afterSecondPrune.keys.map { it.id }.toSet())

        // Re-adding ch1 works cleanly even after lastAddedEntry was cleared.
        deleter.addChapters(listOf(ch1), mangaA)
        assertEquals(setOf(10L, 20L), deleter.peekPendingChapters().keys.map { it.id }.toSet())

        deleter.removeManga(mangaA.id)
        deleter.removeManga(mangaB.id)
        assertTrue(deleter.peekPendingChapters().isEmpty())
    }

    @Test
    fun addingEmptyChapterListDoesNotWriteAnEmptyMangaRecord() {
        val prefs = inMemorySharedPreferences()
        val deleter = DownloadPendingDeleter(contextFor(prefs), Json)
        val manga = Manga.create().copy(id = 55L, source = 100L, title = "Empty", url = "/empty")

        deleter.addChapters(emptyList(), manga)

        assertTrue(deleter.peekPendingChapters().isEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    private fun contextFor(prefs: SharedPreferences): Context = mockk {
        every { getSharedPreferences("chapters_to_delete", Context.MODE_PRIVATE) } returns prefs
    }

    private fun inMemorySharedPreferences(): SharedPreferences {
        val data = LinkedHashMap<String, Any?>()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
            override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = key in data
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private var cleared = false
                private val updates = LinkedHashMap<String, Any?>()
                private val removals = HashSet<String>()
                override fun putString(key: String?, value: String?) = apply {
                    if (key != null) {
                        removals.remove(key)
                        updates[key] = value
                    }
                }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
                override fun remove(key: String?) = apply {
                    if (key != null) {
                        updates.remove(key)
                        removals.add(key)
                    }
                }
                override fun clear() = apply {
                    cleared = true
                    updates.clear()
                    removals.clear()
                }
                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    updates.forEach { (k, v) ->
                        if (v == null) data.remove(k) else data[k] = v
                    }
                    return true
                }
                override fun apply() {
                    commit()
                }
            }
            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
        }
    }
}
