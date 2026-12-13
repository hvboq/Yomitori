package eu.kanade.tachiyomi.data.export

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga

object LibraryExporter {

    data class ExportOptions(
        val includeTitle: Boolean,
        val includeAuthor: Boolean,
        val includeArtist: Boolean,
    )

    suspend fun exportToCsv(
        context: Context,
        uri: Uri,
        favorites: List<Manga>,
        options: ExportOptions,
        onExportComplete: () -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            val outputStream = context.contentResolver.openOutputStream(uri, "wt") ?: return@withContext
            outputStream.use { stream ->
                val csvData = generateCsvData(favorites, options)
                stream.write(csvData.toByteArray())
            }
            onExportComplete()
        }
    }

    private val escapeRequired = listOf("\r", "\n", "\"", ",")
    private val formulaTriggerChars = setOf('=', '+', '-', '@')

    internal fun escapeCsvCell(value: String?): String {
        if (value.isNullOrBlank()) return ""
        val firstNonWhitespace = value.firstOrNull { !it.isWhitespace() }
        val neutralized = if (
            value[0] == '\t' ||
            value[0] == '\r' ||
            (firstNonWhitespace != null && firstNonWhitespace in formulaTriggerChars)
        ) {
            "'$value"
        } else {
            value
        }
        return if (escapeRequired.any { neutralized.contains(it) }) {
            neutralized.replace("\"", "\"\"").let { "\"$it\"" }
        } else {
            neutralized
        }
    }

    internal fun generateCsvData(favorites: List<Manga>, options: ExportOptions): String {
        val columnSize = listOf(
            options.includeTitle,
            options.includeAuthor,
            options.includeArtist,
        )
            .count { it }

        val rows = buildList(favorites.size) {
            favorites.forEach { manga ->
                buildList(columnSize) {
                    if (options.includeTitle) add(manga.title)
                    if (options.includeAuthor) add(manga.author)
                    if (options.includeArtist) add(manga.artist)
                }
                    .let(::add)
            }
        }
        return rows.joinToString("\r\n") { columns ->
            columns.joinToString(",", transform = ::escapeCsvCell)
        }
    }
}
