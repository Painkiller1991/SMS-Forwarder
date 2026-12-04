package com.smsforwarder.app.net

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.smsforwarder.app.R
import com.smsforwarder.app.SmsForwarderApp
import com.smsforwarder.app.data.LastInboundStore
import com.smsforwarder.app.data.ListenFlag
import com.smsforwarder.app.data.SecretStore
import com.smsforwarder.app.debug.AgentDebugLog
import com.smsforwarder.app.ui.MainActivity
import com.smsforwarder.app.update.UpdateLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import java.net.BindException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * LAN listener with an always-visible ON/OFF foreground status notification.
 * VPN/Wi‑Fi transitions force a hard rebind so a dead socket is never kept after VPN drops.
 */
class ReceiveForegroundService : Service() {
    private var server: ReceiveServer? = null
    private var boundHost: String? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var vpnCallback: ConnectivityManager.NetworkCallback? = null
    /** Sticky requestNetwork hold so the system keeps Wi‑Fi for this app while Listen ON. */
    private var wifiHoldCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var sessionWakeLock: PowerManager.WakeLock? = null
    private var lastStatus: String = ""
    private var lastTitle: String = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private val listenMutex = Mutex()
    @Volatile private var pendingUpdateUi = false
    @Volatile private var pendingForceRebind = false
    @Volatile private var tearingDown = false
    /**
     * Self hairpin /health (null = unknown / no Wi‑Fi IP).
     * Not proof that a peer sender can connect — see [peerRecentlyHeard].
     */
    @Volatile private var lanReachable: Boolean? = null
    @Volatile private var lastBindElapsedMs: Long = 0L

    private val watchdog = object : Runnable {
        override fun run() {
            if (ListenFlag.read(this@ReceiveForegroundService)) {
                scope.launch {
                    // Soft ensure: LAN isServerAlive() failure triggers force rebind inside.
                    ensureListeningSafe(updateUi = true, forceRebind = false)
                    handler.post { updateListeningNotification(force = true) }
                }
            }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    private val debounceEnsure = Runnable {
        val ui = pendingUpdateUi
        val force = pendingForceRebind
        pendingUpdateUi = false
        pendingForceRebind = false
        if (ListenFlag.read(this@ReceiveForegroundService)) {
            scope.launch { ensureListeningSafe(updateUi = ui, forceRebind = force) }
        }
    }

    private val bindRetry = Runnable {
        if (ListenFlag.read(this@ReceiveForegroundService)) {
            scope.launch { ensureListeningSafe(updateUi = true, forceRebind = true) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val listenOn = ListenFlag.read(this)
        publishStatus(force = true)

        if (UpdateLock.isActive(this)) {
            tearDownFully()
            return START_NOT_STICKY
        }
        AgentDebugLog.log(
            hypothesisId = "H_ON",
            location = "ReceiveForegroundService.onStartCommand",
            message = "Service start command",
            data = mapOf(
                "action" to (intent?.action ?: "START"),
                "listenOn" to listenOn,
                "serverUp" to (server != null)
            ),
            runId = "listen-toggle"
        )
        when (intent?.action) {
            ACTION_TEARDOWN -> {
                tearDownFully()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                if (listenOn) {
                    beginListening(forceRebind = true)
                } else {
                    showOffStatus()
                }
                return START_STICKY
            }
            ACTION_FORCE_REBIND -> {
                if (listenOn) beginListening(forceRebind = true) else showOffStatus()
                return START_STICKY
            }
            ACTION_RADIO_POKE -> {
                if (listenOn) beginListening(forceRebind = false, radioPoke = true) else showOffStatus()
                return START_STICKY
            }
            ACTION_ENSURE -> {
                if (listenOn) beginListening(forceRebind = false) else showOffStatus()
                return START_STICKY
            }
            else -> {
                // Soft ensure by default — hard rebind only via ACTION_FORCE_REBIND / toggle.
                if (listenOn) beginListening(forceRebind = false) else showOffStatus()
            }
        }
        return START_STICKY
    }

    private fun beginListening(forceRebind: Boolean, radioPoke: Boolean = false) {
        publishStatus(force = true)
        acquireWifiLock()
        acquireMulticastLock()
        acquireSessionWakeLock()
        registerNetworkCallback()
        acquireWifiNetworkHold()
        LastInboundStore.seedIfMissing(this)
        KeepAliveScheduler.schedule(this)
        // Do not push the 12h alarm forward on every ENSURE — only arm if missing.
        IdleRebindScheduler.ensureScheduled(this)
        scope.launch {
            ensureListeningSafe(updateUi = true, forceRebind = forceRebind)
            if (radioPoke) pokeRadioKeepAlive()
        }
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    /** Port closed, but keep FGS so ON/OFF is always visible. */
    private fun showOffStatus() {
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(debounceEnsure)
        handler.removeCallbacks(bindRetry)
        pendingForceRebind = false
        pendingUpdateUi = false
        lanReachable = null
        KeepAliveScheduler.cancel(this)
        IdleRebindScheduler.cancel(this)
        unregisterNetworkCallbacks()
        releaseWifiNetworkHold()
        releaseWifiLock()
        releaseMulticastLock()
        releaseSessionWakeLock()
        scope.launch {
            listenMutex.withLock { stopLanServerQuiet() }
            handler.post { publishStatus(force = true) }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AgentDebugLog.log(
            hypothesisId = "H_SWIPE",
            location = "ReceiveForegroundService.onTaskRemoved",
            message = "UI swiped — keep :recv status + schedule watchdog",
            data = mapOf("serverUp" to (server != null), "listenOn" to ListenFlag.read(this)),
            runId = "lan-recv"
        )
        if (ListenFlag.read(this)) {
            acquireWifiLock()
            acquireMulticastLock()
            acquireSessionWakeLock()
            acquireWifiNetworkHold()
            KeepAliveScheduler.schedule(this)
            IdleRebindScheduler.ensureScheduled(this)
            ServiceWatchdog.scheduleSoon(this)
            // Soft ensure + radio poke — hard rebind while alive causes peer TCP gaps.
            scope.launch {
                ensureListeningSafe(updateUi = false, forceRebind = false)
                pokeRadioKeepAlive()
            }
        }
        publishStatus(force = true)
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Always bind all interfaces so a stale Wi‑Fi-IP socket is never the only listen path.
     * Notification still shows the current Wi‑Fi IP for humans / pairing.
     */
    private fun desiredBindHost(): String = ReceiveServer.BIND_ALL

    private fun statusTitle(): String =
        if (ListenFlag.read(this)) "Receive ON" else "Receive OFF"

    private fun listeningStatus(): String {
        if (!ListenFlag.read(this)) {
            return "Port closed — tap to open"
        }
        val ip = WifiIp.localIpv4(this)
            ?: if (isRealLanIp(boundHost)) boundHost!! else "no-wifi"
        val port = server?.listeningPort ?: ReceiveServer.DEFAULT_PORT
        val vpn = if (LanNetwork.vpnActive(this)) " (VPN)" else ""
        if (server == null) return "Starting… $ip:$port"
        // Hairpin self-/health ≠ peer reachability; only show LAN OK after recent inbound.
        val lan = when {
            peerRecentlyHeard() -> " · LAN OK"
            lanReachable == true -> " · Self OK"
            lanReachable == false -> " · recovering"
            else -> ""
        }
        return "Listening $ip:$port$vpn$lan"
    }

    private fun peerRecentlyHeard(): Boolean {
        val last = LastInboundStore.lastAt(this)
        if (last <= 0L || last == LastInboundStore.CORRUPT) return false
        if (System.currentTimeMillis() - last > PEER_OK_WINDOW_MS) return false
        // seedIfMissing writes "now" at listen ON — that is not a real peer hit.
        if (lastBindElapsedMs > 0L) {
            val bindWallMs =
                System.currentTimeMillis() - (SystemClock.elapsedRealtime() - lastBindElapsedMs)
            if (last <= bindWallMs + 2_000L) return false
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        // HIGH_PERF: LOW_LATENCY is inactive when screen off / app not foreground — the failure window.
        val mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        val pm = getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive == true
        runCatching {
            wifiLock = wm.createWifiLock(mode, "smsforwarder:lan_listen").apply {
                setReferenceCounted(false)
                acquire()
            }
            AgentDebugLog.log(
                hypothesisId = "LAN",
                location = "ReceiveForegroundService.acquireWifiLock",
                message = "Wi‑Fi lock acquired",
                data = mapOf("mode" to mode, "interactive" to interactive),
                runId = "lan-calm"
            )
        }.onFailure {
            Log.w(TAG, "Wi‑Fi lock acquire failed", it)
            wifiLock = null
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            wifiLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }.onFailure { Log.w(TAG, "Wi‑Fi lock release failed", it) }
        wifiLock = null
    }

    @Suppress("DEPRECATION")
    private fun acquireSessionWakeLock() {
        if (sessionWakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        runCatching {
            sessionWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "smsforwarder:lan_listen"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            AgentDebugLog.log(
                hypothesisId = "LAN",
                location = "ReceiveForegroundService.acquireSessionWakeLock",
                message = "Session wake lock acquired",
                data = mapOf("interactive" to pm.isInteractive),
                runId = "lan-calm"
            )
        }.onFailure {
            Log.w(TAG, "Session wake lock acquire failed", it)
            sessionWakeLock = null
        }
    }

    private fun releaseSessionWakeLock() {
        runCatching {
            sessionWakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }.onFailure { Log.w(TAG, "Session wake lock release failed", it) }
        sessionWakeLock = null
    }

    @Suppress("DEPRECATION")
    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        runCatching {
            multicastLock = wm.createMulticastLock("smsforwarder:lan_listen").apply {
                setReferenceCounted(false)
                acquire()
            }
            AgentDebugLog.log(
                hypothesisId = "LAN",
                location = "ReceiveForegroundService.acquireMulticastLock",
                message = "Multicast lock acquired",
                runId = "lan-calm"
            )
        }.onFailure {
            Log.w(TAG, "Multicast lock acquire failed", it)
            multicastLock = null
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }.onFailure { Log.w(TAG, "Multicast lock release failed", it) }
        multicastLock = null
    }

    /** Sticky requestNetwork(WIFI) — tells the system this app needs Wi‑Fi while listening. */
    private fun acquireWifiNetworkHold() {
        if (wifiHoldCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                AgentDebugLog.log(
                    hypothesisId = "LAN",
                    location = "ReceiveForegroundService.wifiHold",
                    message = "Wi‑Fi network hold available",
                    runId = "lan-calm"
                )
            }
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.requestNetwork(req, cb)
            wifiHoldCallback = cb
        }.onFailure {
            Log.w(TAG, "Wi‑Fi network hold request failed", it)
            wifiHoldCallback = null
        }
    }

    private fun releaseWifiNetworkHold() {
        val cm = getSystemService(ConnectivityManager::class.java)
        wifiHoldCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        wifiHoldCallback = null
    }

    /**
     * Outbound self-probe to kick STA power-save without tearing down the listen socket.
     * Force-rebinds only when loopback proves the process is dead (not on hairpin-only fail).
     */
    private suspend fun pokeRadioKeepAlive() {
        if (!ListenFlag.read(this)) return
        var loopbackOk = false
        var lanOk = false
        withBriefWake {
            val port = server?.listeningPort?.takeIf { it > 0 } ?: ReceiveServer.DEFAULT_PORT
            lanOk = probeHairpin(port)
            loopbackOk = probeHttpHealth("127.0.0.1", port, timeoutMs = 400)
            if (WifiIp.localIpv4(this) != null) {
                lanReachable = lanOk
            } else {
                lanReachable = if (loopbackOk) null else false
            }
            AgentDebugLog.log(
                hypothesisId = "LAN",
                location = "ReceiveForegroundService.pokeRadioKeepAlive",
                message = "Radio poke",
                data = mapOf(
                    "lanOk" to lanOk,
                    "loopbackOk" to loopbackOk,
                    "serverUp" to (server != null),
                    "lanReachable" to (lanReachable?.toString() ?: "null")
                ),
                runId = "lan-calm"
            )
        }
        // Hairpin fail alone must not tear down a healthy listen socket.
        if (server == null || !loopbackOk) {
            if (!withinBindGrace()) {
                ensureListeningSafe(updateUi = true, forceRebind = true)
            }
        }
        handler.post { updateListeningNotification(force = true) }
    }

    private fun publishStatus(force: Boolean = false) {
        val title = statusTitle()
        val status = listeningStatus()
        if (!force && title == lastTitle && status == lastStatus) return
        lastTitle = title
        lastStatus = status
        startForegroundNow(buildStatusNotification(title, status))
    }

    private fun updateListeningNotification(force: Boolean = false) {
        publishStatus(force)
    }

    private fun startForegroundNow(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun withBriefWake(block: () -> Unit) {
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsforwarder:lan_brief").apply {
            setReferenceCounted(false)
            acquire(30_000L)
        }
        try {
            block()
        } finally {
            runCatching { if (wl.isHeld) wl.release() }
        }
    }

    private fun scheduleEnsure(updateUi: Boolean, forceRebind: Boolean = false) {
        if (!ListenFlag.read(this)) return
        if (updateUi) pendingUpdateUi = true
        if (forceRebind) pendingForceRebind = true
        handler.removeCallbacks(debounceEnsure)
        handler.postDelayed(debounceEnsure, NETWORK_DEBOUNCE_MS)
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        if (wifiCallback == null) {
            val wifiCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scheduleEnsure(updateUi = true, forceRebind = true)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    scheduleEnsure(updateUi = true, forceRebind = false)
                }

                override fun onLost(network: Network) {
                    handler.post {
                        lastStatus = "Wi‑Fi lost — will resume on reconnect"
                        lastTitle = statusTitle()
                        startForegroundNow(buildStatusNotification(lastTitle, lastStatus))
                    }
                    scheduleEnsure(updateUi = true, forceRebind = true)
                }
            }
            wifiCallback = wifiCb
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            runCatching { cm.registerNetworkCallback(wifiReq, wifiCb) }
                .onFailure { Log.e(TAG, "Wi‑Fi callback register failed", it) }
        }
        if (vpnCallback == null) {
            val vpnCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scheduleEnsure(updateUi = true, forceRebind = true)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    // Soft ensure only — capability chatter must not flap the listen socket.
                    scheduleEnsure(updateUi = true, forceRebind = false)
                }

                override fun onLost(network: Network) {
                    // VPN dropped — hard rebind so we do not keep a dead socket on the same IP.
                    scheduleEnsure(updateUi = true, forceRebind = true)
                }
            }
            vpnCallback = vpnCb
            val vpnReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            runCatching { cm.registerNetworkCallback(vpnReq, vpnCb) }
                .onFailure { Log.e(TAG, "VPN callback register failed", it) }
        }
    }

    private fun unregisterNetworkCallbacks() {
        val cm = getSystemService(ConnectivityManager::class.java)
        wifiCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        vpnCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        wifiCallback = null
        vpnCallback = null
    }

    private fun stopLanServerQuiet() {
        val s = server
        server = null
        boundHost = null
        lanReachable = null
        if (s != null) {
            runCatching { s.closeAllConnections() }
            runCatching { s.stop() }
        }
    }

    private fun isAddrInUse(e: Throwable): Boolean {
        val msg = e.message.orEmpty()
        return e is BindException ||
            msg.contains("EADDRINUSE", ignoreCase = true) ||
            msg.contains("Address already in use", ignoreCase = true)
    }

    private fun isRealLanIp(host: String?): Boolean =
        !host.isNullOrBlank() && host != ReceiveServer.BIND_ALL

    private fun probeHttpHealth(host: String, port: Int, timeoutMs: Int = 800): Boolean {
        return runCatching {
            val url = URL("http://$host:$port/health")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                instanceFollowRedirects = false
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    /** GET /health via the Wi‑Fi/Ethernet [Network] socket factory (avoids default-route/VPN). */
    private fun probeLanHttp(port: Int): Boolean {
        val lanIp = WifiIp.localIpv4(this) ?: return false
        return runCatching {
            val client = LanNetwork.lanHttpClient(this, preferredPeerHost = lanIp)
                .newBuilder()
                .connectTimeout(800, TimeUnit.MILLISECONDS)
                .readTimeout(800, TimeUnit.MILLISECONDS)
                .callTimeout(1_200, TimeUnit.MILLISECONDS)
                .build()
            val request = Request.Builder().url("http://$lanIp:$port/health").get().build()
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun probeLanTcp(port: Int): Boolean {
        val path = LanNetwork.resolve(this) ?: return false
        return runCatching {
            Socket().use { sock ->
                path.network.bindSocket(sock)
                sock.connect(InetSocketAddress(path.ipv4, port), 800)
                true
            }
        }.getOrDefault(false)
    }

    /** Self-connect via Wi‑Fi IP / bound host — for notification only, not rebind decisions. */
    private fun probeHairpin(port: Int): Boolean {
        val lanIp = WifiIp.localIpv4(this)
        if (probeLanHttp(port) || probeLanTcp(port)) return true
        if (isRealLanIp(boundHost) && boundHost != lanIp &&
            probeHttpHealth(boundHost!!, port)
        ) {
            return true
        }
        return false
    }

    private fun withinBindGrace(): Boolean =
        lastBindElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - lastBindElapsedMs < BIND_GRACE_MS

    /**
     * Process-alive check for soft ensure / keep-alive.
     * Loopback OK ⇒ socket is accepting (do not tear down on OEM hairpin blocks).
     * Hairpin updates [lanReachable] for notification only.
     */
    private fun isServerAlive(): Boolean {
        val s = server ?: run {
            lanReachable = false
            return false
        }
        val port = s.listeningPort.takeIf { it > 0 } ?: ReceiveServer.DEFAULT_PORT
        val lanIp = WifiIp.localIpv4(this)
        val loopbackOk = probeHttpHealth("127.0.0.1", port, timeoutMs = 400)

        if (!lanIp.isNullOrBlank()) {
            val hairpinOk = probeHairpin(port)
            lanReachable = hairpinOk
            if (!hairpinOk) {
                AgentDebugLog.log(
                    hypothesisId = "RECV_CLOSED",
                    location = "ReceiveForegroundService.isServerAlive",
                    message = "LAN hairpin failed (loopback=$loopbackOk) — keep socket if loopback OK",
                    data = mapOf(
                        "lanIp" to lanIp,
                        "bound" to (boundHost ?: "none"),
                        "port" to port,
                        "loopbackOk" to loopbackOk
                    ),
                    runId = "lan-calm"
                )
            }
            return loopbackOk
        }

        // No Wi‑Fi IP — cannot prove peer reachability; keep socket if loopback answers.
        lanReachable = if (loopbackOk) null else false
        return loopbackOk
    }

    private suspend fun ensureListeningSafe(updateUi: Boolean, forceRebind: Boolean) {
        listenMutex.withLock {
            ensureListening(updateUi, forceRebind)
        }
    }

    private suspend fun startLanServer(updateUi: Boolean, forceRebind: Boolean) {
        val app = application as SmsForwarderApp
        val prefs = app.prefs
        if (!ListenFlag.read(this)) return
        val host = desiredBindHost()
        if (!forceRebind && server != null && boundHost == host && isServerAlive()) {
            if (updateUi) handler.post { updateListeningNotification(force = true) }
            return
        }
        if (server != null) {
            stopLanServerQuiet()
            delay(PORT_SETTLE_MS)
        }
        SecretStore.write(this, prefs.sharedSecret)
        var lastError: Exception? = null
        for (attempt in 0 until BIND_ATTEMPTS) {
            try {
                withBriefWake {
                    val receiveServer = ReceiveServer(
                        hostname = host,
                        port = ReceiveServer.DEFAULT_PORT,
                        sharedSecretProvider = {
                            SecretStore.read(this) ?: prefs.sharedSecret
                        },
                        onSms = { sender, body, timestamp, msgId, quiet, test ->
                            handleIncoming(app, sender, body, timestamp, msgId, quiet, test)
                        }
                    )
                    receiveServer.startListening()
                    server = receiveServer
                    boundHost = host
                    lastBindElapsedMs = SystemClock.elapsedRealtime()
                }
                // Confirm peer-visible path immediately (updates lanReachable for notification).
                val alive = isServerAlive()
                AgentDebugLog.log(
                    hypothesisId = "LAN",
                    location = "ReceiveForegroundService.startLanServer",
                    message = "LAN server listening",
                    data = mapOf(
                        "bind" to host,
                        "wifiIp" to (WifiIp.localIpv4(this) ?: "?"),
                        "vpn" to LanNetwork.vpnActive(this),
                        "port" to (server?.listeningPort ?: -1),
                        "attempt" to (attempt + 1),
                        "force" to forceRebind,
                        "lanOk" to alive
                    ),
                    runId = "lan-calm"
                )
                handler.removeCallbacks(bindRetry)
                if (updateUi) handler.post { updateListeningNotification(force = true) }
                return
            } catch (e: Exception) {
                lastError = e
                stopLanServerQuiet()
                if (isAddrInUse(e) && attempt < BIND_ATTEMPTS - 1) {
                    Log.w(TAG, "Bind EADDRINUSE — retry ${attempt + 1}", e)
                    delay(BIND_RETRY_MS)
                } else if (!isAddrInUse(e)) {
                    break
                }
            }
        }
        Log.e(TAG, "LAN server start failed", lastError)
        handler.post {
            lastTitle = "Receive ON"
            lastStatus = "FAILED: ${lastError?.message}"
            startForegroundNow(buildStatusNotification(lastTitle, lastStatus))
        }
        handler.removeCallbacks(bindRetry)
        handler.postDelayed(bindRetry, BIND_FAIL_RETRY_MS)
    }

    private suspend fun ensureListening(updateUi: Boolean, forceRebind: Boolean) {
        if (!ListenFlag.read(this)) return
        val host = desiredBindHost()

        if (forceRebind) {
            val aliveNow = server != null && isServerAlive()
            val sinceBind = SystemClock.elapsedRealtime() - lastBindElapsedMs
            // Collapse stacked swipe/watchdog/resume force storms while socket is healthy.
            if (aliveNow && sinceBind < FORCE_REBIND_DEBOUNCE_MS) {
                AgentDebugLog.log(
                    hypothesisId = "RECV_FORCE",
                    location = "ReceiveForegroundService.ensureListening",
                    message = "Force rebind debounced",
                    data = mapOf("sinceBindMs" to sinceBind),
                    runId = "lan-calm"
                )
                if (updateUi) handler.post { updateListeningNotification(force = false) }
                return
            }
            AgentDebugLog.log(
                hypothesisId = "RECV_FORCE",
                location = "ReceiveForegroundService.ensureListening",
                message = "Force rebind",
                data = mapOf(
                    "was" to (boundHost ?: "none"),
                    "want" to host,
                    "vpn" to LanNetwork.vpnActive(this),
                    "alive" to aliveNow
                ),
                runId = "lan-calm"
            )
            startLanServer(updateUi = true, forceRebind = true)
            return
        }

        if (server != null && boundHost == host) {
            if (isServerAlive()) {
                // Refresh only when hairpin looks bad and no recent peer (quiet + healthy = keep).
                val idleMs = SystemClock.elapsedRealtime() - lastBindElapsedMs
                if (idleMs >= IDLE_FORCE_REBIND_MS &&
                    !peerRecentlyHeard() &&
                    lanReachable != true
                ) {
                    AgentDebugLog.log(
                        hypothesisId = "RECV_FORCE",
                        location = "ReceiveForegroundService.ensureListening",
                        message = "Idle force rebind (hairpin bad, no recent peer)",
                        data = mapOf(
                            "idleMs" to idleMs,
                            "lanReachable" to (lanReachable?.toString() ?: "null")
                        ),
                        runId = "lan-calm"
                    )
                    startLanServer(updateUi = true, forceRebind = true)
                    return
                }
                if (updateUi) handler.post { updateListeningNotification(force = false) }
                return
            }
            // Same host but loopback dead — rebind, unless still within post-bind grace.
            if (withinBindGrace()) {
                AgentDebugLog.log(
                    hypothesisId = "RECV_FORCE",
                    location = "ReceiveForegroundService.ensureListening",
                    message = "Dead-socket rebind skipped (bind grace)",
                    data = mapOf(
                        "sinceBindMs" to (SystemClock.elapsedRealtime() - lastBindElapsedMs)
                    ),
                    runId = "lan-calm"
                )
                if (updateUi) handler.post { updateListeningNotification(force = false) }
                return
            }
            startLanServer(updateUi = true, forceRebind = true)
            return
        }

        // Anti-flap: keep a live LAN bind when resolve briefly returns null → 0.0.0.0
        // (and VPN is not forcing BIND_ALL).
        if (server != null &&
            isRealLanIp(boundHost) &&
            host == ReceiveServer.BIND_ALL &&
            !LanNetwork.vpnActive(this) &&
            isServerAlive()
        ) {
            if (updateUi) handler.post { updateListeningNotification(force = false) }
            return
        }

        AgentDebugLog.log(
            hypothesisId = "RECV_CLOSED",
            location = "ReceiveForegroundService.ensureListening",
            message = if (server == null) "Socket missing — start" else "Bind host changed — rebind",
            data = mapOf(
                "was" to (boundHost ?: "none"),
                "want" to host,
                "vpn" to LanNetwork.vpnActive(this)
            ),
            runId = "lan-calm"
        )
        startLanServer(updateUi = true, forceRebind = false)
    }

    private fun handleIncoming(
        app: SmsForwarderApp,
        sender: String,
        body: String,
        timestamp: Long,
        msgId: String?,
        quiet: Boolean,
        test: Boolean
    ): String {
        var status = "stored"
        withBriefWake {
            status = IncomingSms.acceptBlocking(
                app, sender, body, timestamp, msgId, quiet = quiet, test = test
            )
            handler.post { updateListeningNotification(force = true) }
        }
        return status
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildStatusNotification(title: String, status: String): Notification {
        return NotificationCompat.Builder(this, SmsForwarderApp.CHANNEL_RECEIVE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun tearDownFully() {
        tearingDown = true
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(debounceEnsure)
        handler.removeCallbacks(bindRetry)
        KeepAliveScheduler.cancel(this)
        IdleRebindScheduler.cancel(this)
        unregisterNetworkCallbacks()
        releaseWifiNetworkHold()
        releaseWifiLock()
        releaseMulticastLock()
        releaseSessionWakeLock()
        runBlocking {
            listenMutex.withLock { stopLanServerQuiet() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(debounceEnsure)
        handler.removeCallbacks(bindRetry)
        unregisterNetworkCallbacks()
        releaseWifiNetworkHold()
        releaseWifiLock()
        releaseMulticastLock()
        releaseSessionWakeLock()
        runBlocking {
            listenMutex.withLock { stopLanServerQuiet() }
        }
        scope.cancel()
        val app = applicationContext as? SmsForwarderApp
        if (!tearingDown &&
            app != null &&
            app.prefs.role == com.smsforwarder.app.data.AppRole.RECEIVER
        ) {
            if (ListenFlag.read(applicationContext)) {
                KeepAliveScheduler.schedule(applicationContext)
                IdleRebindScheduler.ensureScheduled(applicationContext)
            }
            ensure(applicationContext)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ReceiveService"
        private const val NOTIFICATION_ID = 42
        /** LAN self-heal interval — do not wait for UI resume to recover a dead listen path. */
        private const val WATCHDOG_MS = 75_000L
        /** Soft ensure: force rebind when socket has been up this long without peer inbound. */
        private const val IDLE_FORCE_REBIND_MS = 3 * 60_000L
        /** Collapse stacked hard rebinds while the listen socket is still healthy. */
        private const val FORCE_REBIND_DEBOUNCE_MS = 5_000L
        /** Notification "LAN OK" only after a peer hit within this window. */
        private const val PEER_OK_WINDOW_MS = 5 * 60_000L
        private const val BIND_GRACE_MS = 8_000L
        private const val NETWORK_DEBOUNCE_MS = 400L
        private const val PORT_SETTLE_MS = 700L
        private const val BIND_ATTEMPTS = 6
        private const val BIND_RETRY_MS = 400L
        private const val BIND_FAIL_RETRY_MS = 2_000L
        const val ACTION_STOP = "com.smsforwarder.app.STOP_RECEIVE"
        const val ACTION_ENSURE = "com.smsforwarder.app.ENSURE_RECEIVE"
        const val ACTION_FORCE_REBIND = "com.smsforwarder.app.FORCE_REBIND_RECEIVE"
        const val ACTION_RADIO_POKE = "com.smsforwarder.app.RADIO_POKE_RECEIVE"
        const val ACTION_TEARDOWN = "com.smsforwarder.app.TEARDOWN_RECEIVE"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply {
                    action = ACTION_FORCE_REBIND
                }
            )
        }

        fun ensure(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply {
                    action = ACTION_ENSURE
                }
            )
        }

        /** Hard stop + rebind listen (VPN recovery / Restart listen). */
        fun forceRebind(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply {
                    action = ACTION_FORCE_REBIND
                }
            )
        }

        /**
         * Soft ensure + outbound self-probe to keep STA out of power-save.
         * Does not tear down a healthy listen socket.
         */
        fun radioPoke(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply {
                    action = ACTION_RADIO_POKE
                }
            )
        }

        /** Listen OFF — keep ongoing Receive OFF notification. */
        fun stop(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply { action = ACTION_STOP }
            )
        }

        /** Leave receiver role — remove status notification entirely. */
        fun teardown(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiveForegroundService::class.java).apply {
                    action = ACTION_TEARDOWN
                }
            )
        }
    }
}
