package mihon.core.archive

class ArchiveEntry(
    val name: String,
    val isFile: Boolean,
) {
    /**
     * Translated chapters retain originals, masks and metadata under `.yakuyomi` or dotfiles,
     * and macOS archives may include `__MACOSX` metadata entries.
     */
    fun isTranslationMaterial(): Boolean = name.trim()
        .replace('\\', '/')
        .split('/')
        .any { segment ->
            segment.equals(".yakuyomi", ignoreCase = true) ||
                segment.equals("__MACOSX", ignoreCase = true) ||
                (segment.length > 1 && segment.startsWith('.'))
        }
}
