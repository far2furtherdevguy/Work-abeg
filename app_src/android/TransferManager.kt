package com.touchshare.touchshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.content.Context
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.min

data class FileItem(val uri: Uri, val name: String, val size: Long, val mime: String)

private class Meta(val name: String, val size: Long, val mime: String)

/** An error whose message is safe to show to the user as-is. */
private class UserMsg(msg: String) : IOException(msg)

/** A byte pipe to the other device: TCP over Wi-Fi, or an L2CAP channel over Bluetooth LE. */
private class Link(
    val inp: InputStream,
    val out: OutputStream,
    val kind: String,
    private val closer: () -> Unit
) {
    fun close() {
        try { closer() } catch (_: Exception) {}
    }
}

private class ChunkedOut(private val o: OutputStream, private val chunk: Int) : OutputStream() {
    override fun write(b: Int) {
        o.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var p = off
        var r = len
        while (r > 0) {
            val n = min(r, chunk)
            o.write(b, p, n)
            p += n
            r -= n
        }
    }

    override fun flush() {
        o.flush()
    }

    override fun close() {
        o.close()
    }
}

/** One buffered, framed channel over a Link. The SAME Chan must be used for everything read/written on that link. */
private class Chan(val link: Link) {
    val inp = DataInputStream(BufferedInputStream(link.inp, 65536))
    val out = DataOutputStream(BufferedOutputStream(link.out, 65536))
    val kind: String get() = link.kind
}

private sealed class Ev {
    class Tcp(val chan: Chan) : Ev()
    class Result(val seq: Int, val ok: Boolean, val reason: String) : Ev()
    object BtReady : Ev()
    object BtClosed : Ev()
}

/**
 * Transfer flow (modelled on how Xender-style apps work, with Bluetooth replacing the QR code):
 *
 *  1. Bluetooth LE L2CAP control link   receiver -> sender (found through the touch)
 *  2. Sender sends the offer; receiver accepts
 *  3. Sender builds a Wi-Fi network and sends its REAL name/password over the Bluetooth link:
 *        main mode:      Android local-only hotspot      (receiver joins; one "Connect" prompt)
 *        first fallback: Wi-Fi Direct group
 *  4. Receiver joins, opens TCP to the sender's local server (authenticated by a one-time token)
 *  5. Files stream over TCP. If both Wi-Fi methods fail, files go over the Bluetooth link instead.
 *  Every file ends with CRC32 + an ack from the receiver (carrying the reason if it failed).
 */
@SuppressLint("MissingPermission")
class TransferManager(
    private val ctx: Context,
    private val engineOf: () -> CustomNfcEngine?,
    private val emit: (Map<String, Any?>) -> Unit
) {
    companion object {
        const val MAGIC = 0x54534833
        const val STALL_MS = 60000L
    }

    private val offerQueue = LinkedBlockingQueue<Boolean>()
    private val btQueue = LinkedBlockingQueue<BluetoothSocket>()

    @Volatile private var cancelled = false
    @Volatile private var finished = false
    @Volatile private var stalled = false
    @Volatile private var forceBt = false
    @Volatile private var skipRequested = false
    @Volatile private var peer5g = true
    @Volatile private var manualShown = false
    private var offerSeq = 0
    @Volatile private var lastIo = 0L
    @Volatile private var l2capServer: BluetoothServerSocket? = null
    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var btLink: Link? = null
    @Volatile private var dataLink: Link? = null
    @Volatile private var hotspot: HotspotHost? = null
    @Volatile private var direct: DirectHost? = null
    @Volatile private var joiner: WifiJoiner? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var worker: Thread? = null
    private var startTime = 0L
    private var lastProgress = 0L
    private var via = ""

    // ---------- helpers ----------
    private fun log(s: String) {
        emit(mapOf("type" to "log", "line" to s))
    }

    private fun stage(code: String, msg: String) {
        log("stage: $code")
        emit(mapOf("type" to "stage", "code" to code, "msg" to msg))
    }

    private fun nap(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun finishOk(m: Map<String, Any?>) {
        if (finished) return
        finished = true
        emit(m)
    }

    private fun finishError(msg: String) {
        if (finished) return
        finished = true
        emit(mapOf("type" to "error", "msg" to msg))
    }

    private fun failWith(e: Exception) {
        if (cancelled) return
        log("error: ${e.javaClass.simpleName}: ${e.message}")
        val msg = when {
            e is UserMsg -> e.message ?: "Something went wrong."
            stalled -> "The connection stalled. Keep the phones close together and try again."
            else -> "The connection was interrupted. Keep the phones close together and try again."
        }
        finishError(msg)
    }

    private fun checkCancel() {
        if (cancelled) throw UserMsg("Cancelled")
    }

    private fun wifiOn(): Boolean {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wm?.isWifiEnabled == true
    }

    private fun supports5g(): Boolean {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.is5GHzBandSupported == true
        } catch (e: Exception) { true }
    }

    private fun begin() {
        cancelled = false
        finished = false
        stalled = false
        forceBt = false
        skipRequested = false
        manualShown = false
        offerSeq = 0
        offerQueue.clear()
        startTime = now()
        lastProgress = 0L
        lastIo = now()
        via = ""
    }

    private fun progress(done: Long, total: Long, file: String, idx: Int, count: Int, force: Boolean = false) {
        val t = now()
        lastIo = t
        if (!force && t - lastProgress < 150) return
        lastProgress = t
        val secs = max(1L, t - startTime).toDouble() / 1000.0
        emit(
            mapOf(
                "type" to "progress", "done" to done, "total" to total, "file" to file,
                "idx" to idx, "count" to count, "speed" to (done / secs), "via" to via
            )
        )
    }

    private fun sanitize(n: String): String {
        val c = n.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trimStart('.')
        if (c.isEmpty()) return "file"
        if (c.length <= 120) return c
        // too long: shorten the base name but keep the extension so the file still opens
        val dot = c.lastIndexOf('.')
        val ext = if (dot > 0 && c.length - dot <= 12) c.substring(dot) else ""
        return c.substring(0, 120 - ext.length) + ext
    }

    private fun startWatchdog(link: Link) {
        lastIo = now()
        Thread {
            try {
                while (!finished && !cancelled) {
                    Thread.sleep(2000)
                    if (now() - lastIo > STALL_MS) {
                        log("watchdog: no data for ${STALL_MS / 1000}s, closing link")
                        stalled = true
                        link.close()
                        break
                    }
                }
            } catch (_: InterruptedException) {
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    // ---------- public control ----------
    fun respond(accept: Boolean) {
        offerQueue.offer(accept)
    }

    /** Sender: give up on the way being tried now and move on to the next one. */
    fun skipMethod() {
        skipRequested = true
    }

    /** Sender: stop waiting for Wi-Fi and send over Bluetooth instead (slower). */
    fun useBluetooth() {
        forceBt = true
    }

    fun cancel() {
        cancelled = true
        offerQueue.offer(false)
        cleanup()
    }

    private fun closeTcpServer() {
        try { tcpServer?.close() } catch (_: Exception) {}
    }

    private fun cleanup() {
        try { btLink?.close() } catch (_: Exception) {}
        try { dataLink?.close() } catch (_: Exception) {}
        try { l2capServer?.close() } catch (_: Exception) {}
        l2capServer = null
        // a Bluetooth connection that arrived but was never used must not stay open
        while (true) {
            val stray = btQueue.poll() ?: break
            try { stray.close() } catch (_: Exception) {}
        }
        closeTcpServer()
        tcpServer = null
        try { hotspot?.stop() } catch (_: Exception) {}
        try { direct?.stop() } catch (_: Exception) {}
        try { joiner?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun acquireWifiLock() {
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "TouchShare")
            l.setReferenceCounted(false)
            l.acquire()
            wifiLock = l
        } catch (e: Exception) {
            log("wifi lock unavailable: ${e.javaClass.simpleName}")
        }
    }

    // ---------- Bluetooth link ----------
    private fun makeBtLink(bs: BluetoothSocket): Link {
        val mtu = try { bs.maxTransmitPacketSize } catch (e: Exception) { 512 }
        val chunk = max(64, min(mtu, 1024))
        log("bluetooth link up, chunk=$chunk")
        return Link(bs.inputStream, ChunkedOut(bs.outputStream, chunk), "Bluetooth") { bs.close() }
    }

    /** Sender: start listening for the receiver's Bluetooth connection. Returns the PSM to advertise, or -1. */
    fun prepareSender(): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return try {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val ss = mgr.adapter.listenUsingInsecureL2capChannel()
            l2capServer = ss
            Thread {
                // keep listening until the transfer uses a connection (then senderMain closes the
                // listener) or the session ends: a failed first attempt must not lock the phone out
                try {
                    while (!cancelled && !finished) {
                        val bs = ss.accept()
                        btQueue.offer(bs)
                        // tell the app straight away: the receiver's "I touched" advertisement is often missed
                        emit(mapOf("type" to "incoming"))
                    }
                } catch (e: Exception) {
                    log("bluetooth listener ended: ${e.message}")
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            log("bluetooth listener ready, psm=${ss.psm}")
            ss.psm
        } catch (e: Exception) {
            log("bluetooth listener failed: ${e.javaClass.simpleName} ${e.message}")
            -1
        }
    }

    private fun connectBt(peerId: String): Link {
        if (Build.VERSION.SDK_INT < 29) throw UserMsg("This needs Android 10 or newer.")
        val deadline = now() + 30000
        while (!cancelled && now() < deadline) {
            val inf = engineOf()?.lookup(peerId)
            if (inf == null || inf.psm <= 0) {
                nap(400)
                continue
            }
            engineOf()?.pauseScan() // scanning while connecting makes Bluetooth connections fail
            try {
                val bs = inf.device.createInsecureL2capChannel(inf.psm)
                try {
                    bs.connect()
                } catch (e: IOException) {
                    try { bs.close() } catch (_: Exception) {}
                    throw e
                }
                return makeBtLink(bs)
            } catch (e: IOException) {
                log("bluetooth connect failed: ${e.message}")
                engineOf()?.resumeScan()
                nap(900)
            }
        }
        checkCancel()
        throw UserMsg("Couldn't reach the other phone. Make sure Bluetooth is on, then touch the phones together again.")
    }

    // =====================================================================
    // SENDER
    // =====================================================================
    fun startSend(files: List<FileItem>, deviceName: String) {
        begin()
        worker = Thread {
            try {
                senderMain(files, deviceName)
            } catch (e: Exception) {
                failWith(e)
            } finally {
                nap(400)
                cleanup()
            }
        }.also { it.start() }
    }

    private fun senderMain(files: List<FileItem>, deviceName: String) {
        stage("connecting", "Connecting to the other phone...")
        val connectDeadline = now() + 60000
        val token = ByteArray(8)
        SecureRandom().nextBytes(token)
        var btOrNull: Chan? = null
        while (btOrNull == null) {
            val remaining = connectDeadline - now()
            var bs = (if (remaining > 0) btQueue.poll(remaining, TimeUnit.MILLISECONDS) else null)
                ?: throw UserMsg("The other phone didn't connect. Touch the two phones together again.")
            // if the other phone connected more than once, the newest connection is the live one
            while (true) {
                val newer = btQueue.poll() ?: break
                try { bs.close() } catch (_: Exception) {}
                bs = newer
            }
            checkCancel()
            if (!bs.isConnected) {
                try { bs.close() } catch (_: Exception) {}
                continue
            }
            val candidate = Chan(makeBtLink(bs))
            try {
                candidate.out.writeInt(MAGIC)
                candidate.out.write(token)
                candidate.out.writeUTF(deviceName)
                candidate.out.writeInt(files.size)
                for (f in files) {
                    candidate.out.writeUTF(f.name)
                    candidate.out.writeLong(f.size)
                    candidate.out.writeUTF(f.mime)
                }
                candidate.out.flush()
                btOrNull = candidate
            } catch (e: IOException) {
                log("bluetooth connection was already gone, waiting for another")
                try { candidate.link.close() } catch (_: Exception) {}
            }
        }
        val bt: Chan = btOrNull
        btLink = bt.link
        // we have our connection: free the Bluetooth listener (PSM) and the radio
        try { l2capServer?.close() } catch (_: Exception) {}
        l2capServer = null
        engineOf()?.stop()
        stage("waiting", "Waiting for the other phone to accept...")
        if (bt.inp.readByte().toInt() != 1) {
            finishOk(mapOf("type" to "declined"))
            return
        }
        val peerWifi = bt.inp.readByte().toInt() == 1
        peer5g = bt.inp.readByte().toInt() == 1
        log("accepted; receiver wifi=$peerWifi, 5GHz=$peer5g")
        checkCancel()

        // even if the receiver's Wi-Fi is off we try: the guided step tells the user to turn it on
        val chan: Chan = upgradeToWifi(bt, token)
        runSender(chan, files)
    }

    private fun startReaderThread(bt: Chan, events: LinkedBlockingQueue<Ev>) {
        Thread {
            try {
                while (true) {
                    val t = bt.inp.readByte().toInt()
                    if (t == 1) {
                        val seq = bt.inp.readInt()
                        val ok = bt.inp.readByte().toInt() == 1
                        val reason = bt.inp.readUTF()
                        events.offer(Ev.Result(seq, ok, reason))
                    } else if (t == 2) {
                        events.offer(Ev.BtReady)
                        return@Thread
                    } else {
                        events.offer(Ev.BtClosed)
                        return@Thread
                    }
                }
            } catch (e: Exception) {
                events.offer(Ev.BtClosed)
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun startAcceptThread(srv: ServerSocket, token: ByteArray, events: LinkedBlockingQueue<Ev>) {
        Thread {
            try {
                while (!srv.isClosed) {
                    val s = srv.accept()
                    try {
                        s.soTimeout = 8000
                        val ins = s.getInputStream()
                        val tok = ByteArray(8)
                        var got = 0
                        while (got < 8) {
                            val n = ins.read(tok, got, 8 - got)
                            if (n < 0) throw IOException("closed before token")
                            got += n
                        }
                        if (!tok.contentEquals(token)) throw IOException("wrong token")
                        s.soTimeout = 120000
                        s.tcpNoDelay = true
                        log("wifi client connected")
                        events.offer(Ev.Tcp(Chan(Link(ins, s.getOutputStream(), "Wi-Fi") { s.close() })))
                    } catch (e: Exception) {
                        log("wifi client rejected: ${e.message}")
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun sendOffer(
        bt: Chan, method: String, ssid: String, pass: String, owner: String,
        ips: List<String>, port: Int
    ): Int {
        offerSeq++
        val o = bt.out
        o.writeByte(1)
        o.writeInt(offerSeq)
        o.writeUTF(method)
        o.writeUTF(ssid)
        o.writeUTF(pass)
        o.writeUTF(owner)
        o.writeInt(ips.size)
        for (ip in ips) o.writeUTF(ip)
        o.writeInt(port)
        o.flush()
        return offerSeq
    }

    /** Waits for the receiver's TCP connection. Returns null on timeout, on "could not join" (if stopOnFail) or when Bluetooth was forced. */
    private fun awaitTcp(events: LinkedBlockingQueue<Ev>, seq: Int, endAt: Long, stopOnFail: Boolean): Chan? {
        while (!forceBt) {
            checkCancel()
            if (now() > endAt) return null
            if (skipRequested) {
                skipRequested = false
                log("skipped by the user")
                return null
            }
            val ev = events.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (ev is Ev.Tcp) return ev.chan
            if (ev is Ev.Result) {
                if (stopOnFail && ev.seq == seq && !ev.ok) {
                    log("other phone could not join (${ev.reason})")
                    return null
                }
            } else if (ev is Ev.BtClosed) {
                throw UserMsg("The other phone disconnected.")
            }
        }
        return null
    }

    /** Last Wi-Fi resort: the users put both phones on one network (same Wi-Fi, or one phone's hotspot). */
    private fun manualPhase(bt: Chan, events: LinkedBlockingQueue<Ev>, port: Int): Chan? {
        stage("manual", "Put both phones on the same Wi-Fi")
        manualShown = true
        sendOffer(bt, "manual", "", "", "", emptyList(), port) // tells the receiver to show the steps too
        val end = now() + 120000L
        var nextOffer = 0L
        while (!forceBt && now() < end) {
            checkCancel()
            val t = now()
            if (t >= nextOffer) {
                nextOffer = t + 5000
                val ips = localIpv4s()
                if (ips.isNotEmpty()) {
                    log("shared network: offering addresses $ips")
                    sendOffer(bt, "lan", "", "", "", ips, port)
                }
            }
            val got = awaitTcp(events, offerSeq, minOf(end, now() + 1000), false)
            if (got != null) return got
        }
        return null
    }

    private fun upgradeToWifi(bt: Chan, token: ByteArray): Chan {
        val events = LinkedBlockingQueue<Ev>()
        val srv = ServerSocket(0)
        tcpServer = srv
        val port = srv.localPort
        startAcceptThread(srv, token, events)
        startReaderThread(bt, events)

        var chosen: Chan? = null
        // 1) already on the same network?  2) local-only hotspot  3) Wi-Fi Direct  4) guided: same Wi-Fi / hotspot
        loop@ for (method in listOf("lan", "hotspot", "direct")) {
            if (forceBt) break@loop
            checkCancel()
            skipRequested = false
            var creds: Creds? = null
            var ips: List<String>
            if (method == "lan") {
                ips = localIpv4s()
                if (ips.isEmpty()) {
                    log("lan: this phone has no local network address")
                    continue@loop
                }
                stage("wifi", "Looking for a shared Wi-Fi network...")
            } else {
                stage("wifi", if (method == "hotspot") "Setting up a fast connection..." else "Trying Wi-Fi Direct...")
                creds = try {
                    if (method == "hotspot") {
                        val h = HotspotHost(ctx, this::log)
                        hotspot = h
                        h.start(12000)
                    } else {
                        val d = DirectHost(ctx, this::log)
                        direct = d
                        d.start(20000)
                    }
                } catch (e: Exception) {
                    log("$method: start error ${e.javaClass.simpleName} ${e.message}")
                    null
                }
                if (creds == null) {
                    log("$method: not available")
                    if (method == "hotspot") hotspot?.stop() else direct?.stop()
                    nap(1500)
                    continue@loop
                }
                if (method == "hotspot" && !peer5g && creds.owner.split(",").contains("b5")) {
                    // this hotspot is 5 GHz only and the receiver cannot see 5 GHz: do not even try
                    log("hotspot: 5 GHz only, receiver is 2.4 GHz only - trying the next way")
                    hotspot?.stop()
                    nap(1500)
                    continue@loop
                }
                nap(if (method == "hotspot") 2500L else 1500L) // let the network start broadcasting
                ips = localIpv4s()
            }
            val seq = sendOffer(
                bt, method, creds?.ssid ?: "", creds?.pass ?: "", creds?.owner ?: "", ips, port
            )
            log("$method: offered network '${creds?.ssid ?: ""}', addresses $ips, port $port")
            stage("wifi", "Waiting for the other phone to join...")
            val wait = when (method) {
                "lan" -> 8000L
                "hotspot" -> 25000L
                else -> 35000L
            }
            chosen = awaitTcp(events, seq, now() + wait, true)
            if (chosen != null) break@loop
            log("$method: did not work, trying the next way")
            if (method == "hotspot") {
                hotspot?.stop()
                nap(2000) // Wi-Fi Direct often fails with "busy" right after a hotspot
            } else if (method == "direct") {
                direct?.stop()
                nap(1500)
            }
        }
        if (chosen == null && !forceBt) chosen = manualPhase(bt, events, port)

        val tcp = chosen
        if (tcp != null) {
            btLink?.close()
            closeTcpServer()
            return tcp
        }
        return switchToBluetooth(bt, events)
    }

    private fun switchToBluetooth(bt: Chan, events: LinkedBlockingQueue<Ev>?): Chan {
        stage("bluetooth", "Using Bluetooth (slower)...")
        log("falling back to bluetooth data")
        bt.out.writeByte(2)
        bt.out.flush()
        if (events != null) {
            val end = now() + 40000
            while (true) {
                checkCancel()
                val ev = events.poll(500, TimeUnit.MILLISECONDS)
                if (ev is Ev.BtReady) break
                if (ev is Ev.BtClosed) throw UserMsg("The other phone disconnected.")
                if (now() > end) throw UserMsg("The Bluetooth connection was lost.")
            }
        } else {
            // no reader thread was started (receiver has no Wi-Fi): receiver answers with 2 directly
            val t = bt.inp.readByte().toInt()
            if (t != 2) throw UserMsg("Unexpected reply from the other phone.")
        }
        closeTcpServer()
        return bt
    }

    private fun runSender(chan: Chan, files: List<FileItem>) {
        via = chan.kind
        dataLink = chan.link
        if (chan.kind == "Wi-Fi") acquireWifiLock()
        stage("transfer", "Sending...")
        startWatchdog(chan.link)
        val out = chan.out
        val inp = chan.inp
        val total = files.sumOf { it.size }
        var sent = 0L
        startTime = now()
        val buf = ByteArray(64 * 1024)
        for ((i, f) in files.withIndex()) {
            val crc = CRC32()
            val ins = ctx.contentResolver.openInputStream(f.uri)
                ?: throw UserMsg("Couldn't open \"${f.name}\". It may have been moved or deleted.")
            ins.use {
                var remaining = f.size
                while (remaining > 0) {
                    checkCancel()
                    val n = it.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                    if (n < 0) throw UserMsg("Couldn't read \"${f.name}\".")
                    out.write(buf, 0, n)
                    crc.update(buf, 0, n)
                    remaining -= n
                    sent += n
                    progress(sent, total, f.name, i + 1, files.size)
                }
            }
            out.writeLong(crc.value)
            out.flush()
            val b = inp.readByte().toInt()
            if (b != 1) {
                val msg = try { inp.readUTF() } catch (e: Exception) { "code $b" }
                throw UserMsg("The other phone couldn't save \"${f.name}\": $msg")
            }
            lastIo = now()
        }
        progress(sent, total, "", files.size, files.size, true)
        finishOk(mapOf("type" to "done", "role" to "send", "count" to files.size, "bytes" to total, "via" to via))
    }

    // =====================================================================
    // RECEIVER
    // =====================================================================
    fun startReceive(peerId: String) {
        begin()
        worker = Thread {
            try {
                receiverMain(peerId)
            } catch (e: Exception) {
                failWith(e)
            } finally {
                nap(400)
                cleanup()
            }
        }.also { it.start() }
    }

    private fun receiverMain(peerId: String) {
        stage("connecting", "Connecting to the other phone...")
        val bt = Chan(connectBt(peerId))
        btLink = bt.link
        engineOf()?.stop()
        val inp = bt.inp
        val out = bt.out

        if (inp.readInt() != MAGIC) throw UserMsg("The other phone has a different version of the app. Update both phones.")
        val token = ByteArray(8)
        inp.readFully(token)
        val from = inp.readUTF()
        val count = inp.readInt()
        if (count < 1 || count > 1000) throw UserMsg("The other phone sent an invalid request.")
        val metas = ArrayList<Meta>()
        var total = 0L
        for (i in 0 until count) {
            val n = sanitize(inp.readUTF())
            val sz = inp.readLong()
            val mt = inp.readUTF().ifEmpty { "application/octet-stream" }
            if (sz < 0) throw UserMsg("The other phone sent an invalid request.")
            metas.add(Meta(n, sz, mt))
            total += sz
        }
        emit(
            mapOf(
                "type" to "offer", "from" to from, "total" to total,
                "files" to metas.map { mapOf("name" to it.name, "size" to it.size, "mime" to it.mime) }
            )
        )
        val accepted = offerQueue.poll(120, TimeUnit.SECONDS) ?: false
        checkCancel()
        out.writeByte(if (accepted) 1 else 0)
        out.writeByte(if (wifiOn()) 1 else 0)
        out.writeByte(if (supports5g()) 1 else 0)
        out.flush()
        if (!accepted) {
            finishOk(mapOf("type" to "declined"))
            return
        }
        stage("wifi", "Setting up a fast connection...")

        var chosen: Chan? = null
        while (chosen == null) {
            checkCancel()
            val t = inp.readByte().toInt()
            if (t == 1) {
                val seq = inp.readInt()
                val method = inp.readUTF()
                val ssid = inp.readUTF()
                val pass = inp.readUTF()
                val owner = inp.readUTF()
                val n = inp.readInt()
                if (n < 0 || n > 32) throw UserMsg("Unexpected message from the other phone.")
                val ips = ArrayList<String>()
                for (i in 0 until n) ips.add(inp.readUTF())
                val port = inp.readInt()
                log("offered $method network '$ssid'")
                val link: Link? = try {
                    attemptWifi(Creds(method, ssid, pass, owner, ips), port, token)
                } catch (e: Exception) {
                    if (cancelled) throw e
                    log("join attempt error: ${e.javaClass.simpleName} ${e.message}")
                    null
                }
                try {
                    out.writeByte(1)
                    out.writeInt(seq)
                    out.writeByte(if (link != null) 1 else 0)
                    out.writeUTF(if (link != null) "" else "could not join")
                    out.flush()
                } catch (e: Exception) {
                    if (link == null) throw e
                }
                if (link != null) {
                    chosen = Chan(link)
                    btLink?.close()
                }
            } else if (t == 2) {
                stage("bluetooth", "Using Bluetooth (slower)...")
                out.writeByte(2)
                out.flush()
                chosen = bt
            } else {
                throw UserMsg("Unexpected message from the other phone.")
            }
        }
        val chan: Chan = chosen ?: throw UserMsg("Connection failed.")
        runReceiver(chan, metas, total)
    }

    private fun attemptWifi(c: Creds, port: Int, token: ByteArray): Link? {
        if (c.method == "manual") {
            // sender ran out of automatic ways: show the user what to do
            manualShown = true
            stage("manual", "Put both phones on the same Wi-Fi")
            return null
        }
        if (!wifiOn()) {
            log("wifi is off on this phone")
            return null
        }
        if (c.method == "lan") {
            // same Wi-Fi / hotspot: no joining needed, just reach the sender's address
            if (!manualShown) stage("wifi", "Looking for a shared Wi-Fi network...")
            val nets = wifiNetworksNow(ctx) + listOf<Network?>(null)
            return connectTcp(nets, c.ips, port, token, 4000)
        }
        val tokens = c.owner.split(",")
        val wpa3 = c.method == "hotspot" && tokens.contains("sae")
        if (c.method == "hotspot" && tokens.contains("b5") && !supports5g()) {
            log("hotspot is 5 GHz only and this phone is 2.4 GHz only - skipping")
            return null
        }
        if (wpa3) {
            val ok = try {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                Build.VERSION.SDK_INT < 30 || wm.isWpa3SaeSupported
            } catch (e: Exception) { true }
            if (!ok) {
                // this phone cannot do WPA3: skip, the sender falls back to Wi-Fi Direct (always WPA2)
                log("hotspot is WPA3-only but this phone has no WPA3 - skipping")
                return null
            }
        }
        try { joiner?.release() } catch (_: Exception) {}
        val j = WifiJoiner(ctx, this::log) { cancelled }
        joiner = j
        if (c.method == "direct") {
            stage("wifi", "Joining the fast connection...")
            val ip = j.joinDirectApi(c, 10000L)
            if (ip != null) {
                val l = connectTcp(listOf<Network?>(null), listOf(ip) + c.ips, port, token, 4000)
                if (l != null) return l
            }
        }
        checkCancel()
        stage("prompt", "If your phone asks to join a Wi-Fi network, tap Connect.")
        val net = j.joinSpecifier(c.ssid, c.pass, if (c.method == "direct") 12000L else 17000L, wpa3)
        if (net == null) {
            j.release()
            return null
        }
        val hosts = ArrayList<String>()
        val gw = j.gateway(net)
        if (gw != null) hosts.add(gw)
        hosts.addAll(c.ips)
        if (c.method == "direct") hosts.add("192.168.49.1")
        val link = connectTcp(listOf<Network?>(net), hosts.distinct(), port, token, 5000)
        if (link == null) j.release()
        return link
    }

    private fun connectTcp(nets: List<Network?>, hosts: List<String>, port: Int, token: ByteArray, timeoutMs: Long): Link? {
        val deadline = now() + timeoutMs
        while (!cancelled && now() < deadline) {
            for (net in nets) {
                for (h in hosts) {
                    if (cancelled || now() >= deadline) break
                    val s: Socket = if (net != null) net.socketFactory.createSocket() else Socket()
                    try {
                        val ct = max(600L, min(2500L, deadline - now())).toInt()
                        s.connect(InetSocketAddress(h, port), ct)
                        s.tcpNoDelay = true
                        val o = s.getOutputStream()
                        o.write(token)
                        o.flush()
                        s.soTimeout = 120000
                        log("connected to $h:$port")
                        return Link(s.getInputStream(), o, "Wi-Fi") { s.close() }
                    } catch (e: IOException) {
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            }
            nap(400)
        }
        log("could not reach $hosts port $port")
        return null
    }

    private fun createItem(name: String, mime: String): Uri {
        val (collection, rel) = when {
            mime.startsWith("image/") -> Pair(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/TouchShare")
            mime.startsWith("video/") -> Pair(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/TouchShare")
            mime.startsWith("audio/") -> Pair(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/TouchShare")
            else -> Pair(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download/TouchShare")
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(collection, v)
            ?: throw UserMsg("Couldn't create \"$name\" on this phone. Is the storage full?")
    }

    private fun runReceiver(chan: Chan, metas: List<Meta>, total: Long) {
        via = chan.kind
        dataLink = chan.link
        if (chan.kind == "Wi-Fi") acquireWifiLock()
        stage("transfer", "Receiving...")
        startWatchdog(chan.link)
        val inp = chan.inp
        val out = chan.out
        startTime = now()
        val resolver = ctx.contentResolver
        val saved = ArrayList<Map<String, Any?>>()
        val buf = ByteArray(64 * 1024)
        var received = 0L
        try {
            for ((i, m) in metas.withIndex()) {
                val uri = createItem(m.name, m.mime)
                var ok = false
                try {
                    val crc = CRC32()
                    val os = resolver.openOutputStream(uri) ?: throw UserMsg("Couldn't write \"${m.name}\".")
                    os.use {
                        var remaining = m.size
                        while (remaining > 0) {
                            checkCancel()
                            val n = inp.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                            if (n < 0) throw IOException("link closed during ${m.name}")
                            it.write(buf, 0, n)
                            crc.update(buf, 0, n)
                            remaining -= n
                            received += n
                            progress(received, total, m.name, i + 1, metas.size)
                        }
                    }
                    val theirs = inp.readLong()
                    if (theirs != crc.value) throw UserMsg("\"${m.name}\" arrived damaged. Please try again.")
                    val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, v, null, null)
                    ok = true
                } finally {
                    if (!ok) {
                        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    }
                }
                saved.add(mapOf("name" to m.name, "size" to m.size, "mime" to m.mime, "uri" to uri.toString()))
                out.writeByte(1)
                out.flush()
            }
        } catch (e: Exception) {
            try {
                out.writeByte(0)
                out.writeUTF((e.message ?: "error").take(200))
                out.flush()
            } catch (_: Exception) {}
            throw e
        }
        progress(received, total, "", metas.size, metas.size, true)
        finishOk(mapOf("type" to "done", "role" to "receive", "files" to saved, "via" to via))
    }
}
