package eu.kanade.presentation.library.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Modifier
import eu.kanade.tachiyomi.ui.library.LibraryItem
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.MangaCover

@Composable
internal fun LibraryComfortableGrid(
    items: List<LibraryItem>,
    coverMinWidth: Int,
    contentPadding: PaddingValues,
    selection: Set<Long>,
    onClick: (LibraryManga) -> Unit,
    onLongClick: (LibraryManga) -> Unit,
    onClickContinueReading: ((LibraryManga) -> Unit)?,
    searchQuery: String?,
    onGlobalSearchClicked: () -> Unit,
    // Yakuyomi：手動排序時長按拖曳調順序（onMoveOrder 回傳新的 manga id 序）。
    reorderEnabled: Boolean = false,
    onMoveOrder: (List<Long>) -> Unit = {},
) {
    val itemIds = items.map { it.id }
    val itemsById = items.associateBy { it.id }
    val localIds = remember(itemIds) { itemIds.toMutableStateList() }
    val gridState = rememberLazyGridState()
    val reorderableState = rememberReorderableLazyGridState(gridState) { from, to ->
        val fromIdx = localIds.indexOfFirst { it == from.key }
        val toIdx = localIds.indexOfFirst { it == to.key }
        if (fromIdx in localIds.indices && toIdx in localIds.indices) {
            localIds.add(toIdx, localIds.removeAt(fromIdx))
            onMoveOrder(localIds.toList())
        }
    }

    LazyLibraryGrid(
        modifier = Modifier.fillMaxSize(),
        coverMinWidth = coverMinWidth,
        contentPadding = contentPadding,
        state = gridState,
    ) {
        globalSearchItem(searchQuery, onGlobalSearchClicked)

        items(
            items = localIds,
            key = { it },
            contentType = { "library_comfortable_grid_item" },
        ) { id ->
            val libraryItem = itemsById.getValue(id)
            val manga = libraryItem.libraryManga.manga
            val gridItem: @Composable (Modifier) -> Unit = { itemModifier ->
                MangaComfortableGridItem(
                    modifier = itemModifier,
                    isSelected = manga.id in selection,
                    title = manga.title,
                    coverData = MangaCover(
                        mangaId = manga.id,
                        sourceId = manga.source,
                        isMangaFavorite = manga.favorite,
                        url = manga.thumbnailUrl,
                        lastModified = manga.coverLastModified,
                    ),
                    coverBadgeStart = {
                        DownloadsBadge(count = libraryItem.badges.downloadCount)
                        TranslatedBadge(count = libraryItem.badges.translatedCount)
                        UnreadBadge(count = libraryItem.badges.unreadCount)
                    },
                    coverBadgeEnd = {
                        LanguageBadge(
                            isLocal = libraryItem.badges.isLocal,
                            sourceLanguage = libraryItem.badges.sourceLanguage,
                        )
                    },
                    onLongClick = if (reorderEnabled) {
                        null
                    } else {
                        { onLongClick(libraryItem.libraryManga) }
                    },
                    onClick = { onClick(libraryItem.libraryManga) },
                    onClickContinueReading = if (onClickContinueReading != null && libraryItem.unreadCount > 0) {
                        { onClickContinueReading(libraryItem.libraryManga) }
                    } else {
                        null
                    },
                )
            }
            if (reorderEnabled) {
                ReorderableItem(reorderableState, key = libraryItem.id) {
                    gridItem(Modifier.longPressDraggableHandle())
                }
            } else {
                gridItem(Modifier)
            }
        }
    }
}
