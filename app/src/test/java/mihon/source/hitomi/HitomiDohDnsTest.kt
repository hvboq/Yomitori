package mihon.source.hitomi

import io.kotest.matchers.shouldBe
import okhttp3.Dns
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

class HitomiDohDnsTest {
    @Test
    fun `resolver addresses reject private local reserved and IPv6 ULA targets`() {
        listOf(
            "0.0.0.0", "127.0.0.1", "10.0.0.1", "100.100.100.100", "169.254.1.1", "172.16.0.1",
            "192.168.1.1", "192.0.2.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
            "255.255.255.255", "::1", "fc00::1", "fd00::1", "fe80::1", "ff02::1", "2001:db8::1",
        ).forEach { HitomiDohDns.isPublicAddress(InetAddress.getByName(it)) shouldBe false }
        listOf("1.1.1.1", "8.8.8.8", "2606:4700:4700::1111")
            .forEach { HitomiDohDns.isPublicAddress(InetAddress.getByName(it)) shouldBe true }
    }

    @Test
    fun `DNS response bound covers declared and streaming bodies and exact limit`() {
        fun response(size: Int, declared: Boolean): Response {
            val buffer = Buffer().write(ByteArray(size))
            return Response.Builder().request(Request.Builder().url("https://cloudflare-dns.com/dns-query").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength() = if (declared) size.toLong() else -1L
                    override fun source(): BufferedSource = buffer
                }).build()
        }
        for (declared in listOf(true, false)) {
            HitomiDohDns.boundedResponse(response(65536, declared)).use { it.body.bytes().size shouldBe 65536 }
            assertThrows<IOException> { HitomiDohDns.boundedResponse(response(65537, declared)) }
        }
    }

    @Test
    fun `scope matches label boundaries and rejects malformed or similar domains`() {
        listOf("hitomi.la", "HITOMI.LA", "ltn.gold-usergeneratedcontent.net", "a1.gold-usergeneratedcontent.net")
            .forEach { HitomiDohDns.allows(it) shouldBe true }
        listOf(
            "hitomi.la.attacker.test", "evilhitomi.la", "gold-usergeneratedcontent.net.attacker.test",
            "127.0.0.1", "localhost", "private.tail123.ts.net", ".hitomi.la", "x..hitomi.la", "hitomi.la.",
        ).forEach { HitomiDohDns.allows(it) shouldBe false }
    }

    @Test
    fun `target hosts use public resolver while private hosts only use original DNS`() {
        val publicCalls = mutableListOf<String>()
        val privateCalls = mutableListOf<String>()
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val scoped = HitomiDohDns.scopedResolver(
            Dns {
                publicCalls.add(it)
                listOf(address)
            },
            Dns {
                privateCalls.add(it)
                listOf(address)
            },
        )
        scoped.lookup("a1.gold-usergeneratedcontent.net") shouldBe listOf(address)
        scoped.lookup("private.tail123.ts.net") shouldBe listOf(address)
        publicCalls shouldBe listOf("a1.gold-usergeneratedcontent.net")
        privateCalls shouldBe listOf("private.tail123.ts.net")
    }

    @Test
    fun `DoH failure is surfaced without falling back to a blocked system resolver`() {
        var systemCalls = 0
        val scoped = HitomiDohDns.scopedResolver(
            Dns { throw UnknownHostException("fixture failure") },
            Dns {
                systemCalls++
                emptyList()
            },
        )
        assertThrows<UnknownHostException> { scoped.lookup("hitomi.la") }
        systemCalls shouldBe 0
    }

    @Test
    fun `successful resolver is reused and failed preference falls back once`() {
        val addresses = listOf(
            InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)),
            InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
        )
        val calls = mutableListOf<Int>()
        var firstAvailable = false
        var secondAvailable = true
        val pool = HitomiDohResolverPool(
            listOf(
                Dns {
                    calls += 0
                    if (!firstAvailable) throw UnknownHostException("fixture")
                    addresses
                },
                Dns {
                    calls += 1
                    if (!secondAvailable) throw UnknownHostException("fixture")
                    addresses
                },
            ),
        )
        check(pool.lookup("hitomi.la") === addresses)
        calls shouldBe listOf(0, 1)
        check(pool.lookup("hitomi.la") === addresses)
        calls shouldBe listOf(0, 1, 1)
        firstAvailable = true
        secondAvailable = false
        check(pool.lookup("hitomi.la") === addresses)
        calls shouldBe listOf(0, 1, 1, 1, 0)
        check(pool.lookup("hitomi.la") === addresses)
        calls shouldBe listOf(0, 1, 1, 1, 0, 0)
    }

    @Test
    fun `empty private and mixed responses never replace the last successful preference`() {
        val publicAddress = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        val privateAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val accepted = listOf(publicAddress)
        for (invalid in listOf(emptyList(), listOf(privateAddress), listOf(publicAddress, privateAddress))) {
            val calls = mutableListOf<Int>()
            var firstAnswer: List<InetAddress>? = null
            var secondAnswer = accepted
            val pool = HitomiDohResolverPool(
                listOf(
                    Dns {
                        calls += 0
                        firstAnswer ?: throw UnknownHostException("fixture")
                    },
                    Dns {
                        calls += 1
                        secondAnswer
                    },
                ),
            )
            check(pool.lookup("hitomi.la") === accepted)
            firstAnswer = emptyList()
            secondAnswer = invalid
            assertThrows<UnknownHostException> { pool.lookup("hitomi.la") }
            firstAnswer = accepted
            secondAnswer = accepted
            check(pool.lookup("hitomi.la") === accepted)
            calls shouldBe listOf(0, 1, 1, 0, 1)
        }
    }

    @Test
    fun `only UnknownHostException permits trying the other resolver`() {
        val address = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        for (failure in listOf(
            IOException("fixture"),
            IllegalStateException("fixture"),
            AssertionError("fixture"),
            CancellationException("fixture"),
            InterruptedException("fixture"),
        )) {
            val calls = mutableListOf<Int>()
            val pool = HitomiDohResolverPool(
                listOf(
                    Dns {
                        calls += 0
                        throw failure
                    },
                    Dns {
                        calls += 1
                        listOf(address)
                    },
                ),
            )
            check(assertThrows<Throwable> { pool.lookup("hitomi.la") } === failure)
            calls shouldBe listOf(0)
        }
    }

    @Test
    fun `resolver pool refuses outside scope before calling either delegate`() {
        var calls = 0
        val resolver = Dns {
            calls++
            listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
        }
        val pool = HitomiDohResolverPool(listOf(resolver, resolver))
        for (host in listOf("private.tail123.ts.net", "hitomi.la.attacker.test", "localhost")) {
            assertThrows<UnknownHostException> { pool.lookup(host) }
        }
        calls shouldBe 0
    }

    @Test
    fun `resolver pool fixes exactly two delegates at construction`() {
        val addresses = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
        val resolver = Dns { addresses }
        for (size in listOf(0, 1, 3)) {
            assertThrows<IllegalArgumentException> { HitomiDohResolverPool(List(size) { resolver }) }
        }
        val delegates = mutableListOf(resolver, resolver)
        val pool = HitomiDohResolverPool(delegates)
        delegates.clear()
        check(pool.lookup("hitomi.la") === addresses)
    }

    @Test
    fun `in flight lookup retains its snapshot when nested success changes preference`() {
        val addresses = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
        val outerHost = "a1.gold-usergeneratedcontent.net"
        val nestedHost = "ltn.gold-usergeneratedcontent.net"
        val calls = mutableListOf<Pair<Int, String>>()
        var nestedStarted = false
        lateinit var pool: HitomiDohResolverPool
        pool = HitomiDohResolverPool(
            listOf(
                Dns { host ->
                    calls += 0 to host
                    if (host == outerHost && !nestedStarted) {
                        nestedStarted = true
                        // Simulate another lookup completing before this call falls back.
                        check(pool.lookup(nestedHost) === addresses)
                    }
                    throw UnknownHostException("fixture")
                },
                Dns { host ->
                    calls += 1 to host
                    addresses
                },
            ),
        )
        check(pool.lookup(outerHost) === addresses)
        calls shouldBe listOf(0 to outerHost, 0 to nestedHost, 1 to nestedHost, 1 to outerHost)
        check(pool.lookup(outerHost) === addresses)
        calls.last() shouldBe (1 to outerHost)
    }
}
