package mihon.archive

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ArchiveReaderScanConcurrencyTest {

    @Test
    fun `scanEntries serializes delegate reads against nextEntry and fails closed on stale background readers`() {
        val inNextEntry = AtomicBoolean(false)
        val inDelegateRead = AtomicBoolean(false)
        val overlapObserved = AtomicBoolean(false)
        val readCalls = AtomicInteger(0)
        val firstReadEntered = CountDownLatch(1)
        val allowFirstReadFinish = CountDownLatch(1)
        val firstAdvanceEntered = CountDownLatch(1)

        var cursor = 0
        val delegate = object : InputStream() {
            private val payloads = arrayOf(byteArrayOf(11, 12, 13, 14), byteArrayOf(21, 22))
            private var pos = 0

            fun resetForEntry() {
                pos = 0
            }

            override fun read(): Int {
                if (inNextEntry.get()) overlapObserved.set(true)
                inDelegateRead.set(true)
                try {
                    val idx = cursor - 1
                    val callNo = readCalls.incrementAndGet()
                    if (idx == 0 && callNo == 1) {
                        firstReadEntered.countDown()
                        allowFirstReadFinish.await(5, TimeUnit.SECONDS)
                    }
                    val buf = payloads[idx]
                    return if (pos < buf.size) buf[pos++].toInt() and 0xff else -1
                } finally {
                    inDelegateRead.set(false)
                }
            }
        }

        val nextEntry: () -> ArchiveEntry? = {
            if (inDelegateRead.get()) overlapObserved.set(true)
            inNextEntry.set(true)
            try {
                if (cursor == 1) {
                    firstAdvanceEntered.countDown()
                }
                when (cursor++) {
                    0 -> {
                        delegate.resetForEntry()
                        ArchiveEntry("001.png", isFile = true)
                    }
                    1 -> {
                        delegate.resetForEntry()
                        ArchiveEntry("002.png", isFile = true)
                    }
                    else -> null
                }
            } finally {
                inNextEntry.set(false)
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        var staleStream: InputStream? = null
        var firstWorkerRead: Int = -1
        var staleReadException: Throwable? = null
        var future: java.util.concurrent.Future<*>? = null
        try {
            ArchiveReader.scanEntries(nextEntry, delegate, maxEntries = 10) { entry, openCurrentStream ->
                val stream = openCurrentStream()
                if (entry.name == "001.png") {
                    staleStream = stream
                    future = executor.submit {
                        // First read starts while entry 1 is active and holds scanLock briefly.
                        firstWorkerRead = stream.read()
                        // Wait until nextEntry() loop has moved past entry 1 (once scanLock releases).
                        Thread.sleep(25)
                        try {
                            stream.read()
                        } catch (t: Throwable) {
                            staleReadException = t
                        }
                    }
                    firstReadEntered.await(5, TimeUnit.SECONDS) shouldBe true
                    allowFirstReadFinish.countDown()
                } else {
                    stream.read() shouldBe 21
                }
            }

            future?.get(5, TimeUnit.SECONDS)
            firstWorkerRead shouldBe 11
            overlapObserved.get() shouldBe false
            (staleReadException is IOException) shouldBe true
            shouldThrow<IOException> {
                staleStream!!.read()
            }
        } finally {
            allowFirstReadFinish.countDown()
            executor.shutdownNow()
        }
    }
}
