package eu.kanade.tachiyomi.ui.download

import android.view.View
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import eu.davidea.viewholders.FlexibleViewHolder
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.model.formatDownloadFailure
import eu.kanade.tachiyomi.databinding.DownloadItemBinding
import eu.kanade.tachiyomi.util.view.popupMenu

/**
 * Class used to hold the data of a download.
 * All the elements from the layout file "download_item" are available in this class.
 *
 * @param view the inflated view for this holder.
 * @constructor creates a new download holder.
 */
class DownloadHolder(private val view: View, val adapter: DownloadAdapter) :
    FlexibleViewHolder(view, adapter) {

    private val binding = DownloadItemBinding.bind(view)

    init {
        setDragHandleView(binding.reorder)
        binding.menu.setOnClickListener { it.post { showPopupMenu(it) } }
        binding.retry.setOnClickListener { adapter.downloadItemListener.onRetryClick(bindingAdapterPosition) }
    }

    private lateinit var download: Download

    /**
     * Binds this holder with the given category.
     *
     * @param category The category to bind.
     */
    fun bind(download: Download) {
        this.download = download
        // Update the chapter name.
        binding.chapterTitle.text = download.chapter.name

        // Update the manga title
        binding.mangaFullTitle.text = download.manga.title

        notifyStatus()
    }

    /**
     * Updates visible failure hint / inline retry button / progress bar based on current status.
     */
    fun notifyStatus() {
        val isError = download.status == Download.State.ERROR
        binding.errorHint.isVisible = isError
        binding.retry.isVisible = isError
        binding.downloadProgress.isVisible = !isError
        if (isError) {
            binding.errorHint.text = formatDownloadFailure(itemView.context, download.failure)
        } else {
            val pages = download.pages
            if (pages == null) {
                binding.downloadProgress.progress = 0
                binding.downloadProgress.max = 1
            } else {
                binding.downloadProgress.max = pages.size * 100
                notifyProgress()
            }
        }
        notifyDownloadedPages()
    }

    /**
     * Updates the progress bar of the download.
     */
    fun notifyProgress() {
        val pages = download.pages ?: return
        if (binding.downloadProgress.max == 1) {
            binding.downloadProgress.max = pages.size * 100
        }
        binding.downloadProgress.setProgressCompat(download.totalProgress, true)
    }

    /**
     * Updates the text field of the number of downloaded pages.
     */
    fun notifyDownloadedPages() {
        val pages = download.pages
        if (pages == null) {
            binding.downloadProgressText.text = ""
        } else {
            binding.downloadProgressText.text = "${download.downloadedImages}/${pages.size}"
        }
    }

    override fun onItemReleased(position: Int) {
        super.onItemReleased(position)
        adapter.downloadItemListener.onItemReleased(position)
        binding.container.isDragged = false
    }

    override fun onActionStateChanged(position: Int, actionState: Int) {
        super.onActionStateChanged(position, actionState)
        if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
            binding.container.isDragged = true
        }
    }

    private fun showPopupMenu(view: View) {
        view.popupMenu(
            menuRes = R.menu.download_single,
            initMenu = {
                findItem(R.id.retry_download).isVisible = download.status == Download.State.ERROR
                val hasSeriesErrors = (0 until adapter.itemCount)
                    .asSequence()
                    .mapNotNull { adapter.getItem(it) as? DownloadItem }
                    .any { it.download.manga.id == download.manga.id && it.download.status == Download.State.ERROR }
                findItem(R.id.retry_series).isVisible = hasSeriesErrors
                findItem(R.id.move_to_top).isVisible = bindingAdapterPosition > 1
                findItem(R.id.move_to_bottom).isVisible =
                    bindingAdapterPosition != adapter.itemCount - 1
            },
            onMenuItemClick = {
                adapter.downloadItemListener.onMenuItemClick(bindingAdapterPosition, this)
            },
        )
    }
}
