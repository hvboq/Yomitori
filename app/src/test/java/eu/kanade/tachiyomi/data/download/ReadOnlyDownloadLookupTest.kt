package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class ReadOnlyDownloadLookupTest {
    @Test
    fun `normal alias order and URI deduplication retain the original matching ordinal`() {
        val metadata = Node(1, false)
        val body = Node(2, true)
        val later = Node(3, true)
        val files = mapOf("current" to metadata, "same-uri" to metadata, "legacy" to body, "later" to later)
        val probes = mutableListOf<Int>()
        val result = probeReadOnlyDownloadCandidates(
            listOf("missing", "current", "same-uri", "legacy", "later"),
            find = files::get,
            identity = Node::identity,
            readable = {
                probes.add(it.identity)
                it.readable
            },
        )
        assertTrue(result.found)
        assertEquals(3, result.firstReadableCandidateOrdinal)
        assertEquals(listOf(1, 2), probes)
    }

    @Test
    fun `an existing metadata container does not become a readable downloaded chapter`() {
        val result = probeReadOnlyDownloadCandidates(
            listOf("current", "legacy"),
            find = { if (it == "current") Node(1, false) else null },
            identity = Node::identity,
            readable = Node::readable,
        )
        assertTrue(result.found)
        assertNull(result.firstReadableCandidateOrdinal)
        val absent = probeReadOnlyDownloadCandidates<Node, Int>(
            listOf("missing"),
            find = { null },
            identity = Node::identity,
            readable = Node::readable,
        )
        assertFalse(absent.found)
        assertNull(absent.firstReadableCandidateOrdinal)
    }

    @Test
    fun `provider callback failures propagate instead of becoming absent observations`() {
        val failure = IOException("neutral-provider-failure")
        val thrown = assertThrows<IOException> {
            probeReadOnlyDownloadCandidates<Node, Int>(
                listOf("readable", "later-provider-failure"),
                find = { if (it == "readable") Node(1, true) else throw failure },
                identity = Node::identity,
                readable = Node::readable,
            )
        }
        assertSame(failure, thrown)
    }

    private data class Node(val identity: Int, val readable: Boolean)
}
