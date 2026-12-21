package dev.stride.hud

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * STRIDE's end of the link to an FTMS bridge: protocol/BRIDGE.md.
 *
 * A fitness app on a phone drives a treadmill over Bluetooth FTMS, as the
 * central, with the treadmill as the peripheral. The X22i console's radio
 * cannot advertise, so it cannot be that peripheral. A small board with
 * Bluetooth and Wi-Fi (bridge/ftms-bridge) plays it instead, and relays to
 * here over TCP. This class is the TCP half: it listens, authenticates the
 * bridge, keeps the link alive, and turns lines into [Event]s. What the
 * events *mean* for the belt is [AppMode]'s business, not this class's.
 *
 * Plain Java sockets and threads, no Android, so the unit tests can drive it
 * with a socket of their own.
 *
 * **Threads.** One accepts. Each connection has a reader, which also runs the
 * liveness clock, and a writer, so that [value] and [notify] never block the
 * caller (the poll loop) on a slow network: they only queue.
 */
class AppLink(
    private val port: Int,
    /** The shared secret, read at each authentication so a settings change
     *  applies to the next connection without a restart. Blank refuses all. */
    private val secret: () -> String,
    private val events: (Event) -> Unit,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    companion object {
        const val PROTO = 1
        const val DEFAULT_PORT = 5741
        /** Send HB after this long with nothing sent. */
        const val HB_MS = 1000L
        /** The link is dead after this long with nothing heard. */
        const val DEAD_MS = 3000L
        /** An unauthenticated connection is closed after this long. */
        const val HELLO_MS = 5000L
        private const val READ_SLICE_MS = 200
        private const val MAX_LINE = 512

        /** Uppercase hex, no separators: the protocol's spelling of bytes. */
        fun hex(b: ByteArray): String = buildString(b.size * 2) {
            for (x in b) append("%02X".format(x.toInt() and 0xFF))
        }

        /** Null if [s] is not an even run of hex digits. */
        fun unhex(s: String): ByteArray? {
            if (s.length % 2 != 0) return null
            val out = ByteArray(s.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(s[2 * i], 16)
                val lo = Character.digit(s[2 * i + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        fun mac(secret: String, nonce: ByteArray): ByteArray {
            val m = Mac.getInstance("HmacSHA256")
            m.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return m.doFinal(nonce)
        }

        /** Characteristics the app can read, whose last value is resent to a
         *  bridge that reconnects. */
        val READABLE = setOf(0x2ACC, 0x2AD3, 0x2AD4, 0x2AD5)
    }

    sealed class Event {
        /** A bridge authenticated. Its Bluetooth state follows at once. */
        data class LinkUp(val firmware: String, val from: String) : Event()
        /** The authenticated bridge went away. */
        data class LinkDown(val why: String) : Event()
        /** A connection was refused: wrong secret, wrong protocol, busy. */
        data class Refused(val why: String, val from: String) : Event()
        object Advertising : Event()
        data class AppConnected(val addr: String) : Event()
        data class AppSubscribed(val uuid: Int, val on: Boolean) : Event()
        data class AppDisconnected(val reason: String) : Event()
        class ControlPoint(val bytes: ByteArray) : Event() {
            override fun toString() = "ControlPoint(${hex(bytes)})"
        }
    }

    private val random = SecureRandom()
    private val values = LinkedHashMap<Int, ByteArray>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var current: Conn? = null
    @Volatile private var running = false

    /** True while an authenticated bridge is connected. */
    val up: Boolean get() = current?.authed == true

    fun start() {
        if (running) return
        running = true
        Thread({ acceptLoop() }, "applink-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        current?.close("STRIDE stopped listening")
    }

    /** The port actually bound: [port], or the one the OS chose for port 0. */
    fun boundPort(): Int = server?.localPort ?: -1

    /** Set what the app gets when it reads [uuid]. Remembered, and sent again
     *  to a bridge that reconnects. */
    fun value(uuid: Int, bytes: ByteArray) {
        synchronized(values) { values[uuid] = bytes.copyOf() }
        current?.takeIf { it.authed }?.send("VALUE ${"%04X".format(uuid)} ${hex(bytes)}")
    }

    /** Send a notification (an indication, for the Control Point) to the app.
     *  Dropped if no bridge is up: the bridge has its own idea of what to tell
     *  the app then. */
    fun notify(uuid: Int, bytes: ByteArray) {
        if (uuid in READABLE) synchronized(values) { values[uuid] = bytes.copyOf() }
        current?.takeIf { it.authed }?.send("NOTIFY ${"%04X".format(uuid)} ${hex(bytes)}")
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                server = ss
                log("applink: listening on port ${ss.localPort}")
                while (running) {
                    val s = ss.accept()
                    val c = Conn(s)
                    Thread({ c.run() }, "applink-conn").apply { isDaemon = true; start() }
                }
            } catch (e: Exception) {
                if (!running) break
                log("applink: listener failed (${e.message}), retrying in 2 s")
                try { server?.close() } catch (_: Exception) {}
                try { Thread.sleep(2000) } catch (_: InterruptedException) {}
            }
        }
        log("applink: stopped")
    }

    private inner class Conn(private val sock: Socket) {
        val from: String = sock.inetAddress?.hostAddress ?: "?"
        @Volatile var authed = false
        @Volatile private var closed = false
        private val out: OutputStream = sock.getOutputStream()
        private val queue = LinkedBlockingQueue<String>()
        @Volatile private var lastTx = now()
        private var lastRx = now()
        private val opened = now()

        fun send(line: String) {
            if (!closed) queue.offer(line)
        }

        fun close(why: String) {
            if (closed) return
            closed = true
            try { sock.close() } catch (_: Exception) {}
            if (authed) {
                authed = false
                if (current === this) current = null
                log("applink: bridge at $from lost ($why)")
                events(Event.LinkDown(why))
            } else {
                log("applink: connection from $from closed ($why)")
            }
        }

        private fun writer() {
            try {
                while (!closed) {
                    val line = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    lastTx = now()
                }
            } catch (e: Exception) {
                close("write failed: ${e.message}")
            }
        }

        fun run() {
            try {
                sock.tcpNoDelay = true
                sock.soTimeout = READ_SLICE_MS
            } catch (_: Exception) {}
            Thread({ writer() }, "applink-write").apply { isDaemon = true; start() }

            val nonce = ByteArray(16).also { random.nextBytes(it) }
            send("STRIDE $PROTO ${hex(nonce)}")
            val input = sock.getInputStream()
            val line = ByteArrayOutputStream()
            val buf = ByteArray(256)
            try {
                while (!closed && running) {
                    val n = try { input.read(buf) } catch (_: SocketTimeoutException) { 0 }
                    if (n < 0) { close("closed by the bridge"); break }
                    if (n > 0) {
                        lastRx = now()
                        for (i in 0 until n) {
                            val b = buf[i]
                            if (b == '\n'.code.toByte()) {
                                handle(line.toString(Charsets.UTF_8.name()).trimEnd('\r'), nonce)
                                line.reset()
                            } else if (line.size() < MAX_LINE) {
                                line.write(b.toInt())
                            }
                        }
                    }
                    val t = now()
                    if (!authed) {
                        if (t - opened > HELLO_MS) { close("no HELLO within ${HELLO_MS / 1000} s"); break }
                        continue
                    }
                    if (t - lastRx > DEAD_MS) { close("silent for ${DEAD_MS / 1000} s"); break }
                    if (t - lastTx >= HB_MS && queue.isEmpty()) { lastTx = t; send("HB") }
                }
            } catch (e: Exception) {
                close("read failed: ${e.message}")
            }
            if (!running) close("STRIDE stopped listening")
        }

        private fun handle(line: String, nonce: ByteArray) {
            if (line.isEmpty()) return
            val f = line.split(' ')
            if (!authed) {
                if (f[0] != "HELLO" || f.size < 4) return   // nothing counts before HELLO
                val proto = f[1].toIntOrNull()
                val firmware = f[2]
                val theirs = unhex(f[3])
                val key = secret()
                val why = when {
                    proto != PROTO -> "version"
                    key.isBlank() -> "no secret set on STRIDE"
                    theirs == null || !MessageDigest.isEqual(theirs, mac(key, nonce)) -> "secret"
                    current?.authed == true && current !== this -> "busy"
                    else -> null
                }
                if (why != null) {
                    log("applink: refused bridge at $from ($why)")
                    events(Event.Refused(why, from))
                    send("DENY ${why.substringBefore(' ')}")
                    // Let the writer flush the DENY before the socket goes.
                    Thread.sleep(200)
                    close("refused: $why")
                    return
                }
                authed = true
                current = this
                send("OK")
                synchronized(values) {
                    for ((u, v) in values) send("VALUE ${"%04X".format(u)} ${hex(v)}")
                }
                log("applink: bridge $firmware at $from authenticated")
                events(Event.LinkUp(firmware, from))
                return
            }
            when (f[0]) {
                "HB" -> {}
                "CP" -> {
                    val b = f.getOrNull(1)?.let { unhex(it) }
                    if (b == null || b.isEmpty()) log("applink: bad CP line: $line")
                    else events(Event.ControlPoint(b))
                }
                "BLE" -> when (f.getOrNull(1)) {
                    "ADVERTISING" -> events(Event.Advertising)
                    "CONNECTED" -> events(Event.AppConnected(f.getOrElse(2) { "?" }))
                    "DISCONNECTED" -> events(Event.AppDisconnected(f.getOrElse(2) { "?" }))
                    "SUBSCRIBED" -> {
                        val u = f.getOrNull(2)?.toIntOrNull(16)
                        val on = f.getOrNull(3) == "on"
                        if (u == null) log("applink: bad line: $line")
                        else events(Event.AppSubscribed(u, on))
                    }
                    else -> log("applink: unknown BLE line: $line")
                }
                else -> log("applink: unknown line: $line")
            }
        }
    }
}
