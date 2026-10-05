package com.singheverything.crossiva

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import com.singheverything.crossiva.transfer.ContentKind
import com.singheverything.crossiva.transfer.CrossivaTransfers
import com.singheverything.crossiva.transfer.OutgoingItem
import com.singheverything.crossiva.transfer.TransferFailure
import com.singheverything.crossiva.transfer.TransferRecord
import com.singheverything.crossiva.transfer.TransferState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.concurrent.CancellationException
import android.os.ParcelFileDescriptor

data class SharedFile(
    val fileName: String,
    val fileSize: Long,
    val pfd: ParcelFileDescriptor? = null,
    val uri: Uri? = null,
    val file: File? = null
)

/**
 * LocalSyncManager — the brain of the WiFi+BLE transfer engine.
 *
 * Responsibilities:
 * 1. Discover the Mac's LAN IP via NSD/mDNS (service type: `_crossiva._tcp.`).
 * 2. Probe reachability (500 ms TCP probe).
 * 3. If reachable → send BLE wakeup ping → open TCP → stream encrypted payload.
 * 4. If not reachable → start LocalOnlyHotspot → send fresh BLE ping → stream.
 * 5. If hotspot also fails (or sync mode ≠ hybrid):
 *      - hybrid mode  → prompt user for cloud (Firestore) transfer
 *      - local mode   → notify user; no cloud fallback
 *
 * The [state] flow drives the [LocalNetworkScreen] UI so every step is reflected live.
 */
object LocalSyncManager {

    private const val TAG                  = "LocalSync"
    const val TCP_PORT                     = 8765
    private const val TCP_PORT_FALLBACK    = 8765
    private const val LAN_PROBE_MS         = 3000
    /** How long to wait for BLE IP resolution before falling back to cached IP (ms). */
    private const val BLE_IP_RESOLVE_MS    = 8_000L
    private const val NOTIF_CHANNEL        = "crossiva_file_transfer"
    private const val SEND_NOTIF_ID        = 7702

    // ── State ─────────────────────────────────────────────────────────────────

    sealed class SyncState {
        object Idle                        : SyncState()
        object CheckingWifi                : SyncState()
        object DiscoveringMac              : SyncState()
        data class Found(val macIp: String): SyncState()
        object SendingWakeup               : SyncState()
        object Connecting                  : SyncState()
        data class Streaming(val progress: Float, val speedString: String = "0 MB/s") : SyncState()
        object Success                     : SyncState()
        data class Failed(val reason: String) : SyncState()
    }

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var cachedMacIp: String? = null
    private var cachedMacIpTime: Long = 0L
    private var activeJob: Job? = null
    @Volatile private var activeTransferId: String? = null

    /** How long (ms) a BLE-resolved Mac IP stays trusted before we re-resolve. */
    private const val IP_CACHE_TTL_MS = 120_000L   // 2 minutes

    private fun describeState(state: SyncState): String = when (state) {
        SyncState.Idle -> "Idle"
        SyncState.CheckingWifi -> "CheckingWifi"
        SyncState.DiscoveringMac -> "DiscoveringMac"
        is SyncState.Found -> "Found(macIp=${state.macIp})"
        SyncState.SendingWakeup -> "SendingWakeup"
        SyncState.Connecting -> "Connecting"
        is SyncState.Streaming -> "Streaming(progress=${"%.2f".format(state.progress)}, speed=${state.speedString})"
        SyncState.Success -> "Success"
        is SyncState.Failed -> "Failed(reason=${state.reason})"
    }

    private fun setState(state: SyncState, reason: String) {
        _state.value = state
    }

    fun cancelTransfer(context: Context) {
        activeTransferId?.let { CrossivaTransfers.cancel(context, it) }
        setState(SyncState.Failed("Cancelled by user"), "User initiated cancel")
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    /**
     * Sends clipboard text, an image or a file to the paired Mac through
     * [CrossivaTransfers] (authenticated TCP v2 only; no BLE payload or cloud fallback).
     *
     * @param contentType "text" | "image" | "file"
     */
    fun onClipboardContent(
        context:     Context,
        content:     String,
        contentType: String = "text",
        file:        File?  = null,
        uri:         Uri?   = null
    ) {
        val app = context.applicationContext
        val item: OutgoingItem = when {
            uri != null -> OutgoingItem.Streamed(ContentKind.FILE, displayName(app, uri) ?: "shared_file",
                sizeOf(app, uri), uri.toString()) {
                app.contentResolver.openInputStream(uri) ?: throw java.io.IOException("stream unavailable")
            }
            file != null -> OutgoingItem.Streamed(
                if (contentType == "image") ContentKind.IMAGE else ContentKind.FILE,
                file.name, file.length(), file.absolutePath) { java.io.FileInputStream(file) }
            contentType == "image" -> OutgoingItem.Streamed(ContentKind.IMAGE, null,
                content.toByteArray().size.toLong(), "inline-image") { java.io.ByteArrayInputStream(content.toByteArray()) }
            else -> OutgoingItem.Text(content)
        }
        submit(app, item, historyLabel = when (item.kind) {
            ContentKind.TEXT -> content; ContentKind.IMAGE -> "Image"; else -> "File"
        }, cleanup = { if (file != null && file.absolutePath.startsWith(app.cacheDir.absolutePath)) file.delete() })
    }

    /** Sends a detected one-time code as an OTP transfer (requires negotiated `otp`). */
    fun onOtpDetected(context: Context, code: String) {
        // The listener also writes the code to the Android clipboard; mark it as already
        // synced so that clipboard write is not echoed back as a second (text) transfer.
        ClipboardAccessibilityService.lastSyncedContent = code
        submit(context.applicationContext, OutgoingItem.Otp(code), historyLabel = code)
    }

    /**
     * Sends shared files one by one and returns their transfer IDs (duplicates resolve to the
     * existing ID). Each PFD is closed when its transfer reaches a terminal state.
     */
    fun onClipboardContentSharedFiles(context: Context, sharedFiles: List<SharedFile>): List<String> {
        val app = context.applicationContext
        return sharedFiles.map { sf ->
            val item = OutgoingItem.Streamed(ContentKind.FILE, sf.fileName, sf.fileSize,
                sf.uri?.toString() ?: sf.file?.absolutePath ?: sf.fileName) {
                when {
                    sf.pfd != null -> java.io.FileInputStream(sf.pfd.fileDescriptor).also { it.channel.position(0) }
                    sf.uri != null -> app.contentResolver.openInputStream(sf.uri) ?: throw java.io.IOException("stream unavailable")
                    else -> java.io.FileInputStream(requireNotNull(sf.file))
                }
            }
            submit(app, item, historyLabel = "File", cleanup = { runCatching { sf.pfd?.close() } })
        }
    }

    /** Hands [item] to the coordinator and projects its journal record onto [state]. */
    private fun submit(context: Context, item: OutgoingItem, historyLabel: String, cleanup: () -> Unit = {}): String {
        val ticket = CrossivaTransfers.send(context, item)
        if (ticket.duplicate) { cleanup(); return ticket.transferId }
        activeTransferId = ticket.transferId
        scope.launch {
            try {
                observe(context, ticket.transferId, item, historyLabel)
            } finally {
                cleanup()
            }
        }
        return ticket.transferId
    }

    private suspend fun observe(context: Context, id: String, item: OutgoingItem, historyLabel: String) {
        val coordinator = CrossivaTransfers.coordinator(context)
        val large = item.declaredSize > 1_000_000
        var lastBytes = -1L
        coordinator.journal.snapshot.takeWhile { list ->
            val record = list.firstOrNull { it.transferId == id } ?: return@takeWhile false
            if (activeTransferId == id) setState(projection(record), "transfer ${record.state.wire}")
            if (record.state == TransferState.SENDING && large && record.bytesTransferred != lastBytes) {
                lastBytes = record.bytesTransferred
                val pct = if (item.declaredSize > 0) (record.bytesTransferred * 100 / item.declaredSize).toInt() else 0
                showSendProgressNotification(context, (item as? OutgoingItem.Streamed)?.name ?: "File", pct, item.declaredSize)
            }
            !record.state.isTerminal
        }.collect { }
        val record = coordinator.journal.get(id) ?: return
        val history = com.singheverything.crossiva.db.HistoryRepository.getInstance(context)
        val type = item.kind.wire.replaceFirstChar { it.titlecase(java.util.Locale.getDefault()) }
        when (record.state) {
            TransferState.COMPLETED -> {
                history.addSent(content = historyLabel.takeUnless { item.kind == ContentKind.FILE } ?: "File Sent", type = type)
                if (large || item.kind == ContentKind.FILE) showSendCompleteNotification(context)
            }
            TransferState.FAILED -> {
                history.addSent(content = if (item.kind == ContentKind.TEXT || item.kind == ContentKind.OTP) historyLabel
                    else "${type} Transfer Failed", type = type, isSuccess = false)
                if (large || item.kind == ContentKind.FILE) showSendFailedNotification(context, userMessage(record.failureCode))
            }
            TransferState.CANCELLED -> if (large) showSendFailedNotification(context, "Cancelled")
            else -> Unit
        }
    }

    /** UI projection of a journal record. Status text never contains content. */
    private fun projection(record: TransferRecord): SyncState = when (record.state) {
        TransferState.QUEUED, TransferState.VALIDATING -> SyncState.CheckingWifi
        TransferState.WAKING_PEER -> SyncState.SendingWakeup
        TransferState.CONNECTING, TransferState.AUTHENTICATING, TransferState.NEGOTIATING -> SyncState.Connecting
        TransferState.SENDING, TransferState.RECEIVING, TransferState.VERIFYING, TransferState.COMMITTING ->
            SyncState.Streaming(if (record.declaredSize > 0) (record.bytesTransferred.toFloat() / record.declaredSize).coerceIn(0f, 1f) else 0f)
        TransferState.COMPLETED -> SyncState.Success
        TransferState.FAILED -> SyncState.Failed(userMessage(record.failureCode))
        TransferState.CANCELLED -> SyncState.Failed("Cancelled by user")
    }

    /** Stable failure code → user-facing text (no raw exceptions). */
    fun userMessage(code: TransferFailure?): String = when (code) {
        TransferFailure.PEER_UNREACHABLE, TransferFailure.WAKE_FAILED -> "Mac isn't reachable. Connect both devices to the same Wi-Fi."
        TransferFailure.CONNECTION_TIMEOUT, TransferFailure.TRANSIENT_DISCONNECT -> "Connection timed out"
        TransferFailure.INTERRUPTED -> "Transfer was interrupted"
        TransferFailure.CAPABILITY_UNSUPPORTED, TransferFailure.NOT_NEGOTIATED -> "Your Mac doesn't support this yet. Update Crossiva on both devices."
        TransferFailure.PAYLOAD_TOO_LARGE -> "Too large for your Mac"
        TransferFailure.PEER_UNTRUSTED, TransferFailure.PEER_REVOKED, TransferFailure.KEY_UNAVAILABLE -> "Pair again to keep syncing"
        TransferFailure.AUTHENTICATION_FAILED, TransferFailure.REPLAY_REJECTED, TransferFailure.INTEGRITY_FAILED ->
            "Secure connection could not be verified"
        TransferFailure.PROTOCOL_INCOMPATIBLE -> "Update required on one of your devices"
        TransferFailure.POLICY_BLOCKED -> "Sending is turned off"
        TransferFailure.IO_FAILED -> "Couldn't read the file"
        TransferFailure.CANCELLED -> "Cancelled by user"
        TransferFailure.UNKNOWN, null -> "Transfer failed"
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
        }

    private fun sizeOf(context: Context, uri: Uri): Long {
        var size = -1L
        try { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length } } catch (_: Exception) {}
        if (size <= 0) context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && index >= 0) size = cursor.getLong(index)
        }
        return size
    }

    /**
     * Called from [LocalNetworkScreen] during onboarding.
     *
     * This is a connectivity handshake, not a clipboard transfer: it verifies that the
     * Mac's TCP listener is reachable before onboarding moves to the connected screen.
     */
    fun startOnboardingHandshake(context: Context) {
        activeJob?.cancel()
        activeJob = scope.launch {
            verifyLocalRoute(context.applicationContext)
        }
    }

    /**
     * Passive pre-warm: sends a BLE ping to resolve the Mac's IP and cache it,
     * so the first real transfer doesn't need to wait for BLE resolution.
     */
    fun startDiscovery(context: Context) {
        scope.launch {
            if (!isWifiConnected(context)) return@launch
            resolveMacIpViaBle(context)?.let { ip ->
            }
        }
    }

    fun stopDiscovery() {
        // No-op: NSD removed; BLE discovery is event-driven
    }

    fun resetToIdle() {
        setState(SyncState.Idle, "reset requested")
    }

    /**
     * Sent immediately after Android scans a local-only QR code.
     *
     * Now returns whether the ack was actually delivered (GATT write-with-response
     * acknowledged by the Mac's Bluetooth stack) instead of firing blind. Callers
     * must branch on the result — a failed ack means the Mac may not have seen this
     * scan and may still be stuck on QRGen.swift.
     */
    suspend fun sendPairingScanAck(context: Context): Boolean {
        val appContext = context.applicationContext
        val myIp = getLocalIpAddress(context) ?: ""
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val info = wifiManager?.connectionInfo
        val rawSsid = info?.ssid?.removeSurrounding("\"")
        val ssid = if (rawSsid.isNullOrBlank()) null else if (rawSsid == "<unknown ssid>") (if (info.networkId != -1) "Wi-Fi Connected" else null) else rawSsid
        val deviceName = DeviceManager.getAndroidDeviceName(context)

        repeat(3) { attempt ->
            val ping = WakeupPing(
                localIp = myIp,
                tcpPort = TCP_PORT,
                payloadSize = 0,
                payloadType = "pairing_ack",
                battery = battery,
                network = ssid,
                deviceName = deviceName
            )

            val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
            WakeupPingSender.send(
                context = appContext,
                ping = ping,
                onSent = { resolvedIp, resolvedPort ->
                    if (resolvedIp.isNotEmpty()) {
                        cachedMacIp = resolvedIp
                        DeviceManager.saveMacLocalEndpoint(context, resolvedIp, resolvedPort)
                    }
                    deferred.complete(true)
                },
                onFailed = { reason ->
                    Log.w(TAG, "Local QR scan ack failed (attempt ${attempt + 1}): $reason")
                    deferred.complete(false)
                }
            )

            if (deferred.await()) {
                return true
            }
            if (attempt < 2) delay(700)
        }
        Log.e(TAG, "Pairing ack failed after 3 attempts — Mac may still be stuck on QRGen")
        return false
    }

    private suspend fun verifyLocalRoute(context: Context) {
        setState(SyncState.CheckingWifi, "onboarding: checking local prerequisites")
        if (android.util.Log.isLoggable("CrossivaEndpoint", android.util.Log.DEBUG)) Log.d("CrossivaEndpoint", "source=persisted-pairing ip=${DeviceManager.getMacLocalIp(context)} port=${DeviceManager.getMacLocalPort(context)}")

        if (!DeviceManager.isPaired(context)) {
            setState(SyncState.Failed("Pairing data missing — scan the QR again"), "onboarding aborted: missing pairing")
            return
        }

        if (DeviceManager.getEncryptionKey(context).isNullOrEmpty()) {
            setState(SyncState.Failed("Secure pairing key missing — scan the QR again"), "onboarding aborted: missing encryption key")
            return
        }

        if (!isWifiConnected(context)) {
            setState(SyncState.Failed("Wi-Fi not connected"), "onboarding aborted: Wi-Fi disabled or unavailable")
            return
        }

        // Onboarding requires a fresh authenticated, ready endpoint, not the old port cache.
        while (true) {
            setState(SyncState.DiscoveringMac, "onboarding: waiting for authenticated Mac endpoint")
            val macIp = resolveMacIpViaBle(context, forceRefresh = true)
            val macPort = DeviceManager.getMacLocalPort(context)
            val endpoint = macIp?.let { it to macPort }
            if (endpoint != null) {
                setState(SyncState.Connecting, "onboarding: verifying authenticated TCP setup")
                val result = TcpSetupVerification.verify(endpoint.first, endpoint.second,
                    DeviceManager.getEncryptionKey(context).orEmpty(), peerIdentity =
                    DeviceManager.getPairedMacDeviceId(context) ?: return, appVersion =
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown")
                currentCoroutineContext().ensureActive()
                if (result == TcpSetupVerification.Result.VERIFIED) {
                    if (DeviceManager.markLocalReady(context, "authenticated_setup_ack")) {
                        markOnboardingRouteReady(context, endpoint.first, endpoint.second)
                    } else {
                        setState(SyncState.Failed("Secure connection could not be verified"),
                            "onboarding: illegal trust-state transition")
                    }
                } else {
                    setState(SyncState.Failed(result.userMessage), "onboarding: setup result=$result")
                }
                return
            }
            // Stay pending until a ready endpoint arrives; leaving the screen cancels this job.
            delay(750)
        }
    }

    private suspend fun markOnboardingRouteReady(context: Context, macIp: String, macPort: Int = TCP_PORT_FALLBACK) {
        DeviceManager.saveMacLocalEndpoint(context, macIp, macPort)
        setState(SyncState.Success, "onboarding: authenticated setup_ack verified")

        // Subscribe to Mac's SendRequest characteristic so Mac can push text/files to us at any time.
        // This runs on a background coroutine so it doesn't block the onboarding flow.
        scope.launch(Dispatchers.IO) {
            delay(500) // brief pause to let the GATT stack settle after the wakeup ping
            MacPushForegroundService.startIfNeeded(context)
        }
    }


    // ── BLE wakeup helper ─────────────────────────────────────────────────────

    internal fun sendBleWakeup(context: Context, macIp: String, payloadSize: Long, type: String) {
        setState(SyncState.SendingWakeup, "BLE wakeup requested: type=$type macIp=$macIp payload=$payloadSize")
        val androidIp = getLocalIpAddress(context) ?: macIp   // fallback: Mac already knows its own IP

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val info = wifiManager?.connectionInfo
        val rawSsid = info?.ssid?.removeSurrounding("\"")
        val ssid = if (rawSsid.isNullOrBlank()) null else if (rawSsid == "<unknown ssid>") (if (info.networkId != -1) "Wi-Fi Connected" else null) else rawSsid
        val deviceName = DeviceManager.getAndroidDeviceName(context)

        val ping = WakeupPing(androidIp, TCP_PORT, payloadSize, type, null, battery, ssid, deviceName)
        WakeupPingSender.send(
            context  = context,
            ping     = ping,
            onSent   = { resolvedIp, resolvedPort ->
                if (resolvedIp.isNotEmpty()) {
                    cachedMacIp = resolvedIp
                    cachedMacIpTime = System.currentTimeMillis()
                    DeviceManager.saveMacLocalEndpoint(context, resolvedIp, resolvedPort)
                }
            },
            onFailed = { reason -> Log.w(TAG, "BLE wakeup skipped: $reason") }
        )
        // Continue regardless — TCP still works without BLE wakeup (just slightly slower)
    }

    // ── Notifications ─────────────────────────────────────────────────────────

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(NOTIF_CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL, "File Transfers", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun showSendProgressNotification(context: Context, filename: String, percent: Int, totalBytes: Long) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val sizeMb = String.format("%.1f MB", totalBytes / 1_048_576.0)

        val cancelIntent = Intent(context, CancelTransferReceiver::class.java).apply {
            action = CancelTransferReceiver.ACTION_CANCEL_SEND
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context, 1, cancelIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Sending to Mac")
            .setContentText("$filename — $percent% of $sizeMb")
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)
            .build()
        nm.notify(SEND_NOTIF_ID, notif)
    }

    private fun showSendCompleteNotification(context: Context) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(SEND_NOTIF_ID)
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Sent to Mac")
            .setContentText("Transfer complete")
            .setAutoCancel(true)
            .build()
        nm.notify(SEND_NOTIF_ID + 1, notif)
    }

    private fun showSendFailedNotification(context: Context, reason: String) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(SEND_NOTIF_ID)
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Transfer Failed")
            .setContentText(reason)
            .setAutoCancel(true)
            .build()
        nm.notify(SEND_NOTIF_ID + 1, notif)
    }

    // ── Utility ───────────────────────────────────────────────────────────────

    internal fun probeLan(host: String, port: Int, reason: String): Boolean {
        if (android.util.Log.isLoggable("CrossivaEndpoint", android.util.Log.DEBUG)) Log.d("CrossivaEndpoint", "source=$reason socketTarget=$host:$port timeoutMs=$LAN_PROBE_MS")
        val ok = CrossivaSender.probeTcp(host, port, LAN_PROBE_MS)
        if (android.util.Log.isLoggable("CrossivaEndpoint", android.util.Log.DEBUG)) Log.d("CrossivaEndpoint", "source=$reason socketTarget=$host:$port reachable=$ok")
        return ok
    }

    // ── BLE IP Discovery ──────────────────────────────────────────────────────

    /**
     * Sends a BLE wakeup ping to the Mac and extracts the Mac's live IP from the
     * device-info JSON it serves on the DeviceName characteristic.
     *
     * Returns the resolved IP, or null if BLE is unavailable or timed out.
     * Also caches the result in [cachedMacIp] and [DeviceManager] for reuse.
     */
    internal fun cacheAuthenticatedMacEndpoint(context: Context, ip: String, port: Int) {
        DeviceManager.saveMacLocalEndpoint(context, ip, port)
        cachedMacIp = ip
        cachedMacIpTime = System.currentTimeMillis()
    }

    internal suspend fun resolveMacIpViaBle(context: Context, forceRefresh: Boolean = false): String? {
        // ── SSID-aware cache invalidation ────────────────────────────────────
        // If the current WiFi network differs from the one where we cached the
        // Mac's IP, that IP is stale (Mac got a new address on the new network).
        // Wipe both the in-memory cache and the persisted value so we are forced
        // to do a fresh BLE probe below.
        val currentSsid = getCurrentSsid(context)
        val cachedSsid  = DeviceManager.getMacCacheNetwork(context)
        if (currentSsid != null && cachedSsid != null && currentSsid != cachedSsid) {
            cachedMacIp     = null
            cachedMacIpTime = 0L
            DeviceManager.saveMacLocalEndpoint(context, "", 0)
        }

        // Return in-memory cache if fresh (< 2 min)
        val now = System.currentTimeMillis()
        cachedMacIp?.let { ip ->
            if (!forceRefresh && now - cachedMacIpTime < IP_CACHE_TTL_MS) {
                if (android.util.Log.isLoggable("CrossivaEndpoint", android.util.Log.DEBUG)) Log.d("CrossivaEndpoint", "source=memory-cache ip=$ip port=${DeviceManager.getMacLocalPort(context)} ageMs=${now - cachedMacIpTime}")
                return ip
            }
        }

        val myIp = getLocalIpAddress(context) ?: ""
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val info = wifiManager?.connectionInfo
        val rawSsid = info?.ssid?.removeSurrounding("\"")
        val ssid = if (rawSsid.isNullOrBlank()) null else if (rawSsid == "<unknown ssid>") (if (info.networkId != -1) "Wi-Fi Connected" else null) else rawSsid
        val deviceName = DeviceManager.getAndroidDeviceName(context)

        val ping = WakeupPing(
            localIp = myIp,
            tcpPort = TCP_PORT,
            payloadSize = 0,
            payloadType = "ip_probe",
            battery = battery,
            network = ssid,
            deviceName = deviceName
        )

        val deferred = kotlinx.coroutines.CompletableDeferred<String?>()
        WakeupPingSender.send(
            context  = context,
            ping     = ping,
            onSent   = { resolvedIp, resolvedPort ->
                if (resolvedIp.isNotEmpty()) {
                    DeviceManager.saveMacLocalEndpoint(context, resolvedIp, resolvedPort)
                }
                deferred.complete(resolvedIp.ifEmpty { null })
            },
            onFailed = { reason ->
                Log.w(TAG, "BLE IP probe failed: $reason")
                deferred.complete(null)
            }
        )

        val resolvedIp = withTimeoutOrNull(BLE_IP_RESOLVE_MS) { deferred.await() }
        if (!resolvedIp.isNullOrEmpty()) {
            cachedMacIp     = resolvedIp
            cachedMacIpTime = System.currentTimeMillis()
            DeviceManager.saveMacLocalIp(context, resolvedIp)
            // Record the SSID so future calls can detect a network switch.
            DeviceManager.saveMacCacheNetwork(context, getCurrentSsid(context))
        }
        if (android.util.Log.isLoggable("CrossivaEndpoint", android.util.Log.DEBUG)) Log.d("CrossivaEndpoint", "source=BLE-resolution ip=$resolvedIp port=${DeviceManager.getMacLocalPort(context)}")
        return resolvedIp
    }

    internal fun isWifiConnected(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val enabled = wm?.isWifiEnabled == true
        return enabled
    }

    /** Returns the current WiFi SSID, or null if unavailable / no permissions. */
    private fun getCurrentSsid(context: Context): String? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val rawSsid = wm?.connectionInfo?.ssid?.removeSurrounding("\"") ?: return null
        return when {
            rawSsid.isBlank()              -> null
            rawSsid == "<unknown ssid>"    -> null
            else                           -> rawSsid
        }
    }

    private fun getLocalIpAddress(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val rawIp = wm.connectionInfo.ipAddress
            if (rawIp == 0) null
            else String.format(
                "%d.%d.%d.%d",
                rawIp and 0xff,
                (rawIp shr 8) and 0xff,
                (rawIp shr 16) and 0xff,
                (rawIp shr 24) and 0xff
            )
        } catch (_: Exception) { null }
    }

    private fun acquireMulticastLock(context: Context) {
        if (multicastLock?.isHeld == true) return
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        multicastLock = wm.createMulticastLock("crossiva_mdns_lock").apply {
            setReferenceCounted(true)
            try {
                acquire()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire multicast lock: ${e.message}")
            }
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
            if (multicastLock != null) {
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release multicast lock: ${e.message}")
        } finally {
            multicastLock = null
        }
    }
}
