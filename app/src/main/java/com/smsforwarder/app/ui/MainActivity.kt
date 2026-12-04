package com.smsforwarder.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.autofill.AutofillManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.zxing.integration.android.IntentIntegrator
import com.smsforwarder.app.SmsForwarderApp
import com.smsforwarder.app.data.AppRole
import com.smsforwarder.app.debug.AgentDebugLog
import com.smsforwarder.app.net.ReceiveForegroundService
import com.smsforwarder.app.net.ReceiveServer
import com.smsforwarder.app.net.SenderKeepAliveService
import com.smsforwarder.app.net.ServiceWatchdog
import com.smsforwarder.app.notify.InboxNotifier
import com.smsforwarder.app.pairing.PairingParser
import com.smsforwarder.app.ui.components.AppUpdateHost
import com.smsforwarder.app.ui.components.LocalUpdateOffer
import com.smsforwarder.app.ui.components.rememberUpdateOfferController
import com.smsforwarder.app.ui.screens.HistoryScreen
import com.smsforwarder.app.ui.screens.ReceiverScreen
import com.smsforwarder.app.ui.screens.RolePickerScreen
import com.smsforwarder.app.ui.screens.SenderScreen
import com.smsforwarder.app.ui.theme.SmsForwarderTheme
import com.smsforwarder.app.update.UpdateLock

class MainActivity : ComponentActivity() {
    private var onScanResult: ((String?) -> Unit)? = null

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val intentResult = IntentIntegrator.parseActivityResult(result.resultCode, result.data)
        onScanResult?.invoke(intentResult?.contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: MainViewModel = viewModel()
            val state by vm.state.collectAsState()
            SmsForwarderTheme(themeMode = state.themeMode) {
                AppRoot(
                    activity = this,
                    vm = vm,
                    requestScan = { callback ->
                        onScanResult = callback
                        val intent = IntentIntegrator(this)
                            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                            .setPrompt("Scan receiver QR")
                            .setBeepEnabled(false)
                            .setOrientationLocked(false)
                            .createScanIntent()
                        scanLauncher.launch(intent)
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        // Skip config-change recreate (rotation/theme) — only real finish / task leave.
        if (isFinishing) {
            val prefs = (application as? SmsForwarderApp)?.prefs
            if (prefs != null && !UpdateLock.isActive(prefs)) {
                when (prefs.role) {
                    AppRole.RECEIVER -> {
                        ServiceWatchdog.scheduleSoon(applicationContext)
                        runCatching {
                            if (prefs.receiveEnabled) {
                                ReceiveForegroundService.radioPoke(applicationContext)
                            } else {
                                ReceiveForegroundService.ensure(applicationContext)
                            }
                        }
                    }
                    AppRole.SENDER -> if (prefs.senderEnabled && prefs.endpointConfigured) {
                        ServiceWatchdog.scheduleSoon(applicationContext)
                        runCatching { SenderKeepAliveService.ensure(applicationContext) }
                    }
                    else -> Unit
                }
            }
        }
        super.onDestroy()
    }

    fun openAutofillSettings() {
        val am = getSystemService(AutofillManager::class.java)
        if (am == null || !am.isAutofillSupported) {
            Toast.makeText(this, "Autofill not supported on this device", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            Toast.makeText(
                this,
                "Open Settings → Autofill and choose SMS WiFi Forwarder",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun hasSmsPermission(): Boolean {
        val receive = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED
        val read = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        return receive && read
    }

    fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun needsBatteryUnrestricted(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return !pm.isIgnoringBatteryOptimizations(packageName)
    }

    fun needsAutofillSetup(): Boolean {
        val am = getSystemService(AutofillManager::class.java) ?: return false
        if (!am.isAutofillSupported) return false
        val selected = Settings.Secure.getString(contentResolver, "autofill_service")
        return selected.isNullOrBlank() || !selected.contains(packageName)
    }

    fun sendDebugPing() {
        AgentDebugLog.sendTestPing { ok, detail ->
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Debug ping: $detail" else "Debug ping FAILED: $detail",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun copyDebugLog() {
        val text = AgentDebugLog.readAll(this)
        if (text.isBlank()) {
            Toast.makeText(
                this,
                "No debug log yet — toggle listen / Sync now, then Copy again",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("debug-log", text))
        Toast.makeText(
            this,
            "Debug log copied (${text.lines().count { it.isNotBlank() }} lines) — paste in chat",
            Toast.LENGTH_LONG
        ).show()
    }

    fun copyDebugLogShort() {
        val raw = AgentDebugLog.readAll(this)
        if (raw.isBlank()) {
            Toast.makeText(
                this,
                "No debug log yet — toggle listen / Sync now, then Copy again",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val compact = AgentDebugLog.exportCompact(this)
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("debug-log-short", compact))
        val lines = raw.lines().count { it.isNotBlank() }
        Toast.makeText(
            this,
            "Short log copied ($lines lines, ${raw.length} → ${compact.length} chars) — paste in chat",
            Toast.LENGTH_LONG
        ).show()
    }

    /** Expand clipboard short log (or raw NDJSON) for preview / re-copy. */
    fun expandClipboardDebugLog(): Result<String> {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            .orEmpty()
        if (text.isBlank()) {
            return Result.failure(IllegalStateException("Clipboard is empty — copy a short log first"))
        }
        return runCatching { AgentDebugLog.importCompact(text) }
    }

    fun clearDebugLog() {
        AgentDebugLog.clear(this)
        Toast.makeText(this, "Debug log cleared", Toast.LENGTH_SHORT).show()
    }

    fun readDebugLogText(): String = AgentDebugLog.readAll(this)

    fun requestBatteryUnrestricted() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
            // Already unrestricted — open app details so user can verify OEM paths.
            openAppBatterySettings()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (_: Exception) {
            openAppBatterySettings()
        }
    }

    /** Apps → this app → battery / details (clearer than the system ignore list alone). */
    fun openAppBatterySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
            Toast.makeText(
                this,
                "Open Battery → Unrestricted for SMS Forwarder",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

}

@Composable
private fun AppRoot(
    activity: MainActivity,
    vm: MainViewModel,
    requestScan: ((String?) -> Unit) -> Unit
) {
    val state by vm.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasSmsPermission by remember { mutableStateOf(activity.hasSmsPermission()) }
    var hasNotificationPermission by remember { mutableStateOf(activity.hasNotificationPermission()) }
    var needsBatteryUnrestricted by remember { mutableStateOf(activity.needsBatteryUnrestricted()) }
    var needsAutofillSetup by remember { mutableStateOf(activity.needsAutofillSetup()) }

    fun refreshDeviceFlags() {
        hasSmsPermission = activity.hasSmsPermission()
        hasNotificationPermission = activity.hasNotificationPermission()
        needsBatteryUnrestricted = activity.needsBatteryUnrestricted()
        needsAutofillSetup = activity.needsAutofillSetup()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshDeviceFlags()
                vm.refreshDayBoundary()
                val role = vm.state.value.role
                vm.refreshNetworkIdentity()
                if (role == AppRole.RECEIVER) {
                    // Soft ensure on resume — hard rebind only via Restart listen / toggle.
                    ReceiveForegroundService.ensure(activity)
                    vm.refreshPairingQr()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshDeviceFlags()
    }

    fun requestSenderPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    fun requestHotspotPermissionsLocal(then: () -> Unit) {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        val need = perms.any {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (need) {
            permissionLauncher.launch(perms.toTypedArray())
        }
        then()
    }

    fun requestReceiverPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    val updateOffer = rememberUpdateOfferController()
    CompositionLocalProvider(LocalUpdateOffer provides updateOffer) {
    Box(modifier = Modifier.fillMaxSize()) {
    AppUpdateHost(
        activity = activity,
        offer = updateOffer,
        onForceLockApplied = { vm.onForceUpdateLocked() }
    )
    when (state.role) {
        AppRole.NONE -> RolePickerScreen(
            themeMode = state.themeMode,
            onThemeMode = vm::setThemeMode,
            onDebugPing = { activity.sendDebugPing() },
            onCopyDebugLog = { activity.copyDebugLog() },
            onCopyDebugLogShort = { activity.copyDebugLogShort() },
            onClearDebugLog = { activity.clearDebugLog() },
            readDebugLog = { activity.readDebugLogText() },
            expandClipboardLog = { activity.expandClipboardDebugLog() },
            onChooseSender = {
                requestSenderPermissions()
                vm.setRole(AppRole.SENDER)
            },
            onChooseReceiver = {
                requestReceiverPermissions()
                vm.setRole(AppRole.RECEIVER)
            }
        )

        AppRole.SENDER -> SenderScreen(
            state = state,
            hasSmsPermission = hasSmsPermission,
            needsBatteryUnrestricted = needsBatteryUnrestricted,
            onEnableChange = vm::setSenderEnabled,
            onScanQr = {
                requestScan { contents ->
                    val info = contents?.let { PairingParser.parse(it) }
                    if (info == null) {
                        Toast.makeText(activity, "Invalid QR", Toast.LENGTH_SHORT).show()
                    } else {
                        vm.applyPairing(info) { _, detail ->
                            Toast.makeText(activity, detail, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onSaveEndpoint = { host, port, secret ->
                val err = vm.saveManualEndpoint(host, port, secret) { _, detail ->
                    Toast.makeText(activity, detail, Toast.LENGTH_LONG).show()
                }
                if (err != null) {
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            },
            onRemoveEndpoint = { id -> vm.removeEndpoint(id) },
            onToggleEndpoint = { id, enabled -> vm.setEndpointEnabled(id, enabled) },
            onDiscardPending = {
                vm.discardPendingSync()
                Toast.makeText(activity, "Pending messages discarded", Toast.LENGTH_SHORT).show()
            },
            onRequestSmsPermission = { requestSenderPermissions() },
            onTestSend = {
                vm.testSendToReceiver { _, detail ->
                    Toast.makeText(activity, detail, Toast.LENGTH_LONG).show()
                }
            },
            onBatteryUnrestricted = { activity.requestBatteryUnrestricted() },
            onSnoozeBatteryBanner = {
                vm.snoozeBatteryBanner()
                Toast.makeText(activity, "Battery reminder snoozed 7 days", Toast.LENGTH_SHORT).show()
            },
            onThemeMode = vm::setThemeMode,
            onSendDebugPing = { activity.sendDebugPing() },
            onCopyDebugLog = { activity.copyDebugLog() },
            onCopyDebugLogShort = { activity.copyDebugLogShort() },
            onClearDebugLog = { activity.clearDebugLog() },
            readDebugLog = { activity.readDebugLogText() },
            expandClipboardLog = { activity.expandClipboardDebugLog() },
            onChangeRole = { vm.setRole(AppRole.NONE) },
            onDrainOutbox = { vm.drainOutbox(activity) },
            onStartHotspot = {
                requestHotspotPermissionsLocal {
                    vm.startLocalHotspot()
                }
            },
            onStopHotspot = { vm.stopLocalHotspot() },
            onOpenSystemHotspot = { vm.openSystemHotspotSettings(activity) },
            onCopyHotspotCredentials = { text ->
                val cm = activity.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("hotspot", text))
                Toast.makeText(activity, "Hotspot credentials copied", Toast.LENGTH_SHORT).show()
            }
        )

        AppRole.RECEIVER -> {
            var showHistory by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { vm.refreshPairingQr() }
            val copyOtp: (String) -> Unit = { otp ->
                val ok = InboxNotifier.copyOtp(activity, otp)
                Toast.makeText(
                    activity,
                    if (ok) "OTP copied" else "Could not copy OTP",
                    Toast.LENGTH_SHORT
                ).show()
            }
            val copyBody: (String) -> Unit = { body ->
                val cm = activity.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("sms", body))
                Toast.makeText(activity, "Message copied", Toast.LENGTH_SHORT).show()
            }
            if (showHistory) {
                HistoryScreen(
                    messages = state.historyMessages,
                    onBack = { showHistory = false },
                    onClearHistory = vm::clearHistory,
                    onCopyOtp = copyOtp,
                    onCopyBody = copyBody,
                    onPinToInbox = { msg ->
                        vm.setMessagePinned(msg.id, true)
                        Toast.makeText(activity, "Pinned to inbox", Toast.LENGTH_SHORT).show()
                    },
                    onDeleteMessage = { id -> vm.deleteMessage(id) }
                )
            } else {
                ReceiverScreen(
                    state = state,
                    messages = state.inboxMessages,
                    hasHistory = state.historyMessages.isNotEmpty(),
                    hasNotificationPermission = hasNotificationPermission,
                    needsBatteryUnrestricted = needsBatteryUnrestricted,
                    needsAutofillSetup = needsAutofillSetup,
                    onToggleReceive = { enabled ->
                        requestReceiverPermissions()
                        val err = vm.setReceiveEnabled(activity, enabled)
                        if (err != null) {
                            Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                        } else if (enabled && activity.needsBatteryUnrestricted()) {
                            // Background LAN needs unrestricted battery; prompt immediately.
                            activity.requestBatteryUnrestricted()
                        }
                    },
                    onRestartListen = {
                        requestReceiverPermissions()
                        val err = vm.restartListen(activity)
                        Toast.makeText(
                            activity,
                            err ?: "Restarting listen…",
                            if (err != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                        ).show()
                    },
                    onOpenAutofill = { activity.openAutofillSettings() },
                    onClearInbox = vm::clearInbox,
                    onOpenHistory = { showHistory = true },
                    onCopyOtp = copyOtp,
                    onCopyBody = copyBody,
                    onTogglePin = { msg ->
                        vm.setMessagePinned(msg.id, !msg.pinned)
                    },
                    onDeleteMessage = { id ->
                        vm.deleteMessage(id)
                    },
                    onTestSend = {
                        vm.testSendFromReceiver { _, detail ->
                            Toast.makeText(activity, detail, Toast.LENGTH_LONG).show()
                        }
                    },
                    onBatteryUnrestricted = { activity.requestBatteryUnrestricted() },
                    onSnoozeBatteryBanner = {
                        vm.snoozeBatteryBanner()
                        Toast.makeText(activity, "Battery reminder snoozed 7 days", Toast.LENGTH_SHORT).show()
                    },
                    onCopyAddress = {
                        val ip = state.localIp
                        if (ip.isBlank()) {
                            Toast.makeText(activity, "No Wi‑Fi IP yet", Toast.LENGTH_SHORT).show()
                        } else {
                            val text =
                                "IP: $ip\nPort: ${ReceiveServer.DEFAULT_PORT}\nSecret: ${state.sharedSecret}"
                            val cm = activity.getSystemService(ClipboardManager::class.java)
                            cm.setPrimaryClip(ClipData.newPlainText("lan-address", text))
                            Toast.makeText(activity, "Copied IP, port, secret", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onThemeMode = vm::setThemeMode,
                    onSendDebugPing = { activity.sendDebugPing() },
                    onCopyDebugLog = { activity.copyDebugLog() },
                    onCopyDebugLogShort = { activity.copyDebugLogShort() },
                    onClearDebugLog = { activity.clearDebugLog() },
                    readDebugLog = { activity.readDebugLogText() },
                    expandClipboardLog = { activity.expandClipboardDebugLog() },
                    onChangeRole = { vm.setRole(AppRole.NONE) }
                )
            }
        }
    }
    } // Box
    } // CompositionLocalProvider
}
