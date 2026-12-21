package dev.stride.hud

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The bridge link, driven from a socket the way bridge/ftms-bridge drives it:
 * challenge, HMAC answer, values, events, and the liveness rule.
 */
class AppLinkTest {

    private val events = LinkedBlockingQueue<AppLink.Event>()
    private var secret = "test-secret"
    private val link = AppLink(0, { secret }, { events.add(it) })

    @After fun tearDown() = link.stop()

    private fun started(): Int {
        link.start()
        repeat(100) {
            if (link.boundPort() > 0) return link.boundPort()
            Thread.sleep(20)
        }
        error("never bound")
    }

    private class Bridge(port: Int) {
        val sock = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
        val r = BufferedReader(InputStreamReader(sock.getInputStream()))
        fun send(s: String) { sock.getOutputStream().write((s + "\n").toByteArray()); sock.getOutputStream().flush() }
        fun line(): String? = r.readLine()
        /** Next line that is not a heartbeat. */
        fun next(): String? { while (true) { val l = line() ?: return null; if (l != "HB") return l } }
    }

    private fun hello(b: Bridge, key: String = "test-secret", proto: Int = AppLink.PROTO) {
        val challenge = b.line()!!.split(' ')
        assertEquals("STRIDE", challenge[0])
        assertEquals("1", challenge[1])
        val nonce = AppLink.unhex(challenge[2])!!
        assertEquals(16, nonce.size)
        b.send("HELLO $proto 0.1 ${AppLink.hex(AppLink.mac(key, nonce))}")
    }

    private fun event(): AppLink.Event = events.poll(5, TimeUnit.SECONDS) ?: error("no event")

    @Test fun authenticatesAndSendsTheValuesItHas() {
        link.value(0x2ACC, byteArrayOf(0x0C, 0x10, 0, 0, 3, 0, 0, 0))
        link.value(0x2AD3, byteArrayOf(0, 1))
        val b = Bridge(started())
        hello(b)
        assertEquals("OK", b.next())
        assertEquals("VALUE 2ACC 0C10000003000000", b.next())
        assertEquals("VALUE 2AD3 0001", b.next())
        val up = event() as AppLink.Event.LinkUp
        assertEquals("0.1", up.firmware)
        assertTrue(link.up)
    }

    @Test fun refusesTheWrongSecret() {
        val b = Bridge(started())
        hello(b, key = "guess")
        assertEquals("DENY secret", b.next())
        assertEquals(null, b.next())
        assertEquals("secret", (event() as AppLink.Event.Refused).why)
        assertTrue(!link.up)
    }

    @Test fun refusesAnotherProtocolVersion() {
        val b = Bridge(started())
        hello(b, proto = 2)
        assertEquals("DENY version", b.next())
    }

    @Test fun refusesEverythingWithNoSecretSet() {
        secret = ""
        val b = Bridge(started())
        hello(b, key = "anything")
        assertEquals("DENY no", b.next())
    }

    @Test fun refusesASecondBridgeWhileOneIsUp() {
        val port = started()
        val first = Bridge(port); hello(first); assertEquals("OK", first.next())
        event()
        val second = Bridge(port); hello(second)
        assertEquals("DENY busy", second.next())
    }

    @Test fun ignoresEverythingBeforeHello() {
        val b = Bridge(started())
        b.line()                       // the challenge
        b.send("CP 07")
        b.send("BLE CONNECTED AA:BB")
        Thread.sleep(300)
        assertTrue(events.isEmpty())
    }

    @Test fun turnsLinesIntoEvents() {
        val b = Bridge(started())
        hello(b); assertEquals("OK", b.next())
        event()
        b.send("BLE CONNECTED 73:95:81:8A:CA:D2")
        b.send("BLE SUBSCRIBED 2ACD on")
        b.send("CP 029001")
        b.send("nonsense here")          // logged and ignored, not fatal
        b.send("BLE DISCONNECTED 13")
        b.send("BLE ADVERTISING")
        assertEquals(AppLink.Event.AppConnected("73:95:81:8A:CA:D2"), event())
        assertEquals(AppLink.Event.AppSubscribed(0x2ACD, true), event())
        val cp = event() as AppLink.Event.ControlPoint
        assertEquals("029001", AppLink.hex(cp.bytes))
        assertEquals(AppLink.Event.AppDisconnected("13"), event())
        assertEquals(AppLink.Event.Advertising, event())
    }

    @Test fun notifiesAndRemembersReadableValues() {
        val port = started()
        val b = Bridge(port); hello(b); assertEquals("OK", b.next())
        event()
        link.notify(0x2AD3, byteArrayOf(0, 0x0D))
        link.notify(0x2ADA, byteArrayOf(2, 2))
        assertEquals("NOTIFY 2AD3 000D", b.next())
        assertEquals("NOTIFY 2ADA 0202", b.next())
        b.sock.close()
        assertTrue(event() is AppLink.Event.LinkDown)
        // A bridge that reconnects is told the Training Status as it now is,
        // and not the Machine Status event, which was a one-off.
        val again = Bridge(port); hello(again); assertEquals("OK", again.next())
        assertEquals("VALUE 2AD3 000D", again.next())
    }

    @Test fun heartbeatsWhenQuietAndDropsASilentBridge() {
        val b = Bridge(started())
        hello(b); assertEquals("OK", b.next())
        event()
        // Say nothing. STRIDE sends HB about once a second, and after three
        // seconds of silence from the bridge it calls the link lost.
        val t0 = System.currentTimeMillis()
        assertEquals("HB", b.line())
        val down = event() as AppLink.Event.LinkDown
        assertTrue(down.why, down.why.startsWith("silent"))
        val took = System.currentTimeMillis() - t0
        assertTrue("took $took ms", took in 2500..4500)
        assertTrue(!link.up)
    }
}
