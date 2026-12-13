package tachiyomi.core.common.util.system

import com.hippo.unifile.UniFile
import java.io.IOException
import java.util.UUID

/** A zero-byte receipt that records the source and the number of committed parts. */
object TallImageSplit {
    private const val RECEIPT_NAMESPACE = ".yomitori-split-"
    private const val WORK_NAMESPACE = ".yomitori-split-work-"
    private const val TOKEN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val receiptName = Regex("\\.yomitori-split-([0-9]{3,})-v1-([1-9][0-9]*)-([0-9a-f]{64})-($TOKEN)\\.tmp")
    private val workName = Regex("\\.yomitori-split-work-([0-9]{3,})-($TOKEN)\\.tmp")

    class Receipt internal constructor(
        val count: Int,
        val file: UniFile,
        val workName: String,
        internal val sourceSha256: String,
    )

    fun isWorkName(name: String): Boolean = name.startsWith(WORK_NAMESPACE)

    fun receiptPrefix(name: String): String? {
        if (isWorkName(name)) {
            if (!workName.matches(name)) throw IOException("Invalid tall image work name")
            return null
        }
        if (!name.startsWith(RECEIPT_NAMESPACE)) return null
        return parse(name).groupValues[1]
    }

    fun receipt(directory: UniFile, prefix: String): Receipt? = receipt(children(directory), prefix)

    fun receipt(files: List<UniFile>, prefix: String): Receipt? {
        val candidates = files.filter { file ->
            val name = file.name ?: return@filter false
            !isWorkName(name) && name.startsWith(RECEIPT_NAMESPACE) &&
                name.removePrefix(RECEIPT_NAMESPACE).takeWhile { it in '0'..'9' } == prefix
        }
        if (candidates.size > 1) throw IOException("Tall image receipts are ambiguous")
        val file = candidates.singleOrNull() ?: return null
        val name = file.name ?: throw IOException("Cannot identify the tall image receipt")
        val (_, count, sha, token) = parse(name).destructured
        if (!file.isFile || files.count { it.uri == file.uri } != 1 ||
            file.openInputStream().use { it.read() != -1 }
        ) {
            throw IOException("Cannot verify the tall image receipt")
        }
        return Receipt(count.toInt(), file, "$WORK_NAMESPACE$prefix-$token.tmp", sha)
    }

    internal fun create(directory: UniFile, prefix: String, count: Int, sha: String): Receipt {
        val token = UUID.randomUUID().toString()
        val name = "$RECEIPT_NAMESPACE$prefix-v1-$count-$sha-$token.tmp"
        parse(name)
        if (directory.findFile(name) != null) throw IOException("Tall image receipt name collision")
        val file = directory.createFile(name) ?: throw IOException("Cannot create the tall image receipt")
        val created = receipt(directory, prefix)
        if (created == null || file.name != name || created.file.uri != file.uri || created.file.name != name) {
            throw IOException("Cannot verify the new tall image receipt")
        }
        return created
    }

    internal fun children(directory: UniFile): List<UniFile> = directory.listFiles()?.toList()
        ?: throw IOException("Cannot inspect the tall image directory")

    internal fun isPageWork(name: String, prefix: String): Boolean =
        name.removePrefix(WORK_NAMESPACE).takeWhile { it in '0'..'9' } == prefix && isWorkName(name)

    private fun parse(name: String): MatchResult {
        val match = receiptName.matchEntire(name) ?: throw IOException("Invalid tall image receipt name")
        if (match.groupValues[2].toIntOrNull()?.let { it >= 2 } != true) {
            throw IOException("Invalid tall image receipt part count")
        }
        return match
    }
}
