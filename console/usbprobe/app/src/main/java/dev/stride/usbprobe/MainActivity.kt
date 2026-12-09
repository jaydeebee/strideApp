package dev.stride.usbprobe

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * STRIDE USB probe.
 *
 * Answers four questions about the treadmill control board:
 *   1. Can a normal app claim it via UsbManager?
 *   2. Which FitPro device address answers (STRIDE expects TREADMILL, 0x04)?
 *   3. Does it stream input reports unprompted?
 *   4. What do those reports look like, and which bytes move?
 *
 * By default the only thing it ever writes is the two fixed DeviceInfo (129)
 * queries in [IDENTITY_QUERIES], and [isSafeQuery] refuses anything else.
 * DeviceInfo asks the board who it is; it sets no field.
 *
 * One opt-in experiment, and only when launched with
 * `--es experiment results-idle`: [MODE_STEPS] reads WorkoutMode, writes
 * Results (4), then Idle (1), to device 5, reading the mode back after each.
 * That is for a paused X22i, which refuses Pause -> Idle directly. Those three
 * frames are literals too, and [isSafeModeFrame] passes nothing else.
 * WorkoutMode is the only field written. No speed or incline write exists here.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "StrideProbe"
        const val ACTION_USB_PERMISSION = "dev.stride.usbprobe.USB_PERMISSION"

        // ICON Fitness "ICON Generic HID"
        const val VID = 0x213c
        const val PID = 0x0002

        const val MAX_LINES = 14

        /** FitPro command DeviceInfo. The only command this probe sends. */
        const val CMD_DEVICE_INFO = 0x81

        /**
         * DeviceInfo, addressed to MAIN (2) and then TREADMILL (4):
         * `[device][length=4][cmd=0x81][checksum]`. Spelled out byte by byte
         * rather than built, so no code path can assemble a different frame.
         */
        val IDENTITY_QUERIES: List<Pair<String, ByteArray>> = listOf(
            "MAIN (0x02)" to byteArrayOf(0x02, 0x04, 0x81.toByte(), 0x87.toByte()),
            "TREADMILL (0x04)" to byteArrayOf(0x04, 0x04, 0x81.toByte(), 0x89.toByte()),
        )

        /** Truncated sum of every byte before the checksum. */
        fun checksum(frame: ByteArray, length: Int): Int {
            var sum = 0
            for (i in 0 until length - 1) sum += frame[i].toInt() and 0xFF
            return sum and 0xFF
        }

        /**
         * Last line of defence before anything goes out on the wire: exactly a
         * 4-byte DeviceInfo frame with a correct checksum, nothing else. In
         * particular `02 04 09 0F` (Update, a board reset) cannot pass.
         */
        fun isSafeQuery(f: ByteArray): Boolean =
            f.size == 4 &&
            (f[1].toInt() and 0xFF) == 4 &&
            (f[2].toInt() and 0xFF) == CMD_DEVICE_INFO &&
            (f[3].toInt() and 0xFF) == checksum(f, 4)

        const val EXPERIMENT_RESULTS_IDLE = "results-idle"

        /**
         * ReadWriteData (2) to device 5, WorkoutMode (field 12) only.
         * `02 00 10` is a 2-byte field mask with bit 12 set; a write section
         * is followed by its 1-byte value, then the same mask as the read
         * section. Checksums cross-checked against FitPro.readWrite's layout.
         */
        val MODE_STEPS: List<Pair<String, ByteArray>> = listOf(
            "read mode" to bytes(0x05, 0x08, 0x02, 0x00, 0x02, 0x00, 0x10, 0x21),
            "write RESULTS (4)" to bytes(0x05, 0x0B, 0x02, 0x02, 0x00, 0x10, 0x04, 0x02, 0x00, 0x10, 0x3A),
            "write IDLE (1)" to bytes(0x05, 0x0B, 0x02, 0x02, 0x00, 0x10, 0x01, 0x02, 0x00, 0x10, 0x37),
            "read mode" to bytes(0x05, 0x08, 0x02, 0x00, 0x02, 0x00, 0x10, 0x21),
        )

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

        /** Exactly one of [MODE_STEPS], with a correct checksum. Nothing else. */
        fun isSafeModeFrame(f: ByteArray): Boolean =
            MODE_STEPS.any { it.second.contentEquals(f) } &&
            (f[f.size - 1].toInt() and 0xFF) == checksum(f, f.size)

        fun modeName(v: Int) = when (v) {
            1 -> "idle"; 2 -> "running"; 3 -> "pause"; 4 -> "results"
            8 -> "safetyKeyOut"; 12 -> "sleep"; else -> "mode$v"
        }
    }

    private var experiment: String? = null

    private lateinit var headerView: TextView
    private lateinit var maskView: TextView
    private lateinit var logView: TextView

    @Volatile private var running = false
    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null

    /** Per-offset record of every distinct value seen — the decoding aid. */
    private val seenValues = HashMap<Int, MutableSet<Int>>()
    private var firstReport: ByteArray? = null
    private val lines = ArrayDeque<String>()
    private var reportCount = 0L
    private var lastRendered = ""

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (granted && device != null) {
                append("permission GRANTED")
                openAndRead(device)
            } else {
                append("permission DENIED — cannot proceed")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        experiment = intent?.getStringExtra("experiment")
            ?.takeIf { it == EXPERIMENT_RESULTS_IDLE }
        if (experiment != null) append("EXPERIMENT: $experiment (WorkoutMode writes to device 5)")

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permissionReceiver, filter)
        }

        findAndRequest()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 24, 24, 24)
        }

        headerView = TextView(this).apply {
            setTextColor(Color.parseColor("#7FDBFF"))
            textSize = 15f
            typeface = Typeface.MONOSPACE
            text = "STRIDE USB probe — DeviceInfo query only\nscanning…"
        }
        root.addView(headerView)

        maskView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFDC00"))
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setPadding(0, 16, 0, 16)
        }
        root.addView(maskView)

        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 15f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP
        }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0
            ).apply { weight = 1f }
        )

        setContentView(root)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
    }

    private fun findAndRequest() {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val all = manager.deviceList.values

        Log.i(TAG, "enumerating ${all.size} usb device(s)")
        all.forEach {
            Log.i(TAG, "  ${it.deviceName} vid=0x${it.vendorId.toString(16)} " +
                    "pid=0x${it.productId.toString(16)} ${it.manufacturerName} / ${it.productName}")
        }

        val device = all.firstOrNull { it.vendorId == VID && it.productId == PID }
        if (device == null) {
            setHeader(
                "STRIDE USB probe — DeviceInfo query only\n" +
                "TARGET NOT FOUND (looking for ${hex4(VID)}:${hex4(PID)})\n" +
                "saw ${all.size} device(s): " +
                all.joinToString { "${hex4(it.vendorId)}:${hex4(it.productId)}" }
            )
            append("Is com.ifit.eru still holding the device? It must stay disabled.")
            return
        }

        describe(device)

        if (manager.hasPermission(device)) {
            append("already have permission")
            openAndRead(device)
        } else {
            append("requesting permission…")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags
            )
            manager.requestPermission(device, pi)
        }
    }

    /** Dump the descriptor tree — needed to know which endpoint to talk to later. */
    private fun describe(device: UsbDevice) {
        val sb = StringBuilder()
        sb.append("STRIDE USB probe — DeviceInfo query only\n")
        sb.append("${device.manufacturerName} / ${device.productName}\n")
        sb.append("vid=${hex4(device.vendorId)} pid=${hex4(device.productId)} ")
        sb.append("class=${device.deviceClass} ifaces=${device.interfaceCount}\n")

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            sb.append("  if$i class=${intf.interfaceClass} sub=${intf.interfaceSubclass} ")
            sb.append("proto=${intf.interfaceProtocol} eps=${intf.endpointCount}\n")
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN " else "OUT"
                sb.append("    ep$e $dir type=${epType(ep.type)} ")
                sb.append("addr=0x${ep.address.toString(16)} max=${ep.maxPacketSize} ")
                sb.append("interval=${ep.interval}\n")
            }
        }
        setHeader(sb.toString().trimEnd())
        Log.i(TAG, sb.toString())
    }

    private fun openAndRead(device: UsbDevice) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager

        val conn = manager.openDevice(device)
        if (conn == null) {
            append("openDevice() returned null — another app holds the device")
            return
        }
        connection = conn

        // Prefer an interface that actually has an interrupt IN endpoint.
        var chosen: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        outer@ for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.direction == UsbConstants.USB_DIR_IN &&
                    (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT ||
                     ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK)
                ) {
                    chosen = intf; inEp = ep; break@outer
                }
            }
        }

        if (chosen == null || inEp == null) {
            append("no IN endpoint found — cannot read")
            return
        }

        // force=true detaches any kernel driver already bound to the interface.
        if (!conn.claimInterface(chosen, true)) {
            append("claimInterface() FAILED")
            return
        }
        claimedInterface = chosen
        append("claimed if=${chosen.id}, reading ep 0x${inEp.address.toString(16)} " +
                "(${inEp.maxPacketSize} bytes)")

        // A HID device declares its own report layout. Read it before guessing
        // at bytes — this is a standard read-only control transfer.
        dumpRawDescriptors(conn)
        fetchHidReportDescriptor(conn, chosen.id)

        val outEp: UsbEndpoint? = (0 until chosen.endpointCount)
            .map { chosen.getEndpoint(it) }
            .firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }

        running = true
        val ep = inEp
        thread(name = "usb-read") {
            // Identify first, on this same thread: the passive loop below
            // would otherwise swallow the replies.
            if (outEp == null) append("no OUT endpoint — skipping DeviceInfo query")
            else queryIdentity(conn, ep, outEp)

            if (experiment == EXPERIMENT_RESULTS_IDLE && outEp != null) {
                runModeExperiment(conn, ep, outEp)
                running = false   // one shot: no passive loop afterwards
            }

            val buf = ByteArray(ep.maxPacketSize.coerceAtLeast(8))
            var consecutiveTimeouts = 0
            while (running) {
                val n = conn.bulkTransfer(ep, buf, buf.size, 1000)
                when {
                    n > 0 -> {
                        consecutiveTimeouts = 0
                        onReport(buf.copyOf(n))
                    }
                    n == 0 -> { /* zero-length packet; ignore */ }
                    else -> {
                        consecutiveTimeouts++
                        if (consecutiveTimeouts == 5) {
                            append("no data after 5s — device may be silent until polled")
                        }
                    }
                }
            }
        }
    }

    /**
     * Send each fixed DeviceInfo query and report how the board answers.
     *
     * Reply: `[device][len][0x81][status][data…][checksum]`, status 2 = done.
     * Per protocol/FITPRO_PROTOCOL.md, software version is byte 4 and the
     * serial number a little-endian uint32 at byte 6.
     */
    private fun queryIdentity(conn: UsbDeviceConnection, inEp: UsbEndpoint, outEp: UsbEndpoint) {
        append("--- DeviceInfo query (the only write this probe makes) ---")
        val answered = ArrayList<String>()
        for ((label, frame) in IDENTITY_QUERIES) {
            if (!isSafeQuery(frame)) {
                append("REFUSED to send ${hex(frame)} — not a DeviceInfo frame")
                continue
            }
            val sent = conn.bulkTransfer(outEp, frame, frame.size, 200)
            if (sent < 0) { append("$label: write failed"); continue }

            val buf = ByteArray(64)
            val n = conn.bulkTransfer(inEp, buf, buf.size, 1000)
            if (n <= 0) { append("$label: no reply (rc=$n)"); continue }
            val r = buf.copyOf(n)
            Log.i(TAG, "$label sent ${hex(frame)} reply ${hex(r)}")
            append("$label reply: ${describeReply(r)}")
            if (r.size > 3 && (r[3].toInt() and 0xFF) == 2) {
                answered.add("0x%02X".format(r[0].toInt() and 0xFF))
            }
            Thread.sleep(200)
        }
        val summary = if (answered.isEmpty()) "no device address answered DeviceInfo"
                      else "device address(es) answering: ${answered.joinToString()}"
        append(summary)
        runOnUiThread { headerView.append("\n$summary") }
    }

    /**
     * Read mode, write Results, write Idle, read mode — two seconds apart, each
     * reply logged. Stops early if the board is locked (it needs STRIDE's
     * unlock, which this probe does not carry) or if a frame gets no answer.
     */
    private fun runModeExperiment(conn: UsbDeviceConnection, inEp: UsbEndpoint, outEp: UsbEndpoint) {
        append("--- WorkoutMode experiment: pause -> results -> idle ---")
        for ((label, frame) in MODE_STEPS) {
            if (!isSafeModeFrame(frame)) {
                append("REFUSED to send ${hex(frame)} — not one of the fixed mode frames")
                return
            }
            val sent = conn.bulkTransfer(outEp, frame, frame.size, 200)
            if (sent < 0) { append("$label: write failed — stopping"); return }
            val buf = ByteArray(64)
            val n = conn.bulkTransfer(inEp, buf, buf.size, 1000)
            if (n <= 0) { append("$label: no reply — stopping"); return }
            val r = buf.copyOf(n)
            val len = r[1].toInt() and 0xFF
            val status = if (r.size > 3) r[3].toInt() and 0xFF else -1
            val csOk = len in 5..r.size && (r[len - 1].toInt() and 0xFF) == checksum(r, len)
            val statusName = when (status) {
                0 -> "devNotSupported"; 1 -> "cmdNotSupported"; 2 -> "done"
                4 -> "failed"; 8 -> "securityBlock"; else -> "status$status"
            }
            val mode = if (status == 2 && len >= 6) " mode=${modeName(r[4].toInt() and 0xFF)}" else ""
            Log.i(TAG, "$label sent ${hex(frame)} reply ${hex(r.copyOf(len.coerceIn(0, r.size)))}")
            append("$label: $statusName$mode${if (csOk) "" else " CHECKSUM-BAD"}")
            if (status == 8) { append("board is locked — run STRIDE once to unlock, then retry"); return }
            Thread.sleep(2000)
        }
        append("--- experiment done ---")
    }

    private fun describeReply(r: ByteArray): String {
        if (r.size < 5) return "short (${r.size} bytes): ${hex(r)}"
        val len = r[1].toInt() and 0xFF
        if (len < 5 || len > r.size) return "bad length $len: ${hex(r)}"
        val csOk = (r[len - 1].toInt() and 0xFF) == checksum(r, len)
        val status = r[3].toInt() and 0xFF
        val statusName = when (status) {
            0 -> "devNotSupported"; 1 -> "cmdNotSupported"; 2 -> "done"
            3 -> "inProgress"; 4 -> "failed"; 8 -> "securityBlock"
            else -> "status$status"
        }
        val sb = StringBuilder("dev=0x%02X cmd=0x%02X %s%s".format(
            r[0].toInt() and 0xFF, r[2].toInt() and 0xFF, statusName,
            if (csOk) "" else " CHECKSUM-BAD"))
        if (status == 2 && len >= 11) {
            val sw = r[4].toInt() and 0xFF
            var serial = 0L
            for (k in 0 until 4) serial = serial or ((r[6 + k].toLong() and 0xFF) shl (8 * k))
            sb.append(" sw=$sw serial=$serial")
        }
        sb.append("  [${hex(r.copyOf(len))}]")
        return sb.toString()
    }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    /** Device + config descriptors, exactly as the device reported them. */
    private fun dumpRawDescriptors(conn: UsbDeviceConnection) {
        val raw = conn.rawDescriptors
        if (raw == null) {
            append("rawDescriptors unavailable")
            return
        }
        Log.i(TAG, "RAW DESCRIPTORS (${raw.size} bytes)")
        raw.toList().chunked(16).forEachIndexed { i, chunk ->
            Log.i(TAG, "  %04X  %s".format(i * 16, chunk.joinToString(" ") { "%02X".format(it) }))
        }
        append("raw descriptors: ${raw.size} bytes → logcat")
    }

    /**
     * GET_DESCRIPTOR(HID REPORT) — bmRequestType 0x81 (in, standard, interface),
     * bRequest 0x06, wValue 0x2200 (report descriptor, index 0), wIndex = interface.
     */
    private fun fetchHidReportDescriptor(conn: UsbDeviceConnection, ifaceId: Int) {
        val buf = ByteArray(4096)
        val n = conn.controlTransfer(0x81, 0x06, 0x2200, ifaceId, buf, buf.size, 2000)
        if (n <= 0) {
            append("HID report descriptor: request failed (rc=$n)")
            return
        }
        val desc = buf.copyOf(n)
        append("HID report descriptor: $n bytes → logcat")
        Log.i(TAG, "HID REPORT DESCRIPTOR ($n bytes)")
        desc.toList().chunked(16).forEachIndexed { i, chunk ->
            Log.i(TAG, "  %04X  %s".format(i * 16, chunk.joinToString(" ") { "%02X".format(it) }))
        }
        Log.i(TAG, "--- decoded ---")
        decodeHidReportDescriptor(desc).forEach { Log.i(TAG, "  $it") }
    }

    /**
     * Minimal HID item walker. Enough to surface Report ID / Size / Count and
     * usages, which is what tells us how the treadmill frames its data.
     */
    private fun decodeHidReportDescriptor(d: ByteArray): List<String> {
        val out = ArrayList<String>()
        var i = 0
        var indent = 0
        while (i < d.size) {
            val b = d[i].toInt() and 0xFF
            val size = when (b and 0x03) { 0 -> 0; 1 -> 1; 2 -> 2; else -> 4 }
            val type = (b shr 2) and 0x03
            val tag = (b shr 4) and 0x0F
            var value = 0L
            for (k in 0 until size) {
                if (i + 1 + k < d.size) {
                    value = value or ((d[i + 1 + k].toLong() and 0xFF) shl (8 * k))
                }
            }

            val name = when (type) {
                0 -> when (tag) { // Main
                    0x8 -> "INPUT"; 0x9 -> "OUTPUT"; 0xB -> "FEATURE"
                    0xA -> "COLLECTION"; 0xC -> "END_COLLECTION"
                    else -> "MAIN(tag=$tag)"
                }
                1 -> when (tag) { // Global
                    0x0 -> "USAGE_PAGE"; 0x1 -> "LOGICAL_MIN"; 0x2 -> "LOGICAL_MAX"
                    0x3 -> "PHYSICAL_MIN"; 0x4 -> "PHYSICAL_MAX"; 0x5 -> "UNIT_EXP"
                    0x6 -> "UNIT"; 0x7 -> "REPORT_SIZE"; 0x8 -> "REPORT_ID"
                    0x9 -> "REPORT_COUNT"
                    else -> "GLOBAL(tag=$tag)"
                }
                2 -> when (tag) { // Local
                    0x0 -> "USAGE"; 0x1 -> "USAGE_MIN"; 0x2 -> "USAGE_MAX"
                    else -> "LOCAL(tag=$tag)"
                }
                else -> "RESERVED(tag=$tag)"
            }

            if (name == "END_COLLECTION" && indent > 0) indent--
            out.add("  ".repeat(indent) + "$name 0x${value.toString(16).uppercase()} ($value)")
            if (name == "COLLECTION") indent++

            i += 1 + size
        }
        return out
    }

    private fun onReport(report: ByteArray) {
        reportCount++

        if (firstReport == null) firstReport = report.copyOf()
        report.forEachIndexed { i, b ->
            seenValues.getOrPut(i) { HashSet() }.add(b.toInt() and 0xFF)
        }

        val hex = report.joinToString(" ") { "%02X".format(it) }
        // Only surface changes — a static report scrolling at 100 Hz tells us nothing.
        if (hex != lastRendered) {
            lastRendered = hex
            Log.i(TAG, "report#$reportCount $hex")
            append(hex)
            runOnUiThread { maskView.text = buildMask() }
        }
    }

    /**
     * Marks which byte offsets have taken more than one value. Those are the
     * live fields — speed, incline, distance. Static offsets are header/padding.
     */
    private fun buildMask(): String {
        val volatileOffsets = seenValues.filterValues { it.size > 1 }.keys.sorted()
        val sb = StringBuilder("reports=$reportCount  changing offsets: ")
        sb.append(if (volatileOffsets.isEmpty()) "(none yet)" else volatileOffsets.joinToString(","))
        sb.append("\n")
        volatileOffsets.take(8).forEach { off ->
            val vals = seenValues[off]!!
            sb.append("  [$off] ${vals.size} distinct, range ${vals.min()}..${vals.max()}\n")
        }
        return sb.toString().trimEnd()
    }

    private fun setHeader(s: String) = runOnUiThread { headerView.text = s }

    private fun append(s: String) {
        Log.i(TAG, s)
        runOnUiThread {
            lines.addLast(s)
            while (lines.size > MAX_LINES) lines.removeFirst()
            logView.text = lines.joinToString("\n")
        }
    }

    override fun onDestroy() {
        running = false
        claimedInterface?.let { connection?.releaseInterface(it) }
        connection?.close()
        try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
        super.onDestroy()
    }

    private fun hex4(v: Int) = "0x%04X".format(v)

    private fun epType(t: Int) = when (t) {
        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "control"
        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isoc"
        UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
        UsbConstants.USB_ENDPOINT_XFER_INT -> "interrupt"
        else -> "type$t"
    }
}
