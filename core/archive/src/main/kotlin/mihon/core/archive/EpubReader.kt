package mihon.core.archive

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * Wrapper over ArchiveReader to load files in epub format.
 */
class EpubReader @JvmOverloads constructor(
    private val reader: ArchiveReader,
    private val maxContainerBytes: Int = MAX_CONTAINER_BYTES,
    private val maxPackageBytes: Int = MAX_PACKAGE_BYTES,
    private val maxXhtmlBytes: Int = MAX_XHTML_BYTES,
    private val maxTotalXhtmlBytes: Long = MAX_TOTAL_XHTML_BYTES,
    private val maxSpineItems: Int = MAX_SPINE_ITEMS,
) : Closeable by reader {

    init {
        require(maxContainerBytes >= 0) { "maxContainerBytes must be non-negative" }
        require(maxPackageBytes >= 0) { "maxPackageBytes must be non-negative" }
        require(maxXhtmlBytes >= 0) { "maxXhtmlBytes must be non-negative" }
        require(maxTotalXhtmlBytes >= 0L) { "maxTotalXhtmlBytes must be non-negative" }
        require(maxSpineItems >= 0) { "maxSpineItems must be non-negative" }
    }

    /**
     * Path separator used by this epub.
     */
    private val pathSeparator = getPathSeparator()

    /**
     * Returns an input stream for reading the contents of the specified zip file entry.
     */
    fun getInputStream(entryName: String): InputStream? {
        return reader.getInputStream(entryName)
    }

    /**
     * Returns the path of all the images found in the epub file.
     */
    fun getImagesFromPages(): List<String> {
        val ref = getPackageHref()
        val doc = getPackageDocument(ref)
        return pageImagesSequence(doc, ref).toList()
    }

    /** Prefer the declared cover, then the legacy cover ID, before using a reading-order image. */
    fun getCoverImagePath(isUsable: (String) -> Boolean): String? {
        val ref = getPackageHref()
        val doc = getPackageDocument(ref)
        val items = doc.packageSection("manifest")?.childrenNamed("item").orEmpty()
        val legacyId = doc.packageSection("metadata")?.childrenNamed("meta")
            ?.firstOrNull { it.attr("name").equals("cover", ignoreCase = true) }?.attr("content")
        val declared = items.filter { "cover-image" in it.attr("properties").split(' ', '\t', '\r', '\n') }
        val legacy = items.firstOrNull { !legacyId.isNullOrBlank() && it.attr("id") == legacyId }
        val base = getParentDirectory(ref)
        return (declared + listOfNotNull(legacy)).asSequence()
            .filter { it.attr("media-type").startsWith("image/", ignoreCase = true) && it.attr("href").isNotBlank() }
            .map { resolveZipPath(base, it.attr("href")) }
            .distinct()
            .firstOrNull(isUsable)
            ?: lazySpineImagesSequence(doc, ref)
                .distinct()
                .firstOrNull(isUsable)
    }

    /**
     * Returns the path to the package document.
     */
    fun getPackageHref(): String {
        val meta = getInputStream(resolveZipPath("META-INF", "container.xml"))
        if (meta != null) {
            val bytes = meta.use {
                readBoundedBytes(it, maxContainerBytes) {
                    "EPUB container.xml exceeds maximum size ($maxContainerBytes bytes)"
                }
            }
            val metaDoc = Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())
            val container = metaDoc.children().firstOrNull {
                it.tag().localName().equals("container", ignoreCase = true)
            }
            // Older books also put rootfile directly under container.
            val rootfiles = container?.childrenNamed("rootfiles")?.firstOrNull() ?: container
            val path = rootfiles?.childrenNamed("rootfile")?.firstOrNull()?.attr("full-path")
            if (!path.isNullOrBlank()) {
                return resolveZipPath("", path)
            }
        }
        return resolveZipPath("OEBPS", "content.opf")
    }

    /**
     * Returns the package document where all the files are listed.
     */
    fun getPackageDocument(ref: String): Document {
        val stream = getInputStream(ref) ?: throw IOException("Missing EPUB package document: $ref")
        val bytes = stream.use {
            readBoundedBytes(it, maxPackageBytes) {
                "EPUB package document exceeds maximum size ($maxPackageBytes bytes)"
            }
        }
        return Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())
    }

    /** The metadata section belonging to the package itself. */
    fun getPackageMetadata(): Element? = getPackageDocument(getPackageHref()).packageSection("metadata")

    private fun Document.packageSection(name: String): Element? =
        children().firstOrNull { it.tag().localName().equals("package", ignoreCase = true) }
            ?.childrenNamed(name)?.firstOrNull()

    // Match the parent vocabulary, including older books without an OPF namespace declaration.
    private fun Element.childrenNamed(name: String): List<Element> = children().filter {
        it.tag().localName().equals(name, ignoreCase = true) && it.tag().namespace() == tag().namespace()
    }

    /**
     * Returns all the pages from the epub.
     */
    private fun spineDocuments(document: Document, basePath: String): Map<String, String> {
        val spine = document.packageSection("spine")?.childrenNamed("itemref").orEmpty()
        if (spine.size > maxSpineItems) {
            throw IOException("EPUB spine exceeds maximum item count ($maxSpineItems)")
        }
        val manifest = document.packageSection("manifest")?.childrenNamed("item").orEmpty()
            .associateByTo(HashMap()) { it.id() }
        return buildMap {
            for (itemRef in spine) {
                val item = resolveSpineItem(itemRef.attr("idref"), manifest) ?: continue
                val path = resolveZipPath(basePath, item.attr("href"))
                putIfAbsent(path, item.spineMediaType())
            }
        }
    }

    private fun Element.spineMediaType(): String = attr("media-type").substringBefore(';').trim().lowercase()

    private fun resolveSpineItem(id: String, manifest: MutableMap<String, Element>): Element? {
        var item = manifest[id] ?: return null
        if (item.spineMediaType() in spineMediaTypes) return item

        val chain = mutableListOf<String>()
        do {
            // Removing each unresolved ID stops cycles. A dead end stays absent for later spine entries.
            chain.add(item.id())
            manifest.remove(item.id())
            val fallback = item.attr("fallback").trim()
            if (fallback.isEmpty()) return null
            item = manifest[fallback] ?: return null
        } while (item.spineMediaType() !in spineMediaTypes)
        for (alias in chain) manifest[alias] = item
        return item
    }

    /**
     * Extracts each spine document once, within the per-document and cumulative byte limits.
     */
    /** Lazily inspects spine documents one at a time for cover discovery without buffering the whole book. */
    private fun lazySpineImagesSequence(document: Document, packageHref: String): Sequence<String> = sequence {
        val pages = spineDocuments(document, getParentDirectory(packageHref))
        if (pages.isEmpty()) return@sequence
        var remainingTotalExpansion = maxTotalXhtmlBytes
        var totalXhtmlBytes = 0L
        for ((entryPath, mediaType) in pages) {
            val remainingBudget = maxTotalXhtmlBytes - totalXhtmlBytes
            val pageLimit = minOf(maxXhtmlBytes.toLong(), remainingBudget).toInt()
            val stream = getInputStream(entryPath) ?: throw IOException("Missing EPUB page: $entryPath")
            val bytes = stream.use {
                readBoundedBytes(it, pageLimit) {
                    if (remainingBudget < maxXhtmlBytes.toLong()) {
                        "EPUB spine document total size exceeds maximum budget ($maxTotalXhtmlBytes bytes)"
                    } else {
                        "EPUB spine document exceeds maximum size ($maxXhtmlBytes bytes)"
                    }
                }
            }
            totalXhtmlBytes += bytes.size.toLong()
            val imageBasePath = getParentDirectory(entryPath)
            var remainingPageExpansion = maxXhtmlBytes
            val references = pageImageReferences(bytes, mediaType) { cost ->
                if (cost > remainingPageExpansion) throw IOException("EPUB SVG reference expansion exceeds page limit")
                if (cost > remainingTotalExpansion) throw IOException("EPUB SVG reference expansion exceeds book limit")
                remainingPageExpansion -= cost
                remainingTotalExpansion -= cost
            }
            for (reference in references) {
                val href = reference.trim()
                if (href.isEmpty() || href.startsWith('#') || href.startsWith('?') ||
                    href.startsWith("//") || uriScheme.containsMatchIn(href)
                ) {
                    continue
                }
                yield(resolveZipPath(imageBasePath, href))
            }
        }
    }

    private fun pageImagesSequence(document: Document, packageHref: String): Sequence<String> = sequence {
        val pages = spineDocuments(document, getParentDirectory(packageHref))
        if (pages.isEmpty()) return@sequence

        val extractedPages = HashMap<String, ByteArray>(pages.size)
        var scannedAnyEntry = false
        var scannedTotalXhtmlBytes = 0L
        reader.forEachEntry { entry, openCurrentStream ->
            scannedAnyEntry = true
            if (entry.isFile && entry.name in pages && entry.name !in extractedPages) {
                val remainingBudget = maxTotalXhtmlBytes - scannedTotalXhtmlBytes
                val pageLimit = minOf(maxXhtmlBytes.toLong(), remainingBudget).toInt()
                val bytes = openCurrentStream().use {
                    readBoundedBytes(it, pageLimit) {
                        if (remainingBudget < maxXhtmlBytes.toLong()) {
                            "EPUB spine document total size exceeds maximum budget ($maxTotalXhtmlBytes bytes)"
                        } else {
                            "EPUB spine document exceeds maximum size ($maxXhtmlBytes bytes)"
                        }
                    }
                }
                scannedTotalXhtmlBytes += bytes.size.toLong()
                extractedPages[entry.name] = bytes
            }
        }

        var remainingTotalExpansion = maxTotalXhtmlBytes
        var fallbackTotalXhtmlBytes = 0L
        for ((entryPath, mediaType) in pages) {
            val bytes = if (scannedAnyEntry) {
                extractedPages[entryPath] ?: throw IOException("Missing EPUB page: $entryPath")
            } else {
                val remainingBudget = maxTotalXhtmlBytes - fallbackTotalXhtmlBytes
                val pageLimit = minOf(maxXhtmlBytes.toLong(), remainingBudget).toInt()
                val stream = getInputStream(entryPath) ?: throw IOException("Missing EPUB page: $entryPath")
                stream.use {
                    readBoundedBytes(it, pageLimit) {
                        if (remainingBudget < maxXhtmlBytes.toLong()) {
                            "EPUB spine document total size exceeds maximum budget ($maxTotalXhtmlBytes bytes)"
                        } else {
                            "EPUB spine document exceeds maximum size ($maxXhtmlBytes bytes)"
                        }
                    }
                }.also { fallbackTotalXhtmlBytes += it.size.toLong() }
            }
            val imageBasePath = getParentDirectory(entryPath)

            var remainingPageExpansion = maxXhtmlBytes
            val references = pageImageReferences(bytes, mediaType) { cost ->
                // Reused SVG groups can produce more nodes and image paths than the source contains.
                if (cost > remainingPageExpansion) throw IOException("EPUB SVG reference expansion exceeds page limit")
                if (cost > remainingTotalExpansion) throw IOException("EPUB SVG reference expansion exceeds book limit")
                remainingPageExpansion -= cost
                remainingTotalExpansion -= cost
            }
            for (reference in references) {
                val href = reference.trim()
                if (href.isEmpty() || href.startsWith('#') || href.startsWith('?') ||
                    href.startsWith("//") || uriScheme.containsMatchIn(href)
                ) {
                    continue
                }
                yield(resolveZipPath(imageBasePath, href))
            }
        }
    }

    private fun pageImageReferences(bytes: ByteArray, mediaType: String, chargeExpansion: (Int) -> Unit): List<String> {
        val xml = Jsoup.parse(bytes.inputStream(), null, "", Parser.xmlParser())
        val standalone = mediaType == SVG_MEDIA_TYPE
        val legacy = !standalone && xml.children().firstOrNull()?.isUnqualified() == true
        // Preserve HTML error recovery and the <image src> alias in unqualified books.
        val document = if (legacy && xml.select("*|img, *|image").all { it.isUnqualified() }) {
            Jsoup.parse(bytes.inputStream(), null, "")
        } else {
            xml
        }
        val root = document.children().firstOrNull() ?: return emptyList()
        if (standalone && (root.tag().namespace() != Parser.NamespaceSvg || root.tag().localName() != "svg")) {
            return emptyList()
        }
        val targets by lazy {
            buildMap<String, Element> {
                for (element in document.select("[id]")) putIfAbsent(element.id(), element)
            }
        }
        val active = mutableSetOf<Element>()
        var instanceDepth = 0
        val images = mutableListOf<String>()
        fun addImage(href: String) {
            if (instanceDepth > 0) chargeExpansion(href.length + 1)
            images.add(href)
        }
        val visit = DeepRecursiveFunction<ImageVisit, Unit> { (node, parentNamespace, isUseTarget) ->
            if (instanceDepth > 0) chargeExpansion(node.tagName().length + 2)
            val tag = node.tag()
            val name = tag.localName()
            val html = tag.namespace() == Parser.NamespaceHtml || (legacy && node.isUnqualified())
            val svgNamespace = parentNamespace ?: when {
                tag.namespace() == Parser.NamespaceSvg -> Parser.NamespaceSvg
                html && node.tagName().equals("svg", true) -> tag.namespace()
                else -> null
            }
            if (svgNamespace == null) {
                if (html && (name.equals("img", true) || name.equals("image", true))) {
                    addImage(node.attr("src"))
                }
                for (child in node.children()) callRecursive(ImageVisit(child))
                return@DeepRecursiveFunction
            }
            if (tag.namespace() != svgNamespace || !active.add(node)) return@DeepRecursiveFunction
            val svgName = if (svgNamespace == Parser.NamespaceSvg) name else name.lowercase()
            when (svgName) {
                "svg", "g", "a", "symbol" -> {
                    if (svgName != "symbol" || isUseTarget) {
                        for (child in node.children()) callRecursive(ImageVisit(child, svgNamespace))
                    }
                }
                "image" -> node.svgHref(allowUnboundXlink = !standalone)?.let(::addImage)
                "use" -> {
                    val link = node.svgHref(allowUnboundXlink = !standalone).orEmpty()
                    if (instanceDepth > 0) chargeExpansion(link.length)
                    val href = link.trim()
                    if (href.length > 1 && href.startsWith('#')) {
                        val id = percentEscapes.replace(href.substring(1)) { decodePercentEscapes(it.value) }
                        targets[id]?.let {
                            instanceDepth++
                            callRecursive(ImageVisit(it, svgNamespace, isUseTarget = true))
                            instanceDepth--
                        }
                    }
                }
                "switch" -> if (!standalone) {
                    // Preserve the existing image order for inline SVG conditional branches.
                    for (child in node.children()) callRecursive(ImageVisit(child, svgNamespace))
                }
                "foreignObject", "foreignobject" -> if (!standalone) {
                    for (child in node.children()) callRecursive(ImageVisit(child))
                }
            }
            active.remove(node)
        }
        visit(ImageVisit(if (standalone) root else document))
        return images
    }

    private data class ImageVisit(val node: Element, val svgNamespace: String? = null, val isUseTarget: Boolean = false)

    private fun Element.isUnqualified(): Boolean = tagName() == tag().localName() &&
        (tag().namespace() == Parser.NamespaceXml || tag().namespace().isEmpty())

    private fun Element.svgHref(allowUnboundXlink: Boolean): String? {
        if (hasAttr("href")) return attr("href")
        return attributes().firstOrNull {
            it.localName() == "href" && (
                it.namespace() == "http://www.w3.org/1999/xlink" ||
                    (allowUnboundXlink && it.namespace().isEmpty() && it.key == "xlink:href")
                )
        }?.value
    }

    /**
     * Returns the path separator used by the epub file.
     */
    private fun getPathSeparator(): String {
        val meta = getInputStream("META-INF\\container.xml")
        return if (meta != null) {
            meta.close()
            "\\"
        } else {
            "/"
        }
    }

    /**
     * Resolves a zip path lexically from base and relative components without touching the host filesystem.
     */
    private fun resolveZipPath(basePath: String, href: String): String {
        // Decode only the new reference. The base directory is already a ZIP entry name.
        val relativePath = percentEscapes.replace(href.substringBefore('#').substringBefore('?')) {
            decodePercentEscapes(it.value)
        }
        val isRootRelative = relativePath.startsWith('/') ||
            relativePath.startsWith('\\') ||
            relativePath.startsWith(pathSeparator)
        val segments = ArrayDeque<String>()
        fun appendSegments(path: String) {
            for (segment in path.split('/', '\\')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (segments.isNotEmpty()) segments.removeLast()
                    else -> segments.addLast(segment)
                }
            }
        }
        if (!isRootRelative) {
            appendSegments(basePath)
        }
        appendSegments(relativePath)
        return segments.joinToString(pathSeparator)
    }

    /**
     * Gets the parent directory of a path.
     */
    private fun getParentDirectory(path: String): String {
        val separatorIndex = path.lastIndexOf(pathSeparator)
        return if (separatorIndex >= 0) {
            path.substring(0, separatorIndex)
        } else {
            ""
        }
    }

    companion object {
        const val MAX_CONTAINER_BYTES = 256 * 1024
        const val MAX_PACKAGE_BYTES = 4 * 1024 * 1024
        const val MAX_XHTML_BYTES = 2 * 1024 * 1024
        const val MAX_TOTAL_XHTML_BYTES = 32L * 1024 * 1024
        const val MAX_SPINE_ITEMS = 4_096

        private const val SVG_MEDIA_TYPE = "image/svg+xml"
        private val spineMediaTypes = setOf("application/xhtml+xml", SVG_MEDIA_TYPE)
        private const val READ_BUFFER_BYTES = 8 * 1024
        private val uriScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
        private val percentEscapes = Regex("(?:%[0-9a-fA-F]{2})+")

        private fun decodePercentEscapes(value: String): String {
            val bytes = ByteArray(value.length / 3)
            for (index in bytes.indices) {
                val offset = index * 3
                bytes[index] = value.substring(offset + 1, offset + 3).toInt(16).toByte()
            }
            return bytes.toString(Charsets.UTF_8)
        }

        private fun readBoundedBytes(
            stream: InputStream,
            maxBytes: Int,
            limitExceededMessage: () -> String,
        ): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var total = 0
            while (true) {
                val remaining = maxBytes - total
                val toRead = minOf(buffer.size.toLong(), remaining.toLong() + 1L).toInt()
                val count = stream.read(buffer, 0, toRead)
                if (count < 0) return output.toByteArray()
                if (count == 0) continue
                if (count > remaining) {
                    throw IOException(limitExceededMessage())
                }
                output.write(buffer, 0, count)
                total += count
            }
        }
    }
}
