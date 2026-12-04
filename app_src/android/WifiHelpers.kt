package com.touchshare.touchshare

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/** Wi-Fi network the sender offers. method = "hotspot" or "direct". */
data class Creds(
    val method: String,
    val ssid: String,
    val pass: String,
    val owner: String,
    val ips: List<String>
)

private fun nap(ms: Long) {
    try { Thread.sleep(ms) } catch (_: InterruptedException) {}
}

/** Private IPv4 addresses of this device (candidates for the sender's address on its own hotspot). */
fun localIpv4s(): List<String> {
    val out = ArrayList<String>()
    try {
        val all = NetworkInterface.getNetworkInterfaces() ?: return out
        for (nif in Collections.list(all)) {
            if (!nif.isUp || nif.isLoopback) continue
            val n = nif.name.lowercase()
            // only Wi-Fi style interfaces: mobile data (rmnet, ccmni, v4-..., clat) hands out private
            // addresses too, but a phone on the other side can never reach them
            val wifiLike = n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") ||
                n.startsWith("softap") || n.startsWith("p2p") || n.startsWith("wigig") ||
                n.startsWith("eth") || n.startsWith("rndis") || n.startsWith("ncm") || n.startsWith("br")
            if (!wifiLike) continue
            for (a in Collections.list(nif.inetAddresses)) {
                if (a is Inet4Address && a.isSiteLocalAddress) {
                    val h = a.hostAddress
                    if (h != null) out.add(h)
                }
            }
        }
    } catch (_: Exception) {}
    return out
}

/**
 * Which band the automatic hotspot uses: "b2" = 2.4 GHz only, "b5" = 5/6 GHz only, "bx" = unknown or either.
 * Read by reflection, because Android hides this on many versions; unknown is a valid answer.
 */
private fun bandToken(c: Any): String {
    fun token(mask: Int): String = when {
        mask == 0 -> "bx"
        mask and 1 != 0 && mask != 1 -> "bx" // 2.4 GHz and others: it may choose either
        mask == 1 -> "b2"
        else -> "b5"
    }
    try {
        val v = c.javaClass.getMethod("getBands").invoke(c)
        val mask = when (v) {
            is IntArray -> v.fold(0) { a, b -> a or b }
            is Int -> v
            else -> 0
        }
        if (mask != 0) return token(mask)
    } catch (_: Throwable) {}
    try {
        val v = c.javaClass.getMethod("getBand").invoke(c)
        if (v is Int && v != 0) return token(v)
    } catch (_: Throwable) {}
    return "bx"
}

/** Wi-Fi networks this phone is connected to right now (used to reach a phone on the same Wi-Fi / hotspot). */
@Suppress("DEPRECATION")
fun wifiNetworksNow(ctx: Context): List<Network> {
    val out = ArrayList<Network>()
    try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) out.add(n)
        }
    } catch (_: Exception) {}
    return out
}

private fun randomText(len: Int): String {
    val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
    val r = SecureRandom()
    val sb = StringBuilder()
    for (i in 0 until len) sb.append(alphabet[r.nextInt(alphabet.length)])
    return sb.toString()
}

/** Sender side, main mode: Android "local-only hotspot" (a normal Wi-Fi access point). */
@SuppressLint("MissingPermission")
class HotspotHost(private val ctx: Context, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var stopped = false

    @Suppress("DEPRECATION")
    fun start(timeoutMs: Long): Creds? {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            log("hotspot: no WifiManager")
            return null
        }
        val latch = CountDownLatch(1)
        val out = AtomicReference<Creds?>(null)
        main.post {
            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation?) {
                        if (stopped) {
                            // we already timed out / were cancelled: don't leave a stray hotspot running
                            try { r?.close() } catch (_: Exception) {}
                            latch.countDown()
                            return
                        }
                        reservation = r
                        try {
                            var ssid: String? = null
                            var pass: String? = null
                            var sae = false
                            var band = "bx"
                            if (r != null) {
                                if (Build.VERSION.SDK_INT >= 30) {
                                    val c = r.softApConfiguration
                                    ssid = c.ssid
                                    pass = c.passphrase
                                    // security type 3 = WPA3-only (reflection keeps this compiling on any SDK)
                                    val sec = try {
                                        c.javaClass.getMethod("getSecurityType").invoke(c) as? Int
                                    } catch (_: Throwable) { null }
                                    sae = (sec == 3)
                                    band = bandToken(c)
                                    log("hotspot: security type=$sec, band=$band")
                                } else {
                                    val c = r.wifiConfiguration
                                    ssid = c?.SSID?.trim('"')
                                    pass = c?.preSharedKey?.trim('"')
                                }
                            }
                            if (!ssid.isNullOrEmpty() && !pass.isNullOrEmpty()) {
                                // the "owner" field is unused for hotspots: "sae" tells the receiver to join with WPA3
                                out.set(Creds("hotspot", ssid, pass, (if (sae) "sae," else "") + band, emptyList()))
                            } else {
                                log("hotspot: started but no credentials available")
                            }
                        } catch (e: Exception) {
                            log("hotspot: reading credentials failed: ${e.javaClass.simpleName} ${e.message}")
                        }
                        latch.countDown()
                    }

                    override fun onStopped() {
                        log("hotspot: stopped by system")
                    }

                    override fun onFailed(reason: Int) {
                        log("hotspot: failed, reason=$reason (1=no channel, 2=generic, 3=incompatible mode, 4=tethering disallowed)")
                        latch.countDown()
                    }
                }, main)
            } catch (e: Exception) {
                log("hotspot: start threw ${e.javaClass.simpleName}: ${e.message}")
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return out.get()
    }

    fun stop() {
        stopped = true
        try { reservation?.close() } catch (_: Exception) {}
        reservation = null
    }
}

/** Sender side, first fallback: a Wi-Fi Direct group. Real name/password are read back from the system. */
@SuppressLint("MissingPermission")
class DirectHost(private val ctx: Context, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var p2p: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null

    private val noop = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {}
        override fun onFailure(reason: Int) {}
    }

    fun start(timeoutMs: Long): Creds? {
        // 0 = pending, 1 = created, 2 = failed
        val state = java.util.concurrent.atomic.AtomicInteger(0)
        main.post {
            try {
                val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                val ch = m?.initialize(ctx, Looper.getMainLooper(), null)
                if (m == null || ch == null) {
                    log("direct: Wi-Fi Direct not available")
                    state.set(2)
                    return@post
                }
                p2p = m
                channel = ch
                m.removeGroup(ch, noop)
                fun attempt(n: Int) {
                    try {
                        val listener = object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                state.set(1)
                            }

                            override fun onFailure(reason: Int) {
                                log("direct: createGroup failed, reason=$reason (attempt ${n + 1}; 2 = busy)")
                                if (n < 2) {
                                    m.removeGroup(ch, noop)
                                    main.postDelayed({ attempt(n + 1) }, 1500L + 1000L * n)
                                } else {
                                    state.set(2)
                                }
                            }
                        }
                        if (n == 0 && Build.VERSION.SDK_INT >= 29) {
                            // first try: our own 2.4 GHz group (works on phones without 5 GHz Wi-Fi Direct)
                            val cfg = try {
                                WifiP2pConfig.Builder()
                                    .setNetworkName("DIRECT-TS-" + randomText(4))
                                    .setPassphrase(randomText(10))
                                    .enablePersistentMode(false)
                                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                                    .build()
                            } catch (e: Exception) {
                                log("direct: custom group config rejected ${e.javaClass.simpleName}")
                                null
                            }
                            if (cfg != null) m.createGroup(ch, cfg, listener) else m.createGroup(ch, listener)
                        } else {
                            m.createGroup(ch, listener)
                        }
                    } catch (e: Exception) {
                        log("direct: createGroup threw ${e.javaClass.simpleName}: ${e.message}")
                        state.set(2)
                    }
                }
                main.postDelayed({ attempt(0) }, 700)
            } catch (e: Exception) {
                log("direct: setup threw ${e.javaClass.simpleName}: ${e.message}")
                state.set(2)
            }
        }
        val found = AtomicReference<Creds?>(null)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && found.get() == null) {
            if (state.get() == 2) break
            if (state.get() == 1) {
                main.post {
                    try {
                        val m = p2p
                        val ch = channel
                        if (m != null && ch != null) {
                            m.requestGroupInfo(ch) { g ->
                                val name = g?.networkName
                                val pw = g?.passphrase
                                if (g != null && !name.isNullOrEmpty() && !pw.isNullOrEmpty()) {
                                    found.set(Creds("direct", name, pw, g.owner?.deviceAddress ?: "", emptyList()))
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            nap(700)
        }
        if (found.get() == null) log("direct: no group info (state=${state.get()})")
        return found.get()
    }

    fun stop() {
        main.post {
            try {
                val m = p2p
                val ch = channel
                if (m != null && ch != null) m.removeGroup(ch, noop)
            } catch (_: Exception) {}
        }
    }
}

/** Receiver side: join the sender's Wi-Fi. */
@SuppressLint("MissingPermission")
class WifiJoiner(private val ctx: Context, private val log: (String) -> Unit, private val aborted: () -> Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile private var specCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var p2p: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null
    @Volatile private var rcv: BroadcastReceiver? = null

    private val ownerIp = AtomicReference<String?>(null)
    @Volatile private var infoLatch = CountDownLatch(1)

    private val noop = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {}
        override fun onFailure(reason: Int) {
            log("direct: p2p action failed, reason=$reason")
        }
    }

    private val infoListener = WifiP2pManager.ConnectionInfoListener { info ->
        val addr = info?.groupOwnerAddress
        if (info != null && info.groupFormed && !info.isGroupOwner && addr != null) {
            ownerIp.set(addr.hostAddress)
            infoLatch.countDown()
        }
    }

    /** Join like a normal Wi-Fi client. Android shows one "Connect" prompt. */
    fun joinSpecifier(ssid: String, pass: String, timeoutMs: Long, wpa3: Boolean = false): Network? {
        if (Build.VERSION.SDK_INT < 29) return null
        val spec = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).let {
                if (wpa3) it.setWpa3Passphrase(pass) else it.setWpa2Passphrase(pass)
            }.build()
        } catch (e: Exception) {
            log("join: bad network spec ${e.javaClass.simpleName} ${e.message}")
            return null
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val netRef = AtomicReference<Network?>(null)
        val latch = CountDownLatch(1)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                netRef.set(network)
                latch.countDown()
            }

            override fun onUnavailable() {
                log("join: Android reports network unavailable")
                latch.countDown()
            }
        }
        specCb = cb
        try {
            cm.requestNetwork(req, cb, timeoutMs.toInt())
        } catch (e: Exception) {
            log("join: requestNetwork refused ${e.javaClass.simpleName} ${e.message}")
            specCb = null
            return null
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs + 2000
        while (!aborted() && SystemClock.elapsedRealtime() < deadline) {
            if (latch.await(300, TimeUnit.MILLISECONDS)) break
        }
        val net = netRef.get()
        if (net == null) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            specCb = null
            log("join: did not join $ssid")
        } else {
            log("join: joined $ssid")
        }
        return net
    }

    fun gateway(net: Network): String? {
        val end = SystemClock.elapsedRealtime() + 3000
        while (SystemClock.elapsedRealtime() < end) {
            try {
                val lp = cm.getLinkProperties(net)
                if (lp != null) {
                    for (r in lp.routes) {
                        val g = r.gateway
                        if (g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress
                    }
                }
            } catch (_: Exception) {}
            nap(250)
        }
        return null
    }

    private fun queryInfo() {
        main.post {
            try {
                val ch = channel
                if (ch != null) p2p?.requestConnectionInfo(ch, infoListener)
            } catch (_: Exception) {}
        }
    }

    /** Join a Wi-Fi Direct group through the P2P API (no prompt). Returns the group owner's IP. */
    fun joinDirectApi(c: Creds, timeoutMs: Long): String? {
        ownerIp.set(null)
        infoLatch = CountDownLatch(1)
        val ready = CountDownLatch(1)
        main.post {
            try {
                if (rcv == null) {
                    val r = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            queryInfo()
                        }
                    }
                    rcv = r
                    val f = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                    if (Build.VERSION.SDK_INT >= 33) {
                        ctx.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        ctx.registerReceiver(r, f)
                    }
                }
                if (p2p == null) {
                    val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                    p2p = m
                    channel = m?.initialize(ctx, Looper.getMainLooper(), null)
                }
                val m = p2p
                val ch = channel
                if (m != null && ch != null) {
                    m.cancelConnect(ch, noop)
                    m.removeGroup(ch, noop)
                }
            } catch (e: Exception) {
                log("direct: setup threw ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                ready.countDown()
            }
        }
        ready.await(3, TimeUnit.SECONDS)
        if (p2p == null || channel == null) return null
        nap(900)
        val cfg = try {
            val b = WifiP2pConfig.Builder().setNetworkName(c.ssid).setPassphrase(c.pass)
            if (c.owner.isNotEmpty()) b.setDeviceAddress(MacAddress.fromString(c.owner))
            b.build()
        } catch (e: Exception) {
            log("direct: bad config ${e.javaClass.simpleName} ${e.message}")
            return null
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var nextConnect = 0L
        var nextQuery = 0L
        while (!aborted() && SystemClock.elapsedRealtime() < deadline) {
            if (infoLatch.await(300, TimeUnit.MILLISECONDS)) break
            val now = SystemClock.elapsedRealtime()
            if (now >= nextConnect) {
                nextConnect = now + 8000
                main.post {
                    try {
                        val m = p2p
                        val ch = channel
                        if (m != null && ch != null) {
                            // scan first so the other phone is known to the system, then join its group
                            m.discoverPeers(ch, noop)
                            main.postDelayed({
                                try { m.connect(ch, cfg, noop) } catch (_: Exception) {}
                            }, 1200)
                        }
                    } catch (_: Exception) {}
                }
            }
            if (now >= nextQuery) {
                nextQuery = now + 1500
                queryInfo()
            }
        }
        val ip = ownerIp.get()
        log(if (ip != null) "direct: joined group, owner $ip" else "direct: could not join via P2P API")
        return ip
    }

    fun release() {
        try {
            val cb = specCb
            if (cb != null) cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
        specCb = null
        main.post {
            try {
                val r = rcv
                if (r != null) ctx.unregisterReceiver(r)
            } catch (_: Exception) {}
            rcv = null
            try {
                val m = p2p
                val ch = channel
                if (m != null && ch != null) {
                    m.cancelConnect(ch, noop)
                    m.removeGroup(ch, noop)
                }
            } catch (_: Exception) {}
            p2p = null
            channel = null
        }
    }
}
