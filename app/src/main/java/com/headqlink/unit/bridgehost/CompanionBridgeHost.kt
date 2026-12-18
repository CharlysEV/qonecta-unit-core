package com.headqlink.unit.bridgehost

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.DiagnosticReport
import com.andrerinas.openheadunit.utils.Settings
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.headqlink.unit.bridge.BridgeConstants
import com.headqlink.unit.bridge.BridgeServerSession
import com.headqlink.unit.bridge.CompanionQrPayload
import com.headqlink.unit.bridge.LineChannel
import com.headqlink.unit.bridge.PairingRegistry
import com.headqlink.unit.bridge.TokenStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Qonecta Companion bridge for Qonecta Unit **Core** (limited on purpose).
 *
 * The same pairing (6-digit PIN + QR, 5 attempts) and the same transports as Unit+ Extended
 * (TCP :5299 over Wi-Fi Direct / hotspot, UDP :5298 discovery, Bluetooth RFCOMM), so the same
 * Companion app connects. What Core offers over it:
 * - the phone sees the car: name, Core version, connection state;
 * - the phone can collect the redacted diagnostic report for support.
 * Nothing else: no vehicle telemetry (Core does not read the car's own services), no app
 * install from the phone, no phone internet, no lab commands. Those requests get the bridge's
 * standard "not supported" answer.
 *
 * 100 % opt-in: off by default, never started in Application.onCreate(); it runs only while a
 * Qonecta screen or an Android Auto session holds it and the switch is on (or the pairing window
 * is open), and stops 15 s after the last holder lets go.
 */
object CompanionBridgeHost {

    private const val PREFS_BRIDGE = "qu_companion_bridge"
    private const val KEY_TOKENS_JSON = "paired_tokens_v1"
    private const val RELEASE_GRACE_MS = 15_000L

    enum class Phase { DISABLED, LISTENING, PAIRING, CONNECTED }

    data class BridgeStatus(
        val phase: Phase = Phase.DISABLED,
        val transport: String = "",
        val deviceName: String = "",
        val pairedCount: Int = 0,
        val lastError: String = "",
        val localIps: List<String> = emptyList(),
        val tcpListening: Boolean = false,
        val btListening: Boolean = false,
    ) {
        val isConnected: Boolean get() = phase == Phase.CONNECTED
    }

    data class PairingTicket(
        val code: String,
        val qrUri: String,
        val qrBitmap: Bitmap?,
        val expiresAtMs: Long,
        val localIps: List<String> = emptyList(),
    )

    private val _status = MutableStateFlow(BridgeStatus())
    val status: StateFlow<BridgeStatus> = _status.asStateFlow()

    private val refCount = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val pairingActive = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingStopRunnable = Runnable {
        if (refCount.get() == 0 && !pairingActive.get()) {
            stopServers()
        }
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var registry: PairingRegistry? = null
    @Volatile private var activeSession: BridgeServerSession? = null
    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var udpSocket: java.net.DatagramSocket? = null
    @Volatile private var btServer: BluetoothServerSocket? = null
    @Volatile private var btInsecureServer: BluetoothServerSocket? = null
    @Volatile private var tcpThread: Thread? = null
    @Volatile private var udpThread: Thread? = null
    @Volatile private var btThread: Thread? = null
    @Volatile private var btInsecureThread: Thread? = null
    @Volatile private var tcpReady: Boolean = false
    @Volatile private var btReady: Boolean = false
    @Volatile private var lastErrorText: String = ""

    val isConnected: Boolean
        get() = activeSession?.let { !it.channel.isClosed } == true

    fun acquire(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.removeCallbacks(pendingStopRunnable)
        ensureRegistry(app)
        refCount.incrementAndGet()
        syncRunningState(app)
    }

    fun release() {
        val remaining = refCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) refCount.set(0)
        if (remaining == 0 && !pairingActive.get()) {
            mainHandler.removeCallbacks(pendingStopRunnable)
            mainHandler.postDelayed(pendingStopRunnable, RELEASE_GRACE_MS)
        }
    }

    /** Call after changing the `btCompanionEnabled` switch. */
    fun onSettingChanged(context: Context) {
        val app = context.applicationContext
        appContext = app
        ensureRegistry(app)
        syncRunningState(app)
    }

    /** Opens a 5-minute pairing window with a 6-digit PIN and a QR code. */
    @SuppressLint("MissingPermission")
    fun startPairing(context: Context): PairingTicket {
        val app = context.applicationContext
        appContext = app
        mainHandler.removeCallbacks(pendingStopRunnable)
        val reg = ensureRegistry(app)
        val code = reg.startPairing()
        pairingActive.set(true)
        syncRunningState(app)

        val settings = Settings(app)
        val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val realBtName = if (hasBtPerm) {
            runCatching { BluetoothHelper.getBluetoothAdapter(app)?.name?.trim() }.getOrNull().orEmpty()
        } else ""
        val carName = realBtName.ifBlank { settings.vehicleDisplayName.ifBlank { "Leapmotor C10" } }
        val localIps = collectLocalIpv4Addresses()
        val qrUri = CompanionQrPayload.encode(
            CompanionQrPayload.Payload(
                pairCode = code,
                btName = carName,
                btMac = "",
                channel = "core",
                carVersion = BuildConfig.VERSION_NAME,
                ips = localIps,
            ),
        )
        val bmp = generateQrBitmap(qrUri, 420)
        refreshStatus()
        return PairingTicket(
            code = code,
            qrUri = qrUri,
            qrBitmap = bmp,
            expiresAtMs = System.currentTimeMillis() + BridgeConstants.PAIR_CODE_VALIDITY_MS,
            localIps = localIps,
        )
    }

    fun cancelPairing() {
        pairingActive.set(false)
        registry?.cancelPairing()
        appContext?.let { syncRunningState(it) } ?: refreshStatus()
    }

    fun forgetAll(context: Context) {
        val app = context.applicationContext
        ensureRegistry(app).forgetAll()
        activeSession?.channel?.close()
        activeSession = null
        refreshStatus()
    }

    fun pairedDevices(context: Context): Map<String, String> =
        ensureRegistry(context.applicationContext).pairedDevices()

    private fun ensureRegistry(app: Context): PairingRegistry {
        registry?.let { return it }
        val prefs = app.getSharedPreferences(PREFS_BRIDGE, Context.MODE_PRIVATE)
        val store = object : TokenStore {
            override fun loadTokens(): Map<String, String> {
                val raw = prefs.getString(KEY_TOKENS_JSON, "{}") ?: "{}"
                return runCatching {
                    val obj = JSONObject(raw)
                    val map = LinkedHashMap<String, String>()
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        map[k] = obj.optString(k, app.getString(R.string.qy_phone_cap))
                    }
                    map
                }.getOrDefault(emptyMap())
            }

            override fun saveTokens(tokens: Map<String, String>) {
                val obj = JSONObject()
                for ((k, v) in tokens) obj.put(k, v)
                prefs.edit().putString(KEY_TOKENS_JSON, obj.toString()).apply()
            }
        }
        return PairingRegistry(store).also { registry = it }
    }

    @Synchronized
    private fun syncRunningState(app: Context) {
        val enabled = Settings(app).btCompanionEnabled
        val stillPairing = pairingActive.get() && (registry?.isPairing() == true)
        if (pairingActive.get() && !stillPairing) pairingActive.set(false)
        val wantRunning = (enabled && refCount.get() > 0) || stillPairing
        if (wantRunning && !running.get()) {
            startServers(app)
        } else if (!wantRunning && running.get()) {
            stopServers()
        } else {
            refreshStatus()
        }
    }

    @Synchronized
    private fun startServers(app: Context) {
        if (!running.compareAndSet(false, true)) return
        tcpReady = false
        btReady = false
        lastErrorText = ""
        AppLog.i("[CompanionBridge] Starting on-demand TCP :${BridgeConstants.TCP_PORT} + UDP :${BridgeConstants.UDP_DISCOVERY_PORT} + BT RFCOMM (secure + insecure)")
        tcpThread = Thread({ runTcpAcceptLoop(app) }, "QonectaBridge-TCP").apply {
            isDaemon = true
            start()
        }
        udpThread = Thread({ runUdpDiscoveryLoop(app) }, "QonectaBridge-UDP").apply {
            isDaemon = true
            start()
        }
        btInsecureThread = Thread({ runBtAcceptLoop(app, insecure = true) }, "QonectaBridge-BT-Insec").apply {
            isDaemon = true
            start()
        }
        btThread = Thread({ runBtAcceptLoop(app, insecure = false) }, "QonectaBridge-BT").apply {
            isDaemon = true
            start()
        }
        refreshStatus()
    }

    @Synchronized
    private fun stopServers() {
        running.set(false)
        tcpReady = false
        btReady = false
        runCatching { tcpServer?.close() }
        tcpServer = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { btServer?.close() }
        btServer = null
        runCatching { btInsecureServer?.close() }
        btInsecureServer = null
        runCatching { activeSession?.channel?.close() }
        activeSession = null
        tcpThread?.interrupt()
        tcpThread = null
        udpThread?.interrupt()
        udpThread = null
        btThread?.interrupt()
        btThread = null
        btInsecureThread?.interrupt()
        btInsecureThread = null
        refreshStatus()
    }

    private fun runTcpAcceptLoop(app: Context) {
        while (running.get()) {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(BridgeConstants.TCP_PORT))
                    soTimeout = 2_000
                }
                tcpServer = ss
                tcpReady = true
                refreshStatus()
                while (running.get() && !ss.isClosed) {
                    val sock = try {
                        ss.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    Thread({
                        runCatching {
                            sock.tcpNoDelay = true
                            sock.keepAlive = true
                            sock.soTimeout = BridgeConstants.READ_TIMEOUT_MS
                            val ch = LineChannel(sock.getInputStream(), sock.getOutputStream()) {
                                runCatching { sock.close() }
                            }
                            handleClientChannel(app, ch, transport = "Wi-Fi")
                        }.onFailure { runCatching { sock.close() } }
                    }, "QonectaBridge-TcpClient").apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                tcpReady = false
                if (running.get()) {
                    AppLog.w("[CompanionBridge] TCP listener retry: ${e.message}")
                    refreshStatus()
                    sleepQuietly(3_000L)
                }
            } finally {
                tcpReady = false
                runCatching { tcpServer?.close() }
                tcpServer = null
            }
        }
    }

    /** Emite un beacon UDP :5298 anunciando que Qonecta Unit está arriba para despertar al Companion al instante. */
    private fun broadcastReadyBeacon(app: Context) {
        runCatching {
            val settings = Settings(app)
            val carName = settings.vehicleDisplayName.ifBlank { "Leapmotor C10" }
            val ipsArr = JSONArray()
            collectLocalIpv4Addresses().forEach { ipsArr.put(it) }
            val payload = JSONObject()
                .put("magic", BridgeConstants.UDP_DISCOVERY_REPLY_MAGIC)
                .put("port", BridgeConstants.TCP_PORT)
                .put("car", carName)
                .put("ver", BuildConfig.VERSION_NAME)
                .put("pairing", pairingActive.get())
                .put("ips", ipsArr)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val targets = LinkedHashSet<java.net.InetAddress>()
            runCatching {
                val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val addr = ia.address
                        if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                }
            }
            runCatching { targets.add(java.net.InetAddress.getByName("255.255.255.255")) }

            java.net.DatagramSocket().use { sock ->
                sock.broadcast = true
                for (t in targets) {
                    runCatching {
                        sock.send(java.net.DatagramPacket(payload, payload.size, t, BridgeConstants.UDP_DISCOVERY_PORT))
                    }
                }
            }
        }
    }

    /** Respondedor UDP :5298 para autodescubrimiento instantáneo en Hotspot móvil, Hotspot coche, Wi-Fi Direct o Wi-Fi local. */
    private fun runUdpDiscoveryLoop(app: Context) {
        while (running.get()) {
            try {
                val ds = java.net.DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(java.net.InetSocketAddress(BridgeConstants.UDP_DISCOVERY_PORT))
                    soTimeout = 2_000
                }
                udpSocket = ds
                Thread({
                    val delays = longArrayOf(0L, 700L, 1_100L)
                    for (delayMs in delays) {
                        if (delayMs > 0L) sleepQuietly(delayMs)
                        if (!running.get() || isConnected) break
                        broadcastReadyBeacon(app)
                    }
                }, "QonectaBridge-UdpBeacon").apply { isDaemon = true }.start()
                val buf = ByteArray(256)
                val pkt = java.net.DatagramPacket(buf, buf.size)
                while (running.get() && !ds.isClosed) {
                    try {
                        pkt.length = buf.size
                        ds.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val req = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                    if (req.startsWith(BridgeConstants.UDP_DISCOVERY_PROBE)) {
                        val settings = Settings(app)
                        val carName = settings.vehicleDisplayName.ifBlank { "Leapmotor C10" }
                        val ipsArr = JSONArray()
                        collectLocalIpv4Addresses().forEach { ipsArr.put(it) }
                        val reply = JSONObject()
                            .put("magic", BridgeConstants.UDP_DISCOVERY_REPLY_MAGIC)
                            .put("port", BridgeConstants.TCP_PORT)
                            .put("car", carName)
                            .put("ver", BuildConfig.VERSION_NAME)
                            .put("pairing", pairingActive.get())
                            .put("ips", ipsArr)
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                        runCatching {
                            ds.send(java.net.DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    AppLog.w("[CompanionBridge] UDP discovery retry: ${e.message}")
                    sleepQuietly(3_000L)
                }
            } finally {
                runCatching { udpSocket?.close() }
                udpSocket = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runBtAcceptLoop(app: Context, insecure: Boolean) {
        // Pequeño respiro inicial para no competir con el arranque del handshake Bluetooth de AA/CarPlay
        sleepQuietly(if (insecure) 400L else 1_200L)
        while (running.get()) {
            try {
                val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    if (insecure) {
                        lastErrorText = app.getString(R.string.qc_bt_perm_missing)
                        refreshStatus()
                    }
                    sleepQuietly(5_000L)
                    continue
                }
                val adapter = BluetoothHelper.getBluetoothAdapter(app)
                if (adapter == null || !adapter.isEnabled) {
                    if (insecure) {
                        lastErrorText = app.getString(R.string.qy_car_bt_off)
                        refreshStatus()
                    }
                    sleepQuietly(5_000L)
                    continue
                }
                // Si el handshake WPP inalámbrico de Android Auto está en curso, esperar 2 s
                val aaStatus = AapService.wirelessStatusText.value.orEmpty().lowercase()
                if (aaStatus.contains("handshake") || aaStatus.contains("bluetooth")) {
                    sleepQuietly(2_000L)
                }
                val ss = if (insecure) {
                    adapter.listenUsingInsecureRfcommWithServiceRecord(
                        BridgeConstants.RFCOMM_INSECURE_NAME,
                        BridgeConstants.RFCOMM_INSECURE_UUID,
                    )
                } else {
                    adapter.listenUsingRfcommWithServiceRecord(
                        BridgeConstants.RFCOMM_NAME,
                        BridgeConstants.RFCOMM_UUID,
                    )
                }
                if (insecure) btInsecureServer = ss else btServer = ss
                btReady = true
                lastErrorText = ""
                AppLog.i("[CompanionBridge] BT RFCOMM (${if (insecure) "insecure" else "secure"}) listening")
                refreshStatus()
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({
                        runCatching {
                            val ch = LineChannel(sock.inputStream, sock.outputStream) {
                                runCatching { sock.close() }
                            }
                            handleClientChannel(app, ch, transport = "Bluetooth")
                        }.onFailure { runCatching { sock.close() } }
                    }, "QonectaBridge-BtClient").apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    AppLog.w("[CompanionBridge] BT RFCOMM (${if (insecure) "insecure" else "secure"}) retry: ${e.message}")
                    if (insecure && btServer == null) {
                        btReady = false
                        lastErrorText = e.message.orEmpty()
                        refreshStatus()
                    }
                    sleepQuietly(5_000L)
                }
            } finally {
                if (insecure) {
                    runCatching { btInsecureServer?.close() }
                    btInsecureServer = null
                } else {
                    runCatching { btServer?.close() }
                    btServer = null
                }
                if (btServer == null && btInsecureServer == null) {
                    btReady = false
                }
            }
        }
    }

    fun collectLocalIpv4Addresses(): List<String> {
        val found = LinkedHashSet<String>()
        runCatching {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val host = a.hostAddress?.trim().orEmpty()
                        if (host.isNotBlank() && !host.startsWith("127.")) {
                            found.add(host)
                        }
                    }
                }
            }
        }
        return found.sortedByDescending { ip ->
            when {
                ip.startsWith("192.168.49.") -> 4
                ip.startsWith("192.168.") -> 3
                ip.startsWith("10.") -> 2
                ip.startsWith("172.") -> 1
                else -> 0
            }
        }
    }


    private fun handleClientChannel(app: Context, channel: LineChannel, transport: String) {
        val reg = ensureRegistry(app)
        val settings = Settings(app)
        val carName = settings.vehicleDisplayName.ifBlank { "Leapmotor C10" }
        // Core: only the report for support. Every other request gets the bridge's "not supported".
        val session = BridgeServerSession(
            channel = channel,
            transport = transport,
            auth = reg,
            carName = carName,
            carAppVersion = BuildConfig.VERSION_NAME,
            carVersionCode = BuildConfig.VERSION_CODE,
            logsProvider = { maxLines -> collectRedactedLogs(app, maxLines) },
        )

        val accepted = runCatching { session.handshake() }.getOrDefault(false)
        if (!accepted) {
            channel.close()
            refreshStatus()
            return
        }

        // A successful pairing turns the bridge on for good and closes the pairing window.
        if (pairingActive.getAndSet(false)) {
            settings.btCompanionEnabled = true
        }

        // Wi-Fi beats Bluetooth; a new client replaces a dead session.
        val prev = activeSession
        if (prev != null && !prev.channel.isClosed) {
            if (prev.transport == "Wi-Fi" && transport == "Bluetooth") {
                AppLog.i("[CompanionBridge] Keeping faster Wi-Fi session over secondary BT client")
                channel.close()
                return
            }
            runCatching { prev.channel.close() }
        }

        activeSession = session
        AppLog.i("[CompanionBridge] Core: connected to ${session.deviceName} via $transport")
        refreshStatus()
        try {
            session.runLoop()
        } finally {
            if (activeSession === session) {
                activeSession = null
                refreshStatus()
            }
            AppLog.i("[CompanionBridge] Core: disconnected from ${session.deviceName} ($transport)")
        }
    }

    /** The same redacted report as Settings › Diagnostics, plus the CarPlay session log tail. */
    private fun collectRedactedLogs(app: Context, maxLines: Int): Pair<String, String> {
        val combined = buildString {
            append(DiagnosticReport.build(app))
            val cpDir = File(app.filesDir, "session_logs")
            val cpLog = com.shilapi.xcertplay.SessionLogFile.REPORT_NAMES
                .map { File(cpDir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
            if (cpLog != null) {
                runCatching {
                    val tail = cpLog.readLines().takeLast(120)
                    if (tail.isNotEmpty()) {
                        appendLine()
                        appendLine("--- CarPlay Session Log (${cpLog.name}, last ${tail.size} lines) ---")
                        tail.forEach { appendLine(it) }
                    }
                }
            }
        }
        val lines = combined.lines()
        val keep = maxLines.coerceAtLeast(100)
        val trimmed = if (lines.size > keep) {
            lines.take(80) + listOf("... (${lines.size - keep} lines skipped) ...") + lines.takeLast(keep - 80)
        } else lines
        return "qonecta-core-diag-${System.currentTimeMillis()}.txt" to trimmed.joinToString("\n")
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }.getOrNull()

    private fun refreshStatus() {
        val s = activeSession?.takeIf { !it.channel.isClosed }
        val pairedCount = registry?.pairedDevices()?.size ?: 0
        val phase = when {
            s != null -> Phase.CONNECTED
            pairingActive.get() -> Phase.PAIRING
            running.get() -> Phase.LISTENING
            else -> Phase.DISABLED
        }
        _status.value = _status.value.copy(
            phase = phase,
            transport = s?.transport.orEmpty(),
            deviceName = s?.deviceName.orEmpty(),
            pairedCount = pairedCount,
            lastError = lastErrorText,
            localIps = if (running.get()) collectLocalIpv4Addresses() else emptyList(),
            tcpListening = tcpReady,
            btListening = btReady,
        )
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
