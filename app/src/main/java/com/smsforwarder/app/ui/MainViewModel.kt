package com.smsforwarder.app.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.smsforwarder.app.SmsForwarderApp
import com.smsforwarder.app.data.AppRole
import com.smsforwarder.app.data.DayBoundary
import com.smsforwarder.app.data.EndpointDeliveryStatus
import com.smsforwarder.app.data.MessageEntity
import com.smsforwarder.app.data.OutboxPendingMirror
import com.smsforwarder.app.data.ReceiverEndpoint
import com.smsforwarder.app.data.ThemeMode
import com.smsforwarder.app.debug.AgentDebugLog
import com.smsforwarder.app.net.FanoutResult
import com.smsforwarder.app.net.ForwardClient
import com.smsforwarder.app.net.IncomingSms
import com.smsforwarder.app.net.IdleRebindScheduler
import com.smsforwarder.app.net.KeepAliveScheduler
import com.smsforwarder.app.net.LanNetwork
import com.smsforwarder.app.net.LocalOnlyHotspotController
import com.smsforwarder.app.net.ReceiveForegroundService
import com.smsforwarder.app.net.ReceiveServer
import com.smsforwarder.app.net.SenderKeepAliveService
import com.smsforwarder.app.net.SmsForwardService
import com.smsforwarder.app.net.WifiIp
import com.smsforwarder.app.pairing.PairingInfo
import com.smsforwarder.app.update.UpdateLock
import com.smsforwarder.app.widget.StatusWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiState(
    val role: AppRole = AppRole.NONE,
    val senderEnabled: Boolean = false,
    val receiveEnabled: Boolean = false,
    /** At least one enabled endpoint saved. */
    val paired: Boolean = false,
    /** Live /health: any enabled endpoint reachable (must match [endpointStatus]). */
    val reachable: Boolean = false,
    val reachableCount: Int = 0,
    val endpointCount: Int = 0,
    val pairCheckInProgress: Boolean = false,
    val sharedSecret: String = "",
    /** Receiver Extra Secret (never in QR). */
    val extraSecret: String = "",
    /** Default Extra Secret for newly paired sender endpoints. */
    val defaultExtraSecret: String = "",
    val receiverHost: String = "",
    val receiverPort: Int = ReceiveServer.DEFAULT_PORT,
    val endpoints: List<ReceiverEndpoint> = emptyList(),
    val endpointStatus: Map<String, EndpointDeliveryStatus> = emptyMap(),
    val pendingByEndpoint: Map<String, Int> = emptyMap(),
    val pairingPayload: String = "",
    val localIp: String = "",
    val vpnActive: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val inboxMessages: List<MessageEntity> = emptyList(),
    val historyMessages: List<MessageEntity> = emptyList(),
    /** Sender outbox rows still waiting for ACK. */
    val pendingSyncCount: Int = 0,
    val batteryBannerSnoozed: Boolean = false,
    val hotspotActive: Boolean = false,
    val hotspotSsid: String = "",
    val hotspotPassword: String = "",
    val hotspotError: String? = null,
    /** True when local IP looks like a phone Soft AP / hotspot LAN. */
    val onHotspotLan: Boolean = false
) {
    /** Chip counts must follow per-row [endpointStatus], never diverge. */
    fun withSyncedReachability(): UiState {
        val enabled = endpoints.filter { it.enabled }
        val ok = enabled.count { endpointStatus[it.id]?.reachable == true }
        return copy(
            reachable = ok > 0,
            reachableCount = ok,
            endpointCount = enabled.size
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SmsForwarderApp
    private val prefs = app.prefs
    private var pairVerifyJob: Job? = null
    private val pairVerifyGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val dayStartFlow = MutableStateFlow(DayBoundary.startOfTodayMillis())
    private val hotspot = LocalOnlyHotspotController(application)
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var outboxReceiver: BroadcastReceiver? = null

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        registerWifiIdentityCallback()
        registerOutboxChangedReceiver()
        prefs.stripAllExtraSecrets()
        UpdateLock.clearIfSatisfied(prefs)
        if (UpdateLock.isActive(prefs)) {
            UpdateLock.engage(application, prefs, prefs.updateLockedVersionCode)
        }
        refreshFromPrefs()
        viewModelScope.launch(Dispatchers.IO) {
            app.database.outboxDao().clearPendingExtraSecrets()
        }
        if (!UpdateLock.isActive(prefs)) {
            if (prefs.role == AppRole.RECEIVER) {
                if (prefs.receiveEnabled) {
                    ReceiveForegroundService.forceRebind(application)
                    IdleRebindScheduler.ensureScheduled(application)
                } else {
                    ReceiveForegroundService.ensure(application)
                }
            }
            if (prefs.role == AppRole.SENDER && prefs.senderEnabled && prefs.endpointConfigured) {
                startSenderKeepAlive()
            }
            if (prefs.role == AppRole.SENDER) {
                verifySenderPairing()
            }
        }
        viewModelScope.launch {
            dayStartFlow.flatMapLatest { dayStart ->
                val dao = app.database.messageDao()
                combine(
                    dao.observeInbox(dayStart),
                    dao.observeHistory(dayStart)
                ) { inbox, history -> inbox to history }
            }.collect { (inbox, history) ->
                _state.update {
                    it.copy(inboxMessages = inbox, historyMessages = history)
                }
            }
        }
        viewModelScope.launch {
            app.database.outboxDao().observePendingCount().collect { count ->
                _state.update { it.copy(pendingSyncCount = count) }
                StatusWidgetProvider.requestUpdate(getApplication())
            }
        }
        viewModelScope.launch {
            app.database.outboxDao().observePendingCountsByEndpoint().collect { rows ->
                val map = rows.associate { it.endpointId to it.cnt }
                _state.update { state ->
                    val status = state.endpointStatus.toMutableMap()
                    for ((id, cnt) in map) {
                        val prev = status[id] ?: EndpointDeliveryStatus(id)
                        status[id] = prev.copy(pendingCount = cnt)
                    }
                    // Zero out endpoints no longer pending
                    for (id in status.keys.toList()) {
                        if (id !in map) {
                            status[id] = status[id]!!.copy(pendingCount = 0)
                        }
                    }
                    state.copy(pendingByEndpoint = map, endpointStatus = status)
                        .withSyncedReachability()
                }
            }
        }
    }

    fun drainOutbox(context: Context) {
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H4",
            location = "MainViewModel.drainOutbox",
            message = "Manual Sync tapped",
            data = mapOf(
                "pendingUi" to _state.value.pendingSyncCount,
                "liveHost" to (prefs.enabledEndpoints().firstOrNull()?.host ?: "none")
            ),
            runId = "drain-debug"
        )
        // #endregion
        SmsForwardService.drain(context.applicationContext)
        viewModelScope.launch {
            kotlinx.coroutines.delay(800)
            refreshPendingCountFromDb()
        }
    }

    /** Drop stuck pending rows (e.g. after re-pair when messages already arrived). */
    fun discardPendingSync() {
        viewModelScope.launch(Dispatchers.IO) {
            val n = app.database.outboxDao().deleteAllPending()
            OutboxPendingMirror.write(getApplication(), 0)
            // #region agent log
            AgentDebugLog.log(
                hypothesisId = "H15",
                location = "MainViewModel.discardPendingSync",
                message = "Discarded pending outbox",
                data = mapOf("deleted" to n),
                runId = "drain-debug"
            )
            // #endregion
            refreshPendingCountFromDb()
            StatusWidgetProvider.requestUpdate(getApplication())
        }
    }

    private suspend fun refreshPendingCountFromDb() {
        val count = withContext(Dispatchers.IO) {
            val fromDb = app.database.outboxDao().pendingCount()
            val fromMirror = OutboxPendingMirror.read(getApplication())
            // Prefer mirror when :send already cleared and UI Room cache is stale.
            when {
                fromMirror != null && fromMirror == 0 && fromDb > 0 -> fromMirror
                fromMirror != null && fromMirror < fromDb -> fromMirror
                else -> fromDb
            }.also { OutboxPendingMirror.write(getApplication(), it) }
        }
        _state.update { state ->
            val status = state.endpointStatus.mapValues { (_, s) ->
                // Clear pending counts only — keep lastError while unreachable.
                if (count == 0) s.copy(pendingCount = 0) else s
            }
            state.copy(pendingSyncCount = count, endpointStatus = status)
                .withSyncedReachability()
        }
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H15",
            location = "MainViewModel.refreshPendingCountFromDb",
            message = "Pending count refreshed",
            data = mapOf("pendingUi" to count),
            runId = "drain-debug"
        )
        // #endregion
    }

    private fun registerOutboxChangedReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != SmsForwardService.ACTION_OUTBOX_CHANGED) return
                viewModelScope.launch {
                    refreshPendingCountFromDb()
                    // Re-check LAN so chip/row match after catch-up.
                    if (prefs.role == AppRole.SENDER) verifySenderPairing()
                }
            }
        }
        outboxReceiver = receiver
        val filter = IntentFilter(SmsForwardService.ACTION_OUTBOX_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getApplication<Application>().registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            getApplication<Application>().registerReceiver(receiver, filter)
        }
    }

    fun refreshDayBoundary() {
        dayStartFlow.value = DayBoundary.startOfTodayMillis()
    }

    fun onForceUpdateLocked() {
        refreshFromPrefs()
    }

    fun refreshFromPrefs() {
        val ctx = getApplication<Application>()
        // Push UI-process secrets to files so :send outbox drain matches Test.
        prefs.rewriteCrossProcessStoresFromUi()
        val ip = WifiIp.localIpv4(ctx).orEmpty()
        val payload = if (ip.isNotBlank()) prefs.pairingPayload(ip) else ""
        val eps = prefs.endpoints
        val enabled = prefs.enabledEndpoints()
        _state.update {
            it.copy(
                role = prefs.role,
                senderEnabled = prefs.senderEnabled,
                receiveEnabled = prefs.receiveEnabled,
                paired = prefs.endpointConfigured,
                sharedSecret = prefs.sharedSecret,
                extraSecret = prefs.extraSecret,
                defaultExtraSecret = prefs.defaultExtraSecret,
                receiverHost = prefs.receiverHost,
                receiverPort = prefs.receiverPort,
                endpoints = eps,
                endpointCount = enabled.size,
                pairingPayload = payload,
                localIp = ip,
                vpnActive = LanNetwork.vpnActive(ctx),
                themeMode = prefs.themeMode,
                batteryBannerSnoozed = prefs.isBatteryBannerSnoozed(),
                hotspotActive = hotspot.active,
                hotspotSsid = hotspot.ssid,
                hotspotPassword = hotspot.password,
                hotspotError = hotspot.lastError,
                onHotspotLan = LanNetwork.isLikelyHotspotSubnet(ip) ||
                    (ip.isNotBlank() && LanNetwork.isPrivateLanIpv4(ip) && hotspot.active)
            )
        }
    }

    fun publishHotspotState() {
        _state.update {
            it.copy(
                hotspotActive = hotspot.active,
                hotspotSsid = hotspot.ssid,
                hotspotPassword = hotspot.password,
                hotspotError = hotspot.lastError
            )
        }
        refreshFromPrefs()
    }

    fun startLocalHotspot() {
        hotspot.start { publishHotspotState() }
    }

    fun stopLocalHotspot() {
        hotspot.stop { publishHotspotState() }
    }

    fun openSystemHotspotSettings(context: Context) {
        hotspot.openSystemHotspotSettings(context)
    }

    fun setReceiverExtraSecret(extra: String, confirm: String): String? {
        val e = extra.trim()
        val c = confirm.trim()
        if (e.isEmpty()) {
            // Legacy blank allowed for old peers
            prefs.extraSecret = ""
            refreshFromPrefs()
            if (prefs.receiveEnabled) {
                ReceiveForegroundService.ensure(getApplication())
            }
            return null
        }
        if (e.length < ReceiverEndpoint.MIN_EXTRA_SECRET_LEN) {
            return "Extra Secret must be at least ${ReceiverEndpoint.MIN_EXTRA_SECRET_LEN} characters"
        }
        if (e != c) return "Extra Secret confirmation does not match"
        prefs.extraSecret = e
        refreshFromPrefs()
        if (prefs.receiveEnabled) {
            ReceiveForegroundService.ensure(getApplication())
        }
        return null
    }

    fun setDefaultExtraSecret(extra: String, confirm: String): String? {
        val e = extra.trim()
        val c = confirm.trim()
        if (e.isEmpty()) {
            prefs.defaultExtraSecret = ""
            refreshFromPrefs()
            return null
        }
        if (e.length < ReceiverEndpoint.MIN_EXTRA_SECRET_LEN) {
            return "Extra Secret must be at least ${ReceiverEndpoint.MIN_EXTRA_SECRET_LEN} characters"
        }
        if (e != c) return "Extra Secret confirmation does not match"
        prefs.defaultExtraSecret = e
        refreshFromPrefs()
        return null
    }

    fun setEndpointExtraSecret(id: String, extra: String, confirm: String): String? {
        val e = extra.trim()
        val c = confirm.trim()
        if (e.isNotEmpty()) {
            if (e.length < ReceiverEndpoint.MIN_EXTRA_SECRET_LEN) {
                return "Extra Secret must be at least ${ReceiverEndpoint.MIN_EXTRA_SECRET_LEN} characters"
            }
            if (e != c) return "Extra Secret confirmation does not match"
        }
        val err = prefs.setEndpointExtraSecret(id, e)
        if (err != null) return err
        refreshFromPrefs()
        // Outbox must pick up blank/new Extra Secret in :send process.
        if (prefs.senderEnabled) {
            SmsForwardService.drain(getApplication())
        }
        return null
    }

    /** Drop Extra Secret on every sender endpoint + default — QR secret only (legacy). */
    fun clearAllExtraSecretsToLegacy() {
        prefs.endpoints.forEach { prefs.setEndpointExtraSecret(it.id, "") }
        prefs.defaultExtraSecret = ""
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "LEGACY",
            location = "MainViewModel.clearAllExtraSecretsToLegacy",
            message = "Cleared Extra Secrets → QR-only",
            data = mapOf("endpoints" to prefs.endpoints.size),
            runId = "extra-clear"
        )
        // #endregion
        refreshFromPrefs()
        if (prefs.senderEnabled) {
            SmsForwardService.drain(getApplication())
        }
    }

    /** Receiver: QR-only decrypt (must match sender after clear). */
    fun clearReceiverExtraSecretToLegacy() {
        prefs.extraSecret = ""
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "LEGACY",
            location = "MainViewModel.clearReceiverExtraSecretToLegacy",
            message = "Receiver Extra Secret cleared → QR-only",
            runId = "extra-clear"
        )
        // #endregion
        refreshFromPrefs()
        if (prefs.receiveEnabled) {
            ReceiveForegroundService.ensure(getApplication())
        }
    }

    fun snoozeBatteryBanner() {
        prefs.snoozeBatteryBanner(7)
        refreshFromPrefs()
    }

    fun verifySenderPairing(onDone: ((ok: Boolean, detail: String) -> Unit)? = null) {
        if (prefs.role != AppRole.SENDER) {
            onDone?.invoke(false, "Not in send mode")
            return
        }
        val enabled = prefs.enabledEndpoints()
        if (enabled.isEmpty()) {
            _state.update {
                it.copy(
                    pairCheckInProgress = false,
                    reachable = false,
                    reachableCount = 0,
                    paired = false,
                    endpointCount = 0
                )
            }
            onDone?.invoke(false, "Add a receiver (scan QR or enter IP)")
            return
        }
        pairVerifyJob?.cancel()
        val gen = pairVerifyGen.incrementAndGet()
        pairVerifyJob = viewModelScope.launch {
            _state.update { it.copy(pairCheckInProgress = true) }
            val ctx = getApplication<Application>()
            val (result, statusMap) = withContext(Dispatchers.IO) {
                val failures = mutableSetOf<String>()
                var ok = 0
                val status = mutableMapOf<String, EndpointDeliveryStatus>()
                val dao = app.database.outboxDao()
                val pendingById = dao.pendingCountsByEndpoint()
                    .associate { it.endpointId to it.cnt }
                for (ep in enabled) {
                    val reachable = ForwardClient.health(ctx, ep.host, ep.port).isSuccess
                    if (reachable) {
                        ok++
                        // Don't keep flashing an old timeout once /health is green.
                        dao.clearPendingErrorsForEndpoint(ep.id)
                    } else {
                        failures.add(ep.displayName)
                    }
                    val pending = pendingById[ep.id] ?: 0
                    val errRow = if (reachable) null else dao.latestErrorForEndpoint(ep.id)
                    val syncedAt = dao.lastSyncedAt(ep.id)
                    status[ep.id] = EndpointDeliveryStatus(
                        endpointId = ep.id,
                        reachable = reachable,
                        pendingCount = pending,
                        lastError = errRow?.lastError,
                        lastSyncedAt = syncedAt
                    )
                }
                FanoutResult(ok, enabled.size, failures.toList()) to status
            }
            // Drop stale results if a newer verify started.
            if (gen != pairVerifyGen.get()) return@launch
            _state.update {
                it.copy(
                    pairCheckInProgress = false,
                    paired = prefs.endpointConfigured,
                    endpointStatus = statusMap
                ).withSyncedReachability()
            }
            onDone?.invoke(
                result.anyOk,
                if (result.anyOk) {
                    "Reachable ${result.ok}/${result.total}"
                } else {
                    "Unreachable — ${result.failures.joinToString()}"
                }
            )
        }
    }

    private fun startSenderKeepAlive() {
        val ctx = getApplication<Application>()
        SenderKeepAliveService.start(ctx)
        KeepAliveScheduler.schedule(ctx)
    }

    private fun stopSenderKeepAlive() {
        val ctx = getApplication<Application>()
        SenderKeepAliveService.stop(ctx)
        KeepAliveScheduler.cancel(ctx)
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.themeMode = mode
        refreshFromPrefs()
    }

    fun refreshPairingQr() {
        prefs.paired = true
        refreshFromPrefs()
    }

    /** Call when Wi‑Fi / hotspot membership may have changed (receiver IP in QR). */
    fun refreshNetworkIdentity() {
        refreshFromPrefs()
        if (prefs.role == AppRole.SENDER && prefs.endpointConfigured) {
            verifySenderPairing()
        }
    }

    private fun registerWifiIdentityCallback() {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refreshNetworkIdentity()
            }

            override fun onLost(network: Network) {
                refreshNetworkIdentity()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refreshNetworkIdentity()
            }
        }
        wifiNetworkCallback = cb
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    override fun onCleared() {
        hotspot.stop {}
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        wifiNetworkCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        wifiNetworkCallback = null
        outboxReceiver?.let { runCatching { getApplication<Application>().unregisterReceiver(it) } }
        outboxReceiver = null
        super.onCleared()
    }

    fun setRole(role: AppRole) {
        val ctx = getApplication<Application>()
        if (role != AppRole.RECEIVER && prefs.role == AppRole.RECEIVER) {
            prefs.receiveEnabled = false
            KeepAliveScheduler.cancel(ctx)
            IdleRebindScheduler.cancel(ctx)
            ReceiveForegroundService.teardown(ctx)
        }
        if (role != AppRole.SENDER) {
            if (prefs.senderEnabled) stopSenderKeepAlive()
            prefs.senderEnabled = false
            hotspot.stop { publishHotspotState() }
        }
        prefs.role = role
        if (role == AppRole.RECEIVER) {
            prefs.paired = true
            // Always show Receive ON/OFF status notification in receiver role.
            ReceiveForegroundService.ensure(ctx)
            refreshFromPrefs()
        } else if (role == AppRole.SENDER) {
            refreshFromPrefs()
            if (prefs.senderEnabled && prefs.endpointConfigured) {
                startSenderKeepAlive()
            }
            verifySenderPairing()
        } else {
            refreshFromPrefs()
        }
    }

    fun setSenderEnabled(enabled: Boolean) {
        if (enabled && UpdateLock.isActive(prefs)) {
            refreshFromPrefs()
            return
        }
        prefs.senderEnabled = enabled
        if (enabled && prefs.endpointConfigured) {
            startSenderKeepAlive()
        } else {
            stopSenderKeepAlive()
        }
        refreshFromPrefs()
        if (enabled) verifySenderPairing()
    }

    fun setReceiveEnabled(context: Context, enabled: Boolean): String? {
        if (enabled && UpdateLock.isActive(prefs)) {
            refreshFromPrefs()
            return "Update required before listening"
        }
        prefs.receiveEnabled = enabled
        AgentDebugLog.log(
            hypothesisId = "H_ON",
            location = "MainViewModel.setReceiveEnabled",
            message = "Listening port toggled",
            data = mapOf("enabled" to enabled),
            runId = "listen-toggle"
        )
        if (enabled) {
            prefs.paired = true
            // Resurface battery banner — unrestricted is required for background LAN.
            prefs.batteryBannerSnoozeUntil = 0L
            // Hard rebind so VPN off → toggle ON recovers without force-close.
            ReceiveForegroundService.forceRebind(context)
            KeepAliveScheduler.schedule(context)
            // Fresh 12h window when user turns Receive ON.
            IdleRebindScheduler.scheduleNext(context)
        } else {
            KeepAliveScheduler.cancel(context)
            IdleRebindScheduler.cancel(context)
            // Keep FGS with Receive OFF status — do not remove the notification.
            ReceiveForegroundService.stop(context)
        }
        refreshFromPrefs()
        StatusWidgetProvider.requestUpdate(getApplication())
        return null
    }

    /** Restart LAN listen after VPN / bind failure without toggling OFF. */
    fun restartListen(context: Context): String? {
        if (UpdateLock.isActive(prefs)) {
            refreshFromPrefs()
            return "Update required before listening"
        }
        if (!prefs.receiveEnabled) {
            return setReceiveEnabled(context, true)
        }
        ReceiveForegroundService.forceRebind(context)
        KeepAliveScheduler.schedule(context)
        IdleRebindScheduler.ensureScheduled(context)
        refreshFromPrefs()
        return null
    }

    fun applyPairing(
        info: PairingInfo,
        extraSecret: String? = null,
        onVerified: ((ok: Boolean, detail: String) -> Unit)? = null
    ) {
        val err = prefs.upsertEndpoint(
            info.secret,
            info.host,
            info.port,
            extraSecret = extraSecret
        )
        refreshFromPrefs()
        if (err != null) {
            onVerified?.invoke(false, err)
            return
        }
        if (prefs.senderEnabled) startSenderKeepAlive()
        verifySenderPairing(onVerified)
    }

    fun saveManualEndpoint(
        host: String,
        portText: String,
        secret: String,
        extraSecret: String = "",
        onVerified: ((ok: Boolean, detail: String) -> Unit)? = null
    ): String? {
        val h = host.trim()
        val s = secret.trim()
        val p = portText.trim().toIntOrNull() ?: return "Port must be a number (e.g. 18765)"
        if (h.isBlank()) return "Enter receiver IP (shown on receiver phone)"
        if (s.length < 16) return "Secret too short — copy from receiver or scan QR"
        if (p !in 1..65535) return "Port out of range"
        val extra = extraSecret.trim()
        if (extra.isNotEmpty() && extra.length < ReceiverEndpoint.MIN_EXTRA_SECRET_LEN) {
            return "Extra Secret must be at least ${ReceiverEndpoint.MIN_EXTRA_SECRET_LEN} characters"
        }
        val err = prefs.upsertEndpoint(s, h, p, extraSecret = extra)
        if (err != null) return err
        refreshFromPrefs()
        if (prefs.senderEnabled) startSenderKeepAlive()
        verifySenderPairing(onVerified)
        return null
    }

    fun removeEndpoint(id: String) {
        prefs.removeEndpoint(id)
        refreshFromPrefs()
        if (!prefs.endpointConfigured && prefs.senderEnabled) {
            stopSenderKeepAlive()
            prefs.senderEnabled = false
            refreshFromPrefs()
        } else {
            verifySenderPairing()
        }
    }

    fun setEndpointEnabled(id: String, enabled: Boolean) {
        prefs.setEndpointEnabled(id, enabled)
        refreshFromPrefs()
        if (!prefs.endpointConfigured && prefs.senderEnabled) {
            stopSenderKeepAlive()
            prefs.senderEnabled = false
            refreshFromPrefs()
        } else if (prefs.senderEnabled && prefs.endpointConfigured) {
            startSenderKeepAlive()
            verifySenderPairing()
        }
    }

    fun clearInbox() {
        viewModelScope.launch {
            app.database.messageDao()
                .clearTodayUnpinned(DayBoundary.startOfTodayMillis())
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            app.database.messageDao()
                .clearHistory(DayBoundary.startOfTodayMillis())
        }
    }

    fun deleteMessage(id: Long) {
        viewModelScope.launch {
            app.database.messageDao().deleteById(id)
        }
    }

    fun setMessagePinned(id: Long, pinned: Boolean) {
        viewModelScope.launch {
            app.database.messageDao().setPinned(id, pinned)
        }
    }

    fun testSendToReceiver(onDone: (ok: Boolean, detail: String) -> Unit) {
        viewModelScope.launch {
            if (!prefs.endpointConfigured) {
                onDone(false, "Add a receiver first")
                return@launch
            }
            // Invalidate in-flight /health verify; show Checking… during the LAN test.
            pairVerifyJob?.cancel()
            pairVerifyGen.incrementAndGet()
            _state.update { it.copy(pairCheckInProgress = true) }
            val body = "TEST LAN — OTP 123456 — ${System.currentTimeMillis()}"
            val result = try {
                withContext(Dispatchers.IO) {
                    ForwardClient.forwardToAll(
                        context = getApplication(),
                        endpoints = prefs.enabledEndpoints(),
                        sender = "TEST",
                        body = body,
                        test = true
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(pairCheckInProgress = false) }
                onDone(false, e.message?.take(80) ?: "LAN test failed")
                return@launch
            }
            AgentDebugLog.log(
                hypothesisId = "LAN",
                location = "MainViewModel.testSendToReceiver",
                message = "LAN test fan-out",
                data = mapOf(
                    "ok" to result.ok,
                    "total" to result.total,
                    "failures" to result.failures.joinToString()
                ),
                runId = "lan"
            )
            // Always apply UI from the test (freshest LAN proof). Bump gen again so a
            // verify that started mid-test cannot overwrite these rows afterward.
            pairVerifyGen.incrementAndGet()
            val failedNames = result.failures.toSet()
            _state.update { state ->
                val status = state.endpointStatus.toMutableMap()
                for (ep in prefs.enabledEndpoints()) {
                    val prev = status[ep.id] ?: EndpointDeliveryStatus(ep.id)
                    val reached = when {
                        result.allOk -> true
                        result.ok == 0 -> false
                        else -> ep.displayName !in failedNames
                    }
                    status[ep.id] = prev.copy(
                        reachable = reached,
                        lastError = if (reached) null else prev.lastError
                    )
                }
                state.copy(
                    pairCheckInProgress = false,
                    endpointStatus = status
                ).withSyncedReachability()
            }
            // Test bypasses outbox; once LAN works, drain stuck pending sync.
            if (result.anyOk && _state.value.pendingSyncCount > 0) {
                AgentDebugLog.log(
                    hypothesisId = "H4",
                    location = "MainViewModel.testSendToReceiver.drain",
                    message = "Test OK → drain pending outbox",
                    data = mapOf("pendingUi" to _state.value.pendingSyncCount),
                    runId = "drain-debug"
                )
                SmsForwardService.drain(getApplication())
            }
            onDone(result.anyOk, result.summary())
        }
    }

    fun testSendFromReceiver(onDone: (ok: Boolean, detail: String) -> Unit) {
        if (!prefs.receiveEnabled) {
            onDone(false, "Turn Receive ON first")
            return
        }
        viewModelScope.launch {
            val body = "TEST local — OTP 123456 — ${System.currentTimeMillis()}"
            withContext(Dispatchers.IO) {
                IncomingSms.accept(
                    app = app,
                    sender = "TEST",
                    body = body,
                    timestamp = System.currentTimeMillis(),
                    test = true
                )
            }
            onDone(true, "OK — test notification only (not saved to inbox).")
        }
    }
}
