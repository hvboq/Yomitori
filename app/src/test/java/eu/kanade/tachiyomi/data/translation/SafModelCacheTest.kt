package eu.kanade.tachiyomi.data.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import li.joye.yakuyomi.engine.ModelFileAccess
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SafModelCacheTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `same length changed source replaces the stale bytes`() {
        val cache = cache()
        val old = payload(1)
        val updated = payload(2)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val sentinel = sentinel(cache)

        resolve(cache, updated) shouldBe target

        target.readBytes().contentEquals(updated) shouldBe true
        target.readBytes().contentEquals(old) shouldBe false
        sentinel.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf("model.bin", "sentinel.txt")
    }

    @Test
    fun `identical content reuses the cache without output writes or observed attribute changes`() {
        val cache = cache()
        val bytes = payload(3)
        val target = File(cache, "model.bin").apply { writeBytes(bytes) }
        Files.setLastModifiedTime(target.toPath(), FileTime.fromMillis(1_600_000_000_000))
        val before = identity(target)
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream = error("Identical cache must not be written")
            override fun publish(temporary: File, target: File) = error("Identical cache must not be replaced")
        }
        val opens = AtomicInteger()

        SafModelCache.ensureLocal(cache, "model.bin", { bytes.size.toLong() }, {
            opens.incrementAndGet()
            bytes.inputStream()
        }, fileIo = io) shouldBe target

        opens.get() shouldBe 1
        identity(target) shouldBe before
        target.readBytes().contentEquals(bytes) shouldBe true
        names(cache) shouldBe setOf("model.bin")
    }

    @Test
    fun `new cache and null name use the verified source and legacy fallback`() {
        val cache = cache()
        val bytes = payload(4)

        val target = SafModelCache.ensureLocal(cache, null, { bytes.size.toLong() }, { bytes.inputStream() })

        target.name shouldBe "model.onnx"
        target.parentFile shouldBe cache
        target.readBytes().contentEquals(bytes) shouldBe true
        names(cache) shouldBe setOf("model.onnx")
    }

    @Test
    fun `unknown provider lengths still require complete bounded source streams`() {
        val cache = cache()
        val bytes = payload(5)
        for ((index, reported) in listOf(0L, -1L).withIndex()) {
            val target = SafModelCache.ensureLocal(cache, "unknown-$index.bin", { reported }, { bytes.inputStream() })
            target.readBytes().contentEquals(bytes) shouldBe true
        }
        names(cache) shouldBe setOf("unknown-0.bin", "unknown-1.bin")
    }

    @Test
    fun `short provider stream fails before touching an existing cache`() {
        val cache = cache()
        val old = payload(6, 64)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)

        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 256L }, { payload(7, 32).inputStream() })
        }
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 16L }, { payload(7, 32).inputStream() })
        }

        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `reported size change during the initial read is rejected without output`() {
        val cache = cache()
        val old = payload(8)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val reads = AtomicInteger()

        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", {
                if (reads.getAndIncrement() == 0) 256L else 255L
            }, { payload(9).inputStream() })
        }

        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `source changing between hash and copy preserves the previous model`() {
        val cache = cache()
        val old = payload(10)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val opens = AtomicInteger()

        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 256L }, {
                payload(if (opens.getAndIncrement() == 0) 11 else 12).inputStream()
            })
        }

        opens.get() shouldBe 2
        assertPreserved(cache, target, old, before)

        val stagedLengthOpens = AtomicInteger()
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", {
                if (stagedLengthOpens.get() == 2) 255L else 256L
            }, {
                stagedLengthOpens.incrementAndGet()
                payload(11).inputStream()
            })
        }

        stagedLengthOpens.get() shouldBe 2
        assertPreserved(cache, target, old, before)

        val stagedShortOpens = AtomicInteger()
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 256L }, {
                val bytes = if (stagedShortOpens.getAndIncrement() == 0) payload(11) else payload(11, 32)
                bytes.inputStream()
            })
        }

        stagedShortOpens.get() shouldBe 2
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `initial source read exception never falls back to a same sized cache`() {
        val cache = cache()
        val old = payload(13)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val failure = IOException("neutral source failure")

        val caught = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 256L }, { throw failure })
        }

        assertSame(failure, caught)
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `copy read failure cleans its partial staging file and preserves the cache`() {
        val cache = cache()
        val old = payload(14)
        val updated = payload(15)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val opens = AtomicInteger()
        val failure = IOException("neutral copy read failure")

        val caught = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                if (opens.getAndIncrement() == 0) updated.inputStream() else failingInput(updated, failure)
            })
        }

        assertSame(failure, caught)
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `output write failure leaves the previous cache intact`() {
        val cache = cache()
        val old = payload(16)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val failure = IOException("neutral output write failure")
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                val delegate = super.openTemporary(file)
                return object : FilterOutputStream(delegate) {
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        out.write(bytes, offset, minOf(7, length))
                        throw failure
                    }
                }
            }
        }

        val caught = shouldThrow<IOException> { resolve(cache, payload(17), fileIo = io) }

        assertSame(failure, caught)
        (caught is ModelSourceException) shouldBe false
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `input close failure after copy does not publish the new model`() {
        val cache = cache()
        val old = payload(18)
        val updated = payload(19)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val opens = AtomicInteger()
        val failure = IOException("neutral input close failure")

        val caught = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                if (opens.getAndIncrement() == 0) {
                    updated.inputStream()
                } else {
                    object : ByteArrayInputStream(updated) {
                        override fun close() {
                            throw failure
                        }
                    }
                }
            })
        }

        assertSame(failure, caught)
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `output close is primary and input close stays suppressed before publication`() {
        val cache = cache()
        val old = payload(20)
        val updated = payload(21)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val opens = AtomicInteger()
        val outputFailure = IOException("neutral output close failure")
        val inputFailure = IOException("neutral second input close failure")
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                val delegate = super.openTemporary(file)
                return object : FilterOutputStream(delegate) {
                    override fun close() {
                        super.close()
                        throw outputFailure
                    }
                }
            }
        }

        val caught = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                if (opens.getAndIncrement() == 0) {
                    updated.inputStream()
                } else {
                    object : ByteArrayInputStream(updated) {
                        override fun close() {
                            throw inputFailure
                        }
                    }
                }
            }, fileIo = io)
        }

        assertSame(outputFailure, caught)
        caught.suppressed.toList() shouldBe listOf(inputFailure)
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `staging readback rejects bytes changed after the output was closed`() {
        val cache = cache()
        val old = payload(22)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                val delegate = super.openTemporary(file)
                return object : FilterOutputStream(delegate) {
                    override fun close() {
                        super.close()
                        file.appendBytes(byteArrayOf(1))
                    }
                }
            }
        }

        val caught = shouldThrow<IOException> { resolve(cache, payload(23), fileIo = io) }

        (caught is ModelSourceException) shouldBe false
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `atomic publication failure leaves the previous cache and removes staging`() {
        val cache = cache()
        val old = payload(24)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val failure = IOException("neutral atomic publication failure")
        val io = object : DelegatingIo() {
            override fun publish(temporary: File, target: File) {
                throw failure
            }
        }

        val caught = shouldThrow<IOException> { resolve(cache, payload(25), fileIo = io) }

        assertSame(failure, caught)
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `failed cleanup preserves the original error and does not recursively delete an unexpected directory`() {
        val cache = cache()
        val old = payload(26)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val failure = IOException("neutral publication rejection")
        var retained: File? = null
        val io = object : DelegatingIo() {
            override fun publish(temporary: File, target: File) {
                Files.delete(temporary.toPath())
                Files.createDirectory(temporary.toPath())
                File(temporary, "unexpected.txt").writeText(SENTINEL)
                retained = temporary
                throw failure
            }
        }

        val caught = shouldThrow<IOException> { resolve(cache, payload(27), fileIo = io) }

        assertSame(failure, caught)
        caught.suppressed.size shouldBe 1
        (caught.suppressed.single() is IOException) shouldBe true
        File(checkNotNull(retained), "unexpected.txt").readText() shouldBe SENTINEL
        target.readBytes().contentEquals(old) shouldBe true
        identity(target) shouldBe before
    }

    @Test
    fun `cancellation and fatal copy failures keep their original throwable identity`() {
        val cache = cache()
        val old = payload(28)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        val updated = payload(29)
        for (failure in listOf(CancellationException("neutral cancellation"), LinkageError("neutral fatal failure"))) {
            val opens = AtomicInteger()
            val caught = try {
                SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                    if (opens.getAndIncrement() == 0) updated.inputStream() else failingInput(updated, failure)
                })
                error("Copy must propagate the original failure")
            } catch (error: Throwable) {
                error
            }
            assertSame(failure, caught)
            assertPreserved(cache, target, old, before)
        }
    }

    @Test
    fun `unsafe names are rejected before opening any source or touching a sibling`() {
        val cache = cache()
        val outside = temporary.resolve("outside.bin").toFile().apply { writeText(SENTINEL) }
        val opens = AtomicInteger()
        for (name in listOf(
            "", ".", "..", "../outside.bin", "nested/model.bin", "nested\\model.bin",
            "/absolute.bin", "C:relative.bin", "bad\u0000name.bin",
        )) {
            shouldThrow<IllegalArgumentException> {
                SafModelCache.ensureLocal(cache, name, { 10L }, {
                    opens.incrementAndGet()
                    payload(30, 10).inputStream()
                })
            }
        }
        opens.get() shouldBe 0
        outside.readText() shouldBe SENTINEL
        names(cache) shouldBe emptySet()
    }

    @Test
    fun `directory target is rejected before the source is opened`() {
        val cache = cache()
        val target = File(cache, "model.bin").apply { mkdir() shouldBe true }
        val nested = File(target, "existing.txt").apply { writeText(SENTINEL) }
        val opens = AtomicInteger()

        shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 10L }, {
                opens.incrementAndGet()
                payload(31, 10).inputStream()
            })
        }

        opens.get() shouldBe 0
        nested.readText() shouldBe SENTINEL
        target.isDirectory shouldBe true
    }

    @Test
    fun `empty source and oversized declared or streamed sources never replace an existing model`() {
        val cache = cache()
        val old = payload(32, 16)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)
        var opened = false
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 33L }, {
                opened = true
                payload(33, 33).inputStream()
            }, maximumBytes = 32)
        }
        opened shouldBe false
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { -1L }, { payload(34, 33).inputStream() }, maximumBytes = 32)
        }
        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { 0L }, { byteArrayOf().inputStream() }, maximumBytes = 32)
        }
        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `non progressing stream is rejected without a cache fallback`() {
        val cache = cache()
        val old = payload(35)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val before = identity(target)

        shouldThrow<ModelSourceException> {
            SafModelCache.ensureLocal(cache, "model.bin", { -1L }, {
                object : InputStream() {
                    override fun read(): Int = 0
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
                }
            })
        }

        assertPreserved(cache, target, old, before)
    }

    @Test
    fun `concurrent identical source requests publish once and leave no partial files`() {
        val cache = cache()
        val old = payload(36, 128 * 1024)
        val updated = payload(37, old.size)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        val sentinel = sentinel(cache)
        val publications = AtomicInteger()
        val staging = AtomicInteger()
        val sourceOpens = AtomicInteger()
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                staging.incrementAndGet()
                return super.openTemporary(file)
            }
            override fun publish(temporary: File, target: File) {
                publications.incrementAndGet()
                super.publish(temporary, target)
            }
        }
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 8).map {
                pool.submit<File> {
                    check(gate.await(5, TimeUnit.SECONDS))
                    SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                        sourceOpens.incrementAndGet()
                        updated.inputStream()
                    }, fileIo = io)
                }
            }
            gate.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) shouldBe target }
        } finally {
            gate.countDown()
            pool.shutdownNow()
            check(pool.awaitTermination(5, TimeUnit.SECONDS))
        }

        staging.get() shouldBe 1
        publications.get() shouldBe 1
        sourceOpens.get() shouldBe 9
        target.readBytes().contentEquals(updated) shouldBe true
        sentinel.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf("model.bin", "sentinel.txt")
    }

    @Test
    fun `a replaced cache file with a changed observable node fence is not overwritten`() {
        val cache = cache()
        val old = payload(38)
        val replacement = payload(39)
        val updated = payload(40)
        val target = File(cache, "model.bin").apply { writeBytes(old) }
        Files.setLastModifiedTime(target.toPath(), FileTime.fromMillis(1_600_000_000_000))
        val before = identity(target)
        val detached = temporary.resolve("detached-model.bin").toFile()
        val opens = AtomicInteger()
        var replacementObservation: Identity? = null

        val failure = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                if (opens.getAndIncrement() == 0) {
                    Files.move(target.toPath(), detached.toPath())
                    target.writeBytes(replacement)
                    Files.setLastModifiedTime(target.toPath(), before.modified)
                    separateCreationMetadataWhenKeysAreUnavailable(target, before)
                    replacementObservation = identity(target)
                }
                updated.inputStream()
            })
        }

        failure.message shouldBe "Model cache target changed"
        opens.get() shouldBe 1
        detached.readBytes().contentEquals(old) shouldBe true
        target.readBytes().contentEquals(replacement) shouldBe true
        identity(target) shouldBe replacementObservation
        names(cache) shouldBe setOf("model.bin")
    }

    @Test
    fun `a replaced directory with a changed observable node fence is rejected`() {
        val cache = cache()
        val old = payload(41)
        File(cache, "model.bin").writeBytes(old)
        val before = identity(cache)
        val detached = temporary.resolve("detached-cache").toFile()
        val updated = payload(42)
        val opens = AtomicInteger()

        val failure = shouldThrow<IOException> {
            SafModelCache.ensureLocal(cache, "model.bin", { updated.size.toLong() }, {
                if (opens.getAndIncrement() == 0) {
                    Files.move(cache.toPath(), detached.toPath())
                    Files.createDirectory(cache.toPath())
                    separateCreationMetadataWhenKeysAreUnavailable(cache, before)
                    File(cache, "unexpected.txt").writeText(SENTINEL)
                }
                updated.inputStream()
            })
        }

        failure.message shouldBe "Model cache directory changed"
        opens.get() shouldBe 1
        File(detached, "model.bin").readBytes().contentEquals(old) shouldBe true
        File(cache, "unexpected.txt").readText() shouldBe SENTINEL
        names(cache) shouldBe setOf("unexpected.txt")
    }

    @Test
    fun `ensureNcnnFamily rejects invalid names and directory targets before opening sources`() {
        val cache = cache()
        val outside = temporary.resolve("outside.bin").toFile().apply { writeText(SENTINEL) }
        val opens = AtomicInteger()
        val bytes = payload(43, 16)
        val validParam = source("ocr.ncnn.param", bytes, opens)
        val validBin = source("ocr.ncnn.bin", bytes, opens)

        for (badName in listOf("", ".", "..", "../outside.bin", "nested/model.param", "C:relative.param")) {
            shouldThrow<IllegalArgumentException> {
                SafModelCache.ensureNcnnFamily(cache, source(badName, bytes, opens), validBin)
            }
            shouldThrow<IllegalArgumentException> {
                SafModelCache.ensureNcnnFamily(cache, validParam, source(badName, bytes, opens))
            }
            shouldThrow<IllegalArgumentException> {
                SafModelCache.ensureNcnnFamily(cache, validParam, validBin, mixed = source(badName, bytes, opens))
            }
            shouldThrow<IllegalArgumentException> {
                SafModelCache.ensureNcnnFamily(cache, validParam, validBin, optionalMixedName = badName)
            }
        }
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureNcnnFamily(cache, validParam, source("OCR.NCNN.PARAM", bytes, opens))
        }
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureNcnnFamily(cache, validParam, validBin, mixed = source("ocr.ncnn.bin", bytes, opens))
        }
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureNcnnFamily(cache, validParam, validBin, optionalMixedName = "ocr.ncnn.param")
        }
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureNcnnFamily(
                cache,
                validParam,
                validBin,
                mixed = source("ocr_mixed.ncnn.param", bytes, opens),
                optionalMixedName = "other_mixed.ncnn.param",
            )
        }
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureNcnnFamily(cache, validParam, validBin, maximumBytes = 0L)
        }

        val optionalDir = File(cache, "ocr_mixed.ncnn.param").apply { mkdir() shouldBe true }
        val nested = File(optionalDir, "keep.txt").apply { writeText(SENTINEL) }
        shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(cache, validParam, validBin, optionalMixedName = "ocr_mixed.ncnn.param")
        }

        opens.get() shouldBe 0
        outside.readText() shouldBe SENTINEL
        optionalDir.isDirectory shouldBe true
        nested.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf("ocr_mixed.ncnn.param")
    }

    @Test
    fun `ensureNcnnFamily failure preserves previous family and retry skips unchanged members`() {
        val cache = cache()
        val sentinel = sentinel(cache)
        val baseName = "ocr_48px_ctc.ncnn.param"
        val binName = "ocr_48px_ctc.ncnn.bin"
        val mixedName = "ocr_48px_ctc_mixed.ncnn.param"
        val baseV1 = payload(50)
        val binV1 = payload(51, 512)
        val mixedV1 = payload(52)
        val baseV2 = payload(53)
        val binV2 = payload(54, 512)
        val mixedV2 = payload(55)

        val returned = SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseV1),
            bin = source(binName, binV1),
            mixed = source(mixedName, mixedV1),
            optionalMixedName = mixedName,
        )
        val baseFile = File(cache, baseName)
        val binFile = File(cache, binName)
        val mixedFile = File(cache, mixedName)
        returned shouldBe baseFile
        baseFile.readBytes().contentEquals(baseV1) shouldBe true
        binFile.readBytes().contentEquals(binV1) shouldBe true
        mixedFile.readBytes().contentEquals(mixedV1) shouldBe true

        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(baseFile, binFile, mixedFile).forEach { Files.setLastModifiedTime(it.toPath(), fixedTime) }
        val baseBefore = identity(baseFile)
        val binBefore = identity(binFile)
        val mixedBefore = identity(mixedFile)

        val hitBaseOpens = AtomicInteger()
        val hitBinOpens = AtomicInteger()
        val hitMixedOpens = AtomicInteger()
        val strictNoWriteIo = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream = error("Cache hit must not write")
            override fun publish(temporary: File, target: File) = error("Cache hit must not publish")
            override fun delete(target: File) = error("Cache hit must not delete")
        }
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseV1, hitBaseOpens),
            bin = source(binName, binV1, hitBinOpens),
            mixed = source(mixedName, mixedV1, hitMixedOpens),
            optionalMixedName = mixedName,
            fileIo = strictNoWriteIo,
        ) shouldBe baseFile
        hitBaseOpens.get() shouldBe 1
        hitBinOpens.get() shouldBe 1
        hitMixedOpens.get() shouldBe 1
        identity(baseFile) shouldBe baseBefore
        identity(binFile) shouldBe binBefore
        identity(mixedFile) shouldBe mixedBefore

        val copyFailure = IOException("neutral bin copy failure")
        val failingBinOpens = AtomicInteger()
        val caught = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(baseName, baseV2),
                bin = source(binName, binV2, failingBinOpens) {
                    if (failingBinOpens.get() == 1) binV2.inputStream() else failingInput(binV2, copyFailure)
                },
                mixed = source(mixedName, mixedV2),
                optionalMixedName = mixedName,
            )
        }
        assertSame(copyFailure, caught)
        baseFile.readBytes().contentEquals(baseV1) shouldBe true
        binFile.readBytes().contentEquals(binV1) shouldBe true
        mixedFile.readBytes().contentEquals(mixedV1) shouldBe true
        identity(baseFile) shouldBe baseBefore
        identity(binFile) shouldBe binBefore
        identity(mixedFile) shouldBe mixedBefore
        names(cache) shouldBe setOf(baseName, binName, mixedName, "sentinel.txt")

        val retryBinOpens = AtomicInteger()
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseV2),
            bin = source(binName, binV1, retryBinOpens),
            mixed = source(mixedName, mixedV2),
            optionalMixedName = mixedName,
        ) shouldBe baseFile
        retryBinOpens.get() shouldBe 1
        identity(binFile) shouldBe binBefore
        baseFile.readBytes().contentEquals(baseV2) shouldBe true
        binFile.readBytes().contentEquals(binV1) shouldBe true
        mixedFile.readBytes().contentEquals(mixedV2) shouldBe true
        sentinel.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf(baseName, binName, mixedName, "sentinel.txt")
    }

    @Test
    fun `ensureNcnnFamily removes only the exact optional mixed cache when source omits mixed`() {
        val cache = cache()
        val sentinel = sentinel(cache)
        val baseName = "ocr_48px_ctc.ncnn.param"
        val binName = "ocr_48px_ctc.ncnn.bin"
        val mixedName = "ocr_48px_ctc_mixed.ncnn.param"
        val otherMixedName = "other_ocr_mixed.ncnn.param"
        val baseBytes = payload(60)
        val binBytes = payload(61, 512)
        val mixedBytes = payload(62)
        val otherBytes = payload(63)

        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseBytes),
            bin = source(binName, binBytes),
            mixed = source(mixedName, mixedBytes),
            optionalMixedName = mixedName,
        )
        val baseFile = File(cache, baseName)
        val binFile = File(cache, binName)
        val mixedFile = File(cache, mixedName)
        val otherMixedFile = File(cache, otherMixedName).apply { writeBytes(otherBytes) }
        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(baseFile, binFile, mixedFile, otherMixedFile).forEach {
            Files.setLastModifiedTime(it.toPath(), fixedTime)
        }
        val baseBefore = identity(baseFile)
        val binBefore = identity(binFile)
        val mixedBefore = identity(mixedFile)
        val otherBefore = identity(otherMixedFile)

        val openFailure = IOException("neutral base open failure")
        val caught = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(baseName, baseBytes) { throw openFailure },
                bin = source(binName, binBytes),
                mixed = null,
                optionalMixedName = mixedName,
            )
        }
        assertSame(openFailure, caught)
        mixedFile.exists() shouldBe true
        identity(mixedFile) shouldBe mixedBefore

        val baseOpens = AtomicInteger()
        val binOpens = AtomicInteger()
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseBytes, baseOpens),
            bin = source(binName, binBytes, binOpens),
            mixed = null,
            optionalMixedName = mixedName,
        ) shouldBe baseFile

        baseOpens.get() shouldBe 1
        binOpens.get() shouldBe 1
        mixedFile.exists() shouldBe false
        identity(baseFile) shouldBe baseBefore
        identity(binFile) shouldBe binBefore
        identity(otherMixedFile) shouldBe otherBefore
        otherMixedFile.readBytes().contentEquals(otherBytes) shouldBe true
        sentinel.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf(baseName, binName, otherMixedName, "sentinel.txt")

        val noOpIo = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream = error("Steady state must not write")
            override fun publish(temporary: File, target: File) = error("Steady state must not publish")
            override fun delete(target: File) = error("Absent optional mixed must not delete")
        }
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseBytes),
            bin = source(binName, binBytes),
            mixed = null,
            optionalMixedName = mixedName,
            fileIo = noOpIo,
        ) shouldBe baseFile
    }

    @Test
    fun `ensureNcnnFamily hides bin during multi-file publication and avoids mixed pairs on failure`() {
        val cache = cache()
        val baseName = "ocr_48px_ctc.ncnn.param"
        val binName = "ocr_48px_ctc.ncnn.bin"
        val mixedName = "ocr_48px_ctc_mixed.ncnn.param"
        val baseV1 = payload(70)
        val binV1 = payload(71, 512)
        val mixedV1 = payload(72)
        val baseV2 = payload(73)
        val binV2 = payload(74, 512)
        val mixedV2 = payload(75)

        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseV1),
            bin = source(binName, binV1),
            mixed = source(mixedName, mixedV1),
        )
        val baseFile = File(cache, baseName)
        val binFile = File(cache, binName)
        val mixedFile = File(cache, mixedName)
        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(baseFile, binFile, mixedFile).forEach { Files.setLastModifiedTime(it.toPath(), fixedTime) }
        val baseBefore = identity(baseFile)
        val binBefore = identity(binFile)
        val mixedBefore = identity(mixedFile)

        val basePublishFailure = IOException("neutral base publish failure")
        var checkedBinHiddenDuringGraphPublish = false
        val failOnBaseIo = object : DelegatingIo() {
            override fun publish(temporary: File, target: File) {
                if (target.name == baseName) {
                    binFile.exists() shouldBe false
                    checkedBinHiddenDuringGraphPublish = true
                    throw basePublishFailure
                }
                super.publish(temporary, target)
            }
        }
        val caughtBase = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(baseName, baseV2),
                bin = source(binName, binV2),
                mixed = source(mixedName, mixedV2),
                fileIo = failOnBaseIo,
            )
        }
        assertSame(basePublishFailure, caughtBase)
        checkedBinHiddenDuringGraphPublish shouldBe true
        baseFile.readBytes().contentEquals(baseV1) shouldBe true
        binFile.readBytes().contentEquals(binV1) shouldBe true
        mixedFile.readBytes().contentEquals(mixedV1) shouldBe true
        identity(baseFile) shouldBe baseBefore
        identity(binFile) shouldBe binBefore
        identity(mixedFile) shouldBe mixedBefore
        names(cache) shouldBe setOf(baseName, binName, mixedName)

        val binPublishFailure = IOException("neutral bin publish failure")
        var checkedGraphsPublishedBeforeBin = false
        val failOnBinIo = object : DelegatingIo() {
            override fun publish(temporary: File, target: File) {
                if (target.name == binName) {
                    baseFile.readBytes().contentEquals(baseV2) shouldBe true
                    mixedFile.readBytes().contentEquals(mixedV2) shouldBe true
                    checkedGraphsPublishedBeforeBin = true
                    throw binPublishFailure
                }
                super.publish(temporary, target)
            }
        }
        val caughtBin = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(baseName, baseV2),
                bin = source(binName, binV2),
                mixed = source(mixedName, mixedV2),
                fileIo = failOnBinIo,
            )
        }
        assertSame(binPublishFailure, caughtBin)
        checkedGraphsPublishedBeforeBin shouldBe true
        binFile.exists() shouldBe false
        baseFile.readBytes().contentEquals(baseV2) shouldBe true
        mixedFile.readBytes().contentEquals(mixedV2) shouldBe true
        names(cache) shouldBe setOf(baseName, mixedName)

        Files.setLastModifiedTime(baseFile.toPath(), fixedTime)
        Files.setLastModifiedTime(mixedFile.toPath(), fixedTime)
        val baseV2Identity = identity(baseFile)
        val mixedV2Identity = identity(mixedFile)
        val retryBaseOpens = AtomicInteger()
        val retryMixedOpens = AtomicInteger()
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(baseName, baseV2, retryBaseOpens),
            bin = source(binName, binV2),
            mixed = source(mixedName, mixedV2, retryMixedOpens),
        ) shouldBe baseFile
        retryBaseOpens.get() shouldBe 1
        retryMixedOpens.get() shouldBe 1
        identity(baseFile) shouldBe baseV2Identity
        identity(mixedFile) shouldBe mixedV2Identity
        binFile.readBytes().contentEquals(binV2) shouldBe true
        names(cache) shouldBe setOf(baseName, binName, mixedName)
    }

    @Test
    fun `ensureNcnnFamily rejects a staged member altered while staging another member`() {
        val cache = cache()
        val baseName = "dbnet_detect.ncnn.param"
        val binName = "dbnet_detect.ncnn.bin"
        val baseV1 = payload(76)
        val binV1 = payload(77, 512)
        val baseV2 = payload(78)
        val binV2 = payload(79, 512)
        val baseFile = File(cache, baseName).apply { writeBytes(baseV1) }
        val binFile = File(cache, binName).apply { writeBytes(binV1) }
        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(baseFile, binFile).forEach { Files.setLastModifiedTime(it.toPath(), fixedTime) }
        val baseBefore = identity(baseFile)
        val binBefore = identity(binFile)

        var firstStaged: File? = null
        val tamperIo = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                val previous = firstStaged
                if (previous == null) {
                    firstStaged = file
                } else {
                    previous.appendBytes(byteArrayOf(1))
                }
                return super.openTemporary(file)
            }

            override fun publish(temporary: File, target: File) = error("Altered stage must not publish")
        }

        val failure = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(baseName, baseV2),
                bin = source(binName, binV2),
                fileIo = tamperIo,
            )
        }

        (failure is ModelSourceException) shouldBe false
        failure.message shouldBe "Model cache staging node changed"
        baseFile.readBytes().contentEquals(baseV1) shouldBe true
        binFile.readBytes().contentEquals(binV1) shouldBe true
        identity(baseFile) shouldBe baseBefore
        identity(binFile) shouldBe binBefore
        names(cache) shouldBe setOf(baseName, binName)
    }

    @Test
    fun `concurrent ensureNcnnFamily and ensureLocal keep ModelFileAccess snapshots consistent`() {
        val cache = cache()
        val baseName = "dbnet_detect.ncnn.param"
        val binName = "dbnet_detect.ncnn.bin"
        val baseV1 = payload(80, 16 * 1024)
        val binV1 = payload(81, 128 * 1024)
        val baseV2 = payload(82, 16 * 1024)
        val binV2 = payload(83, 128 * 1024)
        val baseFile = File(cache, baseName).apply { writeBytes(baseV1) }
        val binFile = File(cache, binName).apply { writeBytes(binV1) }

        val stagingCount = AtomicInteger()
        val checkedReaderUnblockedDuringStaging = AtomicBoolean(false)
        val probePool = Executors.newSingleThreadExecutor()
        val io = object : DelegatingIo() {
            override fun openTemporary(file: File): OutputStream {
                if (stagingCount.incrementAndGet() == 1) {
                    val snapshot = probePool.submit<Pair<ByteArray, ByteArray>> {
                        ModelFileAccess.withStableNames { baseFile.readBytes() to binFile.readBytes() }
                    }.get(5, TimeUnit.SECONDS)
                    snapshot.first.contentEquals(baseV1) shouldBe true
                    snapshot.second.contentEquals(binV1) shouldBe true
                    checkedReaderUnblockedDuringStaging.set(true)
                }
                return super.openTemporary(file)
            }
        }

        val gate = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(5)
        try {
            val reader = pool.submit {
                check(gate.await(5, TimeUnit.SECONDS))
                while (!done.get()) {
                    val consistent = ModelFileAccess.withStableNames {
                        if (!baseFile.exists() || !binFile.exists()) {
                            false
                        } else {
                            val paramBytes = baseFile.readBytes()
                            val binBytes = binFile.readBytes()
                            (paramBytes.contentEquals(baseV1) && binBytes.contentEquals(binV1)) ||
                                (paramBytes.contentEquals(baseV2) && binBytes.contentEquals(binV2))
                        }
                    }
                    consistent shouldBe true
                }
            }
            val writers = (0 until 4).map {
                pool.submit<File> {
                    check(gate.await(5, TimeUnit.SECONDS))
                    SafModelCache.ensureNcnnFamily(
                        directory = cache,
                        param = source(baseName, baseV2),
                        bin = source(binName, binV2),
                        fileIo = io,
                    )
                }
            }
            gate.countDown()
            writers.forEach { it.get(10, TimeUnit.SECONDS) shouldBe baseFile }
            done.set(true)
            reader.get(10, TimeUnit.SECONDS)

            val overlapGate = CountDownLatch(1)
            val overlapFamily = pool.submit<File> {
                check(overlapGate.await(5, TimeUnit.SECONDS))
                SafModelCache.ensureNcnnFamily(cache, source(baseName, baseV2), source(binName, binV2))
            }
            val overlapSingle = pool.submit<File> {
                check(overlapGate.await(5, TimeUnit.SECONDS))
                SafModelCache.ensureLocal(cache, binName, { binV2.size.toLong() }, { binV2.inputStream() })
            }
            overlapGate.countDown()
            overlapFamily.get(10, TimeUnit.SECONDS) shouldBe baseFile
            overlapSingle.get(10, TimeUnit.SECONDS) shouldBe binFile
        } finally {
            done.set(true)
            gate.countDown()
            pool.shutdownNow()
            probePool.shutdownNow()
            check(pool.awaitTermination(5, TimeUnit.SECONDS))
            check(probePool.awaitTermination(5, TimeUnit.SECONDS))
        }

        checkedReaderUnblockedDuringStaging.get() shouldBe true
        stagingCount.get() shouldBe 2
        baseFile.readBytes().contentEquals(baseV2) shouldBe true
        binFile.readBytes().contentEquals(binV2) shouldBe true
        names(cache) shouldBe setOf(baseName, binName)
    }

    @Test
    fun `cumulative total cache cap rejects overflow while preserving existing valid cache`() {
        val cache = cache()
        val detParam = "dbnet_detect.ncnn.param"
        val detBin = "dbnet_detect.ncnn.bin"
        val ocrParam = "ocr_48px_ctc.ncnn.param"
        val ocrBin = "ocr_48px_ctc.ncnn.bin"
        val detParamV1 = payload(90, 128)
        val detBinV1 = payload(91, 512)
        val detParamV2 = payload(92, 128)
        val detBinV2 = payload(93, 512)

        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(detParam, detParamV1),
            bin = source(detBin, detBinV1),
            maxTotalBytes = 1024L,
            minFreeSpaceBytes = 0L,
            availableBytes = { 10_000L },
        )
        val detParamFile = File(cache, detParam)
        val detBinFile = File(cache, detBin)
        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(detParamFile, detBinFile).forEach { Files.setLastModifiedTime(it.toPath(), fixedTime) }
        val detParamBefore = identity(detParamFile)
        val detBinBefore = identity(detBinFile)

        // Adding a second family that pushes total bytes from 640 to 1152 (> 1024) must fail cleanly.
        val overflow = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(ocrParam, payload(94, 128)),
                bin = source(ocrBin, payload(95, 384)),
                maxTotalBytes = 1024L,
                minFreeSpaceBytes = 0L,
                availableBytes = { 10_000L },
            )
        }
        (overflow is ModelSourceException) shouldBe false
        overflow.message shouldBe "Model cache exceeds its total byte bound"
        detParamFile.readBytes().contentEquals(detParamV1) shouldBe true
        detBinFile.readBytes().contentEquals(detBinV1) shouldBe true
        identity(detParamFile) shouldBe detParamBefore
        identity(detBinFile) shouldBe detBinBefore
        names(cache) shouldBe setOf(detParam, detBin)

        // Replacing the existing family with an oversized version (> 1024) must also preserve v1.
        val oversizedUpdate = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(detParam, payload(96, 128)),
                bin = source(detBin, payload(97, 960)),
                maxTotalBytes = 1024L,
                minFreeSpaceBytes = 0L,
                availableBytes = { 10_000L },
            )
        }
        (oversizedUpdate is ModelSourceException) shouldBe false
        oversizedUpdate.message shouldBe "Model cache exceeds its total byte bound"
        identity(detParamFile) shouldBe detParamBefore
        identity(detBinFile) shouldBe detBinBefore
        names(cache) shouldBe setOf(detParam, detBin)

        // Replacing the existing family within the steady-state cap succeeds when free space covers staging.
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(detParam, detParamV2),
            bin = source(detBin, detBinV2),
            maxTotalBytes = 1024L,
            minFreeSpaceBytes = 0L,
            availableBytes = { 10_000L },
        ) shouldBe detParamFile
        detParamFile.readBytes().contentEquals(detParamV2) shouldBe true
        detBinFile.readBytes().contentEquals(detBinV2) shouldBe true
        names(cache) shouldBe setOf(detParam, detBin)
    }

    @Test
    fun `insufficient free space for staging peak preserves existing cache and leaves no temp files`() {
        val cache = cache()
        val detParam = "dbnet_detect.ncnn.param"
        val detBin = "dbnet_detect.ncnn.bin"
        val detParamV1 = payload(100, 128)
        val detBinV1 = payload(101, 512)
        val detParamV2 = payload(102, 128)
        val detBinV2 = payload(103, 512)

        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(detParam, detParamV1),
            bin = source(detBin, detBinV1),
            maxTotalBytes = 2048L,
            minFreeSpaceBytes = 500L,
            availableBytes = { 2000L },
        )
        val detParamFile = File(cache, detParam)
        val detBinFile = File(cache, detBin)
        val fixedTime = FileTime.fromMillis(1_600_000_000_000)
        listOf(detParamFile, detBinFile).forEach { Files.setLastModifiedTime(it.toPath(), fixedTime) }
        val detParamBefore = identity(detParamFile)
        val detBinBefore = identity(detBinFile)

        // Updating needs 640 bytes of staging peak + 500 bytes reserve = 1140 bytes usable.
        val lowSpace = shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(detParam, detParamV2),
                bin = source(detBin, detBinV2),
                maxTotalBytes = 2048L,
                minFreeSpaceBytes = 500L,
                availableBytes = { 1139L },
            )
        }
        (lowSpace is ModelSourceException) shouldBe false
        lowSpace.message shouldBe "Insufficient storage space for model cache"
        detParamFile.readBytes().contentEquals(detParamV1) shouldBe true
        detBinFile.readBytes().contentEquals(detBinV1) shouldBe true
        identity(detParamFile) shouldBe detParamBefore
        identity(detBinFile) shouldBe detBinBefore
        names(cache) shouldBe setOf(detParam, detBin)

        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source(detParam, detParamV2),
            bin = source(detBin, detBinV2),
            maxTotalBytes = 2048L,
            minFreeSpaceBytes = 500L,
            availableBytes = { 1140L },
        ) shouldBe detParamFile
        detParamFile.readBytes().contentEquals(detParamV2) shouldBe true
        detBinFile.readBytes().contentEquals(detBinV2) shouldBe true
        names(cache) shouldBe setOf(detParam, detBin)
    }

    @Test
    fun `concurrent family updates atomically enforce total cap and staging peak reservation`() {
        val cache = cache()
        val detParam = "dbnet_detect.ncnn.param"
        val detBin = "dbnet_detect.ncnn.bin"
        val ocrParam = "ocr_48px_ctc.ncnn.param"
        val ocrBin = "ocr_48px_ctc.ncnn.bin"
        val detParamV1 = payload(110, 100)
        val detBinV1 = payload(111, 500)
        val detParamV2 = payload(112, 100)
        val detBinV2 = payload(113, 500)
        val ocrParamV1 = payload(114, 100)
        val ocrBinV1 = payload(115, 200)
        val ocrParamV2 = payload(116, 100)
        val ocrBinV2 = payload(117, 200)

        val pool = Executors.newFixedThreadPool(2)
        try {
            // Part 1: two concurrent new families exceeding maxTotalBytes (600 + 600 > 1024).
            val firstStagingEntered = CountDownLatch(1)
            val secondStarted = CountDownLatch(1)
            val releaseFirstStaging = CountDownLatch(1)
            val blockingDetIo = object : DelegatingIo() {
                private val paused = AtomicBoolean(false)
                override fun openTemporary(file: File): OutputStream {
                    if (paused.compareAndSet(false, true)) {
                        firstStagingEntered.countDown()
                        check(releaseFirstStaging.await(5, TimeUnit.SECONDS))
                    }
                    return super.openTemporary(file)
                }
            }
            val detFuture = pool.submit<Result<File>> {
                runCatching {
                    SafModelCache.ensureNcnnFamily(
                        directory = cache,
                        param = source(detParam, detParamV1),
                        bin = source(detBin, detBinV1),
                        fileIo = blockingDetIo,
                        maxTotalBytes = 1024L,
                        minFreeSpaceBytes = 0L,
                        availableBytes = { 10_000L },
                    )
                }
            }
            check(firstStagingEntered.await(5, TimeUnit.SECONDS))
            val ocrFuture = pool.submit<Result<File>> {
                secondStarted.countDown()
                runCatching {
                    SafModelCache.ensureNcnnFamily(
                        directory = cache,
                        param = source(ocrParam, payload(118, 100)),
                        bin = source(ocrBin, payload(119, 500)),
                        maxTotalBytes = 1024L,
                        minFreeSpaceBytes = 0L,
                        availableBytes = { 10_000L },
                    )
                }
            }
            check(secondStarted.await(5, TimeUnit.SECONDS))
            releaseFirstStaging.countDown()
            detFuture.get(10, TimeUnit.SECONDS).getOrThrow() shouldBe File(cache, detParam)
            val concurrentOverflow = ocrFuture.get(10, TimeUnit.SECONDS).exceptionOrNull()
            (concurrentOverflow is IOException) shouldBe true
            (concurrentOverflow is ModelSourceException) shouldBe false
            concurrentOverflow?.message shouldBe "Model cache exceeds its total byte bound"
            names(cache) shouldBe setOf(detParam, detBin)

            // Part 2: serialized concurrent family replacements never overlap staging peaks (600 <= 700, 300 <= 700).
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source(ocrParam, ocrParamV1),
                bin = source(ocrBin, ocrBinV1),
                maxTotalBytes = 1024L,
                minFreeSpaceBytes = 500L,
                availableBytes = { 2000L },
            )
            val ocrParamFile = File(cache, ocrParam)
            val ocrBinFile = File(cache, ocrBin)
            val replaceEntered = CountDownLatch(1)
            val secondReplaceStarted = CountDownLatch(1)
            val releaseReplace = CountDownLatch(1)
            val activeStagers = AtomicInteger()
            val maxConcurrentStagers = AtomicInteger()
            val trackingIo = object : DelegatingIo() {
                private val paused = AtomicBoolean(false)
                override fun openTemporary(file: File): OutputStream {
                    val current = activeStagers.incrementAndGet()
                    maxConcurrentStagers.accumulateAndGet(current) { a, b -> maxOf(a, b) }
                    if (paused.compareAndSet(false, true)) {
                        replaceEntered.countDown()
                        check(releaseReplace.await(5, TimeUnit.SECONDS))
                    }
                    val delegate = super.openTemporary(file)
                    return object : FilterOutputStream(delegate) {
                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                activeStagers.decrementAndGet()
                            }
                        }
                    }
                }
            }
            val replaceDetFuture = pool.submit<File> {
                SafModelCache.ensureNcnnFamily(
                    directory = cache,
                    param = source(detParam, detParamV2),
                    bin = source(detBin, detBinV2),
                    fileIo = trackingIo,
                    maxTotalBytes = 1024L,
                    minFreeSpaceBytes = 500L,
                    availableBytes = { 1200L },
                )
            }
            check(replaceEntered.await(5, TimeUnit.SECONDS))
            val replaceOcrFuture = pool.submit<File> {
                secondReplaceStarted.countDown()
                SafModelCache.ensureNcnnFamily(
                    directory = cache,
                    param = source(ocrParam, ocrParamV2),
                    bin = source(ocrBin, ocrBinV2),
                    fileIo = trackingIo,
                    maxTotalBytes = 1024L,
                    minFreeSpaceBytes = 500L,
                    availableBytes = { 1200L },
                )
            }
            check(secondReplaceStarted.await(5, TimeUnit.SECONDS))
            releaseReplace.countDown()
            replaceDetFuture.get(10, TimeUnit.SECONDS) shouldBe File(cache, detParam)
            replaceOcrFuture.get(10, TimeUnit.SECONDS) shouldBe ocrParamFile
            maxConcurrentStagers.get() shouldBe 1
            File(cache, detParam).readBytes().contentEquals(detParamV2) shouldBe true
            File(cache, detBin).readBytes().contentEquals(detBinV2) shouldBe true
            ocrParamFile.readBytes().contentEquals(ocrParamV2) shouldBe true
            ocrBinFile.readBytes().contentEquals(ocrBinV2) shouldBe true
            names(cache) shouldBe setOf(detParam, detBin, ocrParam, ocrBin)
        } finally {
            pool.shutdownNow()
            check(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `stale worker temps and unselected role orphans are pruned without harming active or unrelated files`() {
        val cache = cache()
        val sentinel = sentinel(cache)
        val staleTemp = File(cache, ".saf-model-cache-abandoned.tmp").apply { writeBytes(payload(120, 400)) }
        val oldParam = File(cache, "dbnet_v1.ncnn.param").apply { writeBytes(payload(121, 100)) }
        val oldBin = File(cache, "dbnet_v1.ncnn.bin").apply { writeBytes(payload(122, 400)) }
        val otherRole = File(cache, "ocr_48px_ctc.ncnn.param").apply { writeBytes(payload(123, 100)) }
        val roleMatcher: (String) -> Boolean = { it.startsWith("dbnet_") }

        // Target names colliding with the worker temp prefix are rejected before touching anything.
        shouldThrow<IllegalArgumentException> {
            SafModelCache.ensureLocal(cache, ".saf-model-cache-evil.tmp", { 16L }, { payload(124, 16).inputStream() })
        }

        // If replacement fails on free space, old valid role files must remain intact.
        shouldThrow<IOException> {
            SafModelCache.ensureNcnnFamily(
                directory = cache,
                param = source("dbnet_v2.ncnn.param", payload(125, 100)),
                bin = source("dbnet_v2.ncnn.bin", payload(126, 400)),
                maxTotalBytes = 1024L,
                minFreeSpaceBytes = 500L,
                availableBytes = { 600L },
                orphanMatcher = roleMatcher,
            )
        }
        oldParam.exists() shouldBe true
        oldBin.exists() shouldBe true
        otherRole.exists() shouldBe true
        sentinel.readText() shouldBe SENTINEL

        // Successful replacement cleans stale worker temps and old role orphans, keeping unrelated files.
        SafModelCache.ensureNcnnFamily(
            directory = cache,
            param = source("dbnet_v2.ncnn.param", payload(125, 100)),
            bin = source("dbnet_v2.ncnn.bin", payload(126, 400)),
            maxTotalBytes = 1024L,
            minFreeSpaceBytes = 0L,
            availableBytes = { 10_000L },
            orphanMatcher = roleMatcher,
        ) shouldBe File(cache, "dbnet_v2.ncnn.param")
        staleTemp.exists() shouldBe false
        oldParam.exists() shouldBe false
        oldBin.exists() shouldBe false
        otherRole.exists() shouldBe true
        sentinel.readText() shouldBe SENTINEL
        names(cache) shouldBe setOf(
            "dbnet_v2.ncnn.param",
            "dbnet_v2.ncnn.bin",
            "ocr_48px_ctc.ncnn.param",
            "sentinel.txt",
        )

        // Prune on a missing directory does not create it.
        val missing = temporary.resolve("never-created-saf-models").toFile()
        SafModelCache.prune(missing) { true } shouldBe 0
        missing.exists() shouldBe false
    }

    @Test
    fun `dedicated cache subdirectory is created lazily and symbolic link directory is rejected`() {
        val dedicated = temporary.resolve("saf-models").toFile()
        dedicated.exists() shouldBe false
        val bytes = payload(130, 64)

        val stored = SafModelCache.ensureLocal(
            directory = dedicated,
            name = "dbnet_detect.ncnn.param",
            sourceLength = { bytes.size.toLong() },
            openSource = { bytes.inputStream() },
            minFreeSpaceBytes = 0L,
            availableBytes = { 10_000L },
        )
        dedicated.isDirectory shouldBe true
        stored.parentFile shouldBe dedicated.canonicalFile
        stored.readBytes().contentEquals(bytes) shouldBe true

        val realTarget = Files.createDirectory(temporary.resolve("real-target")).toFile()
        val linkDir = temporary.resolve("linked-saf-models")
        val symlinkCreated = try {
            Files.createSymbolicLink(linkDir, realTarget.toPath())
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        }
        assumeTrue(symlinkCreated)

        val opens = AtomicInteger()
        val failure = shouldThrow<IOException> {
            SafModelCache.ensureLocal(
                directory = linkDir.toFile(),
                name = "model.bin",
                sourceLength = { bytes.size.toLong() },
                openSource = {
                    opens.incrementAndGet()
                    bytes.inputStream()
                },
                minFreeSpaceBytes = 0L,
                availableBytes = { 10_000L },
            )
        }
        failure.message shouldBe "Model cache directory must not be a symbolic link"
        opens.get() shouldBe 0
        names(realTarget) shouldBe emptySet()
    }

    private fun cache(): File = Files.createDirectory(temporary.resolve("cache")).toFile().canonicalFile
    private fun sentinel(cache: File): File = File(cache, "sentinel.txt").apply { writeText(SENTINEL) }
    private fun names(cache: File): Set<String> = checkNotNull(cache.list()).toSet()
    private fun payload(seed: Int, size: Int = 256): ByteArray = ByteArray(size) { ((it * 31 + seed) and 255).toByte() }

    private fun source(
        name: String,
        bytes: ByteArray,
        opens: AtomicInteger = AtomicInteger(),
        open: () -> InputStream = { bytes.inputStream() },
    ): SafModelCache.Source = SafModelCache.Source(
        name = name,
        sourceLength = { bytes.size.toLong() },
        openSource = {
            opens.incrementAndGet()
            open()
        },
    )

    private fun resolve(
        cache: File,
        bytes: ByteArray,
        fileIo: SafModelCache.FileIo = SafModelCache.SystemFileIo,
    ): File = SafModelCache.ensureLocal(
        cache,
        "model.bin",
        { bytes.size.toLong() },
        { bytes.inputStream() },
        fileIo = fileIo,
    )

    // A null key is reported honestly: equality then compares metadata, not native inode identity.
    private data class Identity(val key: Any?, val created: FileTime, val bytes: Long, val modified: FileTime)
    private fun identity(file: File): Identity {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return Identity(
            attributes.fileKey(),
            attributes.creationTime(),
            attributes.size(),
            attributes.lastModifiedTime(),
        )
    }

    private fun separateCreationMetadataWhenKeysAreUnavailable(file: File, previous: Identity) {
        if (previous.key != null) return // The actual filesystem key already distinguishes replacement nodes.
        // Windows file tunneling can preserve a replaced path's creation timestamp. Change and read
        // actual metadata explicitly; this tests metadata-change rejection, not universal inode identity.
        val view = checkNotNull(
            Files.getFileAttributeView(file.toPath(), BasicFileAttributeView::class.java, NOFOLLOW_LINKS),
        )
        view.setTimes(null, null, FileTime.fromMillis(previous.created.toMillis() + 60_000))
        val observed = identity(file)
        check(observed.key != previous.key || observed.created != previous.created)
    }

    private fun assertPreserved(cache: File, target: File, bytes: ByteArray, before: Identity) {
        target.readBytes().contentEquals(bytes) shouldBe true
        identity(target) shouldBe before
        names(cache) shouldBe setOf("model.bin")
    }

    private fun failingInput(bytes: ByteArray, failure: Throwable): InputStream = object : ByteArrayInputStream(bytes) {
        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (pos >= 7) throw failure
            return super.read(destination, offset, minOf(length, 7 - pos))
        }
    }

    private open class DelegatingIo : SafModelCache.FileIo {
        override fun openTemporary(file: File): OutputStream = SafModelCache.SystemFileIo.openTemporary(file)
        override fun publish(temporary: File, target: File) = SafModelCache.SystemFileIo.publish(temporary, target)
    }

    private companion object {
        const val SENTINEL = "neutral sibling contents"
    }
}
