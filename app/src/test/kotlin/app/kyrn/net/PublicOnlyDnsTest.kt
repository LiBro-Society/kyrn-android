package app.kyrn.net

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicOnlyDnsTest {
    private fun literal(text: String): InetAddress = InetAddress.getByName(text)

    private fun raw(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun mapped(a: Int, b: Int, c: Int, d: Int): ByteArray =
        raw(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, a, b, c, d)

    private fun compatible(a: Int, b: Int, c: Int, d: Int): ByteArray =
        raw(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, a, b, c, d)

    private class CountingDns(private val block: (String) -> List<InetAddress>) : Dns {
        var calls = 0

        override fun lookup(hostname: String): List<InetAddress> {
            calls++
            return block(hostname)
        }
    }

    @Test
    fun localIpv4Rejected() {
        val addresses = listOf(
            "127.0.0.1", "127.255.255.254", "10.0.0.1", "10.255.255.255",
            "172.16.0.1", "172.31.255.255", "192.168.0.1", "192.168.255.255",
            "169.254.1.1", "100.64.0.1", "100.127.255.255", "224.0.0.1",
            "239.255.255.255", "0.0.0.0", "0.1.2.3", "255.255.255.255"
        )
        for (text in addresses) {
            assertFalse(text, PublicOnlyDns.isPublic(literal(text)))
        }
    }

    @Test
    fun localIpv6Rejected() {
        val addresses = listOf(
            "::", "::1", "fc00::1", "fd12:3456::1", "fe80::1",
            "febf::1", "fec0::1", "ff02::1", "ff05::2"
        )
        for (text in addresses) {
            assertFalse(text, PublicOnlyDns.isPublic(literal(text)))
        }
    }

    @Test
    fun localMappedAndNat64Rejected() {
        assertFalse(PublicOnlyDns.isPublic(mapped(127, 0, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(mapped(10, 0, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(mapped(192, 168, 1, 1)))
        assertFalse(PublicOnlyDns.isPublic(mapped(169, 254, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(mapped(100, 64, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(compatible(127, 0, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(compatible(10, 0, 0, 1)))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b::7f00:1")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b::a00:1")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b::c0a8:101")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b:1::c0a8:101")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b::0.0.0.0")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b::255.255.255.255")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b:1:c0a8:101::")))
        assertFalse(PublicOnlyDns.isPublic(literal("64:ff9b:1:808:8:800::")))
    }

    @Test
    fun publicIpv4Accepted() {
        val addresses = listOf(
            "1.1.1.1", "8.8.8.8", "104.16.0.1", "151.101.1.140",
            "172.15.255.255", "172.32.0.1", "192.167.1.1", "192.169.1.1",
            "100.63.255.255", "100.128.0.1", "169.253.1.1", "223.255.255.255"
        )
        for (text in addresses) {
            assertTrue(text, PublicOnlyDns.isPublic(literal(text)))
        }
    }

    @Test
    fun ianaSpecialUseIpv4AndIpv6Rejected() {
        val rejected = listOf(
            "192.0.0.1", "192.0.2.1", "192.88.99.1",
            "198.18.0.1", "198.19.255.254", "198.51.100.1", "203.0.113.1",
            "240.0.0.1", "254.255.255.254", "255.255.255.255",
            "100::1", "2001::1", "2001:2::1", "2001:db8::1",
            "2002:7f00:1::1", "2002:0a00:1::1", "::ffff:0:127.0.0.1", "::ffff:0:8.8.8.8"
        )
        for (text in rejected) {
            assertFalse(text, PublicOnlyDns.isPublic(literal(text)))
        }
    }

    @Test
    fun publicIpv6Accepted() {
        val addresses = listOf("2606:4700::6810:1", "2a04:4e42::1", "2001:4860:4860::8888")
        for (text in addresses) {
            assertTrue(text, PublicOnlyDns.isPublic(literal(text)))
        }
    }

    @Test
    fun publicMappedAndNat64Accepted() {
        assertTrue(PublicOnlyDns.isPublic(mapped(8, 8, 8, 8)))
        assertTrue(PublicOnlyDns.isPublic(literal("64:ff9b::808:808")))
        assertTrue(PublicOnlyDns.isPublic(literal("64:ff9b:1::808:808")))
    }

    @Test
    fun unresolvedSocketEndpointFailsClosed() {
        val unresolved = java.net.InetSocketAddress.createUnresolved("example.com", 443)
        assertFalse(PublicOnlySocket.allows(unresolved, null))
    }

    @Test
    fun wrongLengthRejected() {
        assertFalse(PublicOnlyDns.isPublic(ByteArray(0)))
        assertFalse(PublicOnlyDns.isPublic(ByteArray(5)))
        assertFalse(PublicOnlyDns.isPublic(ByteArray(15)))
    }

    @Test
    fun allPublicReturnsSameList() {
        val answer = listOf(
            literal("104.16.0.1"),
            literal("151.101.1.140"),
            literal("2606:4700::6810:1"),
            literal("2a04:4e42::1")
        )
        val dns = PublicOnlyDns(CountingDns { answer })
        val result = dns.lookup("cdn.example.test")
        assertSame(answer, result)
        assertEquals(answer, result)
    }

    @Test
    fun mixedKeepsPublicOnly() {
        val dns = PublicOnlyDns(CountingDns {
            listOf(
                literal("10.0.0.1"),
                literal("1.1.1.1"),
                literal("::1"),
                literal("2606:4700::1")
            )
        })
        val result = dns.lookup("mixed.example.test")
        assertEquals(listOf(literal("1.1.1.1"), literal("2606:4700::1")), result)
    }

    @Test
    fun allLocalThrowsUnknownHost() {
        val dns = PublicOnlyDns(CountingDns { listOf(literal("127.0.0.1"), literal("::1")) })
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("local.example.test")
        }
    }

    @Test
    fun delegateCalledOnce() {
        val delegate = CountingDns { listOf(literal("1.1.1.1")) }
        val dns = PublicOnlyDns(delegate)
        dns.lookup("one.example.test")
        assertEquals(1, delegate.calls)
        dns.lookup("two.example.test")
        assertEquals(2, delegate.calls)
    }

    @Test
    fun delegateExceptionPropagates() {
        val thrown = UnknownHostException("delegate failed")
        val dns = PublicOnlyDns(CountingDns { throw thrown })
        val caught = assertThrows(UnknownHostException::class.java) {
            dns.lookup("failing.example.test")
        }
        assertSame(thrown, caught)
    }

    @Test
    fun socketRefusesLocalAddress() {
        val socket = PublicOnlySocketFactory().createSocket()
        assertThrows(java.net.SocketException::class.java) {
            socket.connect(java.net.InetSocketAddress(literal("127.0.0.1"), 9), 100)
        }
        assertTrue(socket.isClosed)
    }

    @Test
    fun socketFactoryRefusesLocalLiterals() {
        for (text in listOf("::1", "10.0.0.1", "192.168.1.1", "fe80::1")) {
            assertThrows(text, java.net.SocketException::class.java) {
                PublicOnlySocketFactory().createSocket(literal(text), 9)
            }
        }
    }

    @Test
    fun isPublicRawPerformance() {
        val random = java.util.Random(42)
        val inputs = Array(100_000) {
            if (random.nextBoolean()) {
                ByteArray(4).also { random.nextBytes(it) }
            } else {
                ByteArray(16).also { random.nextBytes(it) }
            }
        }
        var publicCount = 0
        val start = System.nanoTime()
        for (i in 0 until 100_000) {
            if (PublicOnlyDns.isPublic(inputs[i])) publicCount++
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("100000 checks took $elapsedMs ms (public: $publicCount)", elapsedMs < 1000)
    }
}
