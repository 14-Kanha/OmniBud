package com.omnibud.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.omnibud.app.audio.AutoDuckingMonitor
import com.omnibud.app.audio.OpusAudioPlayer
import com.omnibud.app.data.BluetoothMatchOutcome
import com.omnibud.app.data.DevicePrefs
import com.omnibud.app.media.MediaControlBridge
import com.omnibud.app.network.DiscoveryClient
import com.omnibud.app.protocol.DiscoveredPc
import com.omnibud.app.protocol.ProtocolConstants
import com.omnibud.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

data class BridgeUiState(
    val discoveredPcs: List<DiscoveredPc> = emptyList(),
    val isConnected: Boolean = false,
    val isAuthenticated: Boolean = false,
    val isStreaming: Boolean = false,
    val twsConnected: Boolean = false,
    val connectedTwsName: String? = null,
    val pinRequired: Boolean = false,
    val pairError: String? = null,
    val connectedPcName: String? = null,
    val switchingMode: String = "endpoint_mute",
    val silenceWarning: String? = null,
    val streamGain: Float = 1.0f,
    val duckMultiplier: Float = 1.0f,
    val autoDuckingEnabled: Boolean = true,
    val audioLevel: Float = 0f,
    val latencyMs: Int = 0,
    val jitterBufferMs: Int = ProtocolConstants.DEFAULT_JITTER_BUFFER_MS,
    val statusText: String = "Idle — ready to discover PC"
)

/**
 * Persistent foreground service enforcing:
 * - Strict TWS-only audio gate (NEVER plays PC audio on phone speakers)
 * - Auto-start when an allowed TWS is already connected on startup/auth
 * - Instant stop & return to laptop speakers on A2DP disconnect
 * - Quick-switch notification action ("Switch to Laptop Speakers" <-> "Switch to TWS")
 */
class AudioBridgeService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(0, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private lateinit var prefs: DevicePrefs
    private lateinit var audioManager: AudioManager
    private lateinit var discoveryClient: DiscoveryClient
    private lateinit var audioPlayer: OpusAudioPlayer
    private lateinit var duckingMonitor: AutoDuckingMonitor

    private var wifiLock: WifiManager.WifiLock? = null
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var activePc: DiscoveredPc? = null
    private var a2dpProxy: BluetoothA2dp? = null

    @Volatile
    private var manualSpeakerOverride = false

    @Volatile
    private var lastTwsConnected = false

    @Volatile
    private var lastTwsName: String? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }) {
                evaluateCurrentTwsState(autoStartIfAllowed = true)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }) {
                evaluateCurrentTwsState(autoStartIfAllowed = false)
            }
        }
    }

    // Dynamic receiver ensures instant A2DP disconnect even when Android caches connectedDevices briefly.
    private val dynamicBtReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            val mac = runCatching { device?.address }.getOrNull()
            val name = runCatching { device?.name }.getOrNull()

            when (intent.action) {
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        manualSpeakerOverride = false
                        evaluateCurrentTwsState(autoStartIfAllowed = true)
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        evaluateCurrentTwsState(
                            autoStartIfAllowed = false,
                            excludedMac = mac,
                            excludedName = name
                        )
                        scheduleDisconnectRecheck()
                    }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    evaluateCurrentTwsState(
                        autoStartIfAllowed = false,
                        excludedMac = mac,
                        excludedName = name
                    )
                    scheduleDisconnectRecheck()
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    manualSpeakerOverride = false
                    evaluateCurrentTwsState(autoStartIfAllowed = true)
                }
            }
        }
    }

    private fun scheduleDisconnectRecheck() {
        mainHandler.postDelayed({
            evaluateCurrentTwsState(autoStartIfAllowed = false)
        }, 450L)
    }

    override fun onCreate() {
        super.onCreate()
        prefs = DevicePrefs(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        discoveryClient = DiscoveryClient(this)

        audioPlayer = OpusAudioPlayer(
            onSessionIdReady = { sessionId ->
                duckingMonitor.ownAudioSessionId = sessionId
            },
            onEffectiveGainChanged = { streamGain, duckMult ->
                _uiState.update { it.copy(streamGain = streamGain, duckMultiplier = duckMult) }
            },
            onAudioLevelChanged = { level ->
                _uiState.update { it.copy(audioLevel = level) }
            }
        ).apply {
            jitterBufferMs = prefs.jitterBufferMs
        }

        duckingMonitor = AutoDuckingMonitor(
            context = this,
            hasExternalPlayingMediaSession = {
                MediaControlBridge.instance?.hasExternalPlayingSession() == true
            },
            isOwnStreamPlaying = { audioPlayer.isPlaying },
            onDuckStateChanged = { shouldDuck ->
                audioPlayer.setDucking(shouldDuck && prefs.autoDuckingEnabled)
            }
        )

        MediaControlBridge.onMediaStateListener = { payload ->
            sendJson(payload)
        }

        _uiState.update {
            it.copy(
                jitterBufferMs = prefs.jitterBufferMs,
                autoDuckingEnabled = prefs.autoDuckingEnabled,
                connectedPcName = prefs.pairedPcName
            )
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Ready — waiting for TWS & PC"))
        acquireWifiLock()
        duckingMonitor.start()

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        registerDynamicBluetoothReceiver()
        bindA2dpProfileProxy()
        evaluateCurrentTwsState(autoStartIfAllowed = false)

        refreshDiscovery()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCOVER -> refreshDiscovery()
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST) ?: return START_STICKY
                val port = intent.getIntExtra(EXTRA_PORT, ProtocolConstants.CONTROL_WS_PORT)
                val pcId = intent.getStringExtra(EXTRA_PC_ID) ?: host
                val pcName = intent.getStringExtra(EXTRA_PC_NAME) ?: host
                connectToPc(DiscoveredPc(pcId, pcName, host, port))
            }
            ACTION_SUBMIT_PIN -> submitPairingPin(intent.getStringExtra(EXTRA_PIN).orEmpty())
            ACTION_START_STREAM, ACTION_SWITCH_TO_TWS -> {
                manualSpeakerOverride = false
                evaluateCurrentTwsState(autoStartIfAllowed = false)
                if (lastTwsConnected) {
                    requestStartStream()
                } else {
                    _uiState.update { it.copy(statusText = "No allowed TWS connected — audio stays on laptop") }
                }
            }
            ACTION_STOP_STREAM, ACTION_SWITCH_TO_LAPTOP -> {
                manualSpeakerOverride = true
                requestStopStream("switched_to_laptop")
            }
            ACTION_BT_TRIGGER_START -> {
                manualSpeakerOverride = false
                val hintedName = intent.getStringExtra(EXTRA_BT_NAME)
                val hintedMac = intent.getStringExtra(EXTRA_BT_MAC)
                if (prefs.evaluateBluetoothDevice(hintedMac, hintedName) == BluetoothMatchOutcome.TRIGGER_STREAM) {
                    setTwsState(connected = true, name = hintedName ?: hintedMac ?: "Bluetooth TWS")
                    ensureConnectedOrAutoStart()
                } else {
                    evaluateCurrentTwsState(autoStartIfAllowed = true)
                }
            }
            ACTION_BT_TRIGGER_STOP -> {
                val droppedMac = intent.getStringExtra(EXTRA_BT_MAC)
                val droppedName = intent.getStringExtra(EXTRA_BT_NAME)
                evaluateCurrentTwsState(
                    autoStartIfAllowed = false,
                    excludedMac = droppedMac,
                    excludedName = droppedName
                )
                scheduleDisconnectRecheck()
            }
            ACTION_RECHECK_TWS -> {
                evaluateCurrentTwsState(autoStartIfAllowed = !manualSpeakerOverride)
            }
            ACTION_SET_JITTER_MS -> {
                val ms = intent.getIntExtra(EXTRA_JITTER_MS, ProtocolConstants.DEFAULT_JITTER_BUFFER_MS)
                prefs.jitterBufferMs = ms
                audioPlayer.jitterBufferMs = ms
                _uiState.update { it.copy(jitterBufferMs = prefs.jitterBufferMs) }
            }
            ACTION_SET_AUTO_DUCKING -> {
                val enabled = intent.getBooleanExtra(EXTRA_AUTO_DUCKING, true)
                prefs.autoDuckingEnabled = enabled
                _uiState.update { it.copy(autoDuckingEnabled = enabled) }
                if (!enabled) audioPlayer.setDucking(false)
                else duckingMonitor.reevaluate()
            }
            ACTION_DISCONNECT -> disconnectWs("user_disconnect")
            ACTION_UNPAIR -> {
                prefs.clearPairing()
                disconnectWs("unpaired")
                _uiState.update { it.copy(connectedPcName = null, statusText = "Unpaired — select a PC to pair") }
            }
            ACTION_SHUTDOWN -> {
                requestStopStream("service_stopped")
                disconnectWs("service_stopped")
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun bindA2dpProfileProxy() {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btManager.adapter ?: return
        runCatching {
            adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = proxy as BluetoothA2dp
                        evaluateCurrentTwsState(autoStartIfAllowed = !manualSpeakerOverride)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = null
                        evaluateCurrentTwsState(autoStartIfAllowed = false)
                    }
                }
            }, BluetoothProfile.A2DP)
        }
    }

    private fun registerDynamicBluetoothReceiver() {
        val filter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(dynamicBtReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(dynamicBtReceiver, filter)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findConnectedAllowedTws(
        excludedMac: String? = null,
        excludedName: String? = null
    ): Pair<Boolean, String?> {
        val exclMac = excludedMac?.trim()?.uppercase().orEmpty().let { if (it == "02:00:00:00:00:00") "" else it }
        val exclName = excludedName?.trim().orEmpty()

        fun isExcluded(mac: String?, name: String?): Boolean {
            val m = mac?.trim()?.uppercase().orEmpty().let { if (it == "02:00:00:00:00:00") "" else it }
            val n = name?.trim().orEmpty()
            if (exclMac.isNotEmpty() && m.isNotEmpty()) return exclMac == m
            return exclName.isNotEmpty() && n.isNotEmpty() && exclName.equals(n, ignoreCase = true)
        }

        val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

        // 1. Primary: BluetoothA2dp connected devices (gives exact MAC + Name for dual-key matching)
        if (hasBtPerm) {
            val a2dpDevices = runCatching { a2dpProxy?.connectedDevices.orEmpty() }.getOrDefault(emptyList())
                .filterNot { isExcluded(runCatching { it.address }.getOrNull(), runCatching { it.name }.getOrNull()) }
            for (dev in a2dpDevices) {
                val mac = runCatching { dev.address }.getOrNull()
                val name = runCatching { dev.name }.getOrNull()
                if (prefs.evaluateBluetoothDevice(mac, name) == BluetoothMatchOutcome.TRIGGER_STREAM) {
                    return true to (name?.takeIf { it.isNotBlank() } ?: mac ?: "Bluetooth TWS")
                }
            }
            if (a2dpDevices.isNotEmpty()) {
                return false to null
            }
        }

        // 2. Fallback: AudioManager active A2DP output devices (excluding the just-disconnected TWS)
        val a2dpOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            .filterNot { isExcluded(runCatching { it.address }.getOrNull(), it.productName?.toString()) }
        for (out in a2dpOutputs) {
            val mac = runCatching { out.address }.getOrNull()
            val name = out.productName?.toString()
            if (prefs.evaluateBluetoothDevice(mac, name) == BluetoothMatchOutcome.TRIGGER_STREAM) {
                return true to (name?.takeIf { it.isNotBlank() } ?: "Bluetooth TWS")
            }
        }

        return false to null
    }

    private fun evaluateCurrentTwsState(
        autoStartIfAllowed: Boolean,
        excludedMac: String? = null,
        excludedName: String? = null
    ) {
        val (connected, name) = findConnectedAllowedTws(excludedMac, excludedName)
        setTwsState(connected, name)

        if (!connected) {
            // Instant fail-safe: ALWAYS notify PC to stop & unmute laptop speakers even if local playback just stopped.
            audioPlayer.stop()
            sendJson(mapOf("type" to "tws_state", "connected" to false, "deviceName" to ""))
            sendJson(mapOf("type" to "stop_stream", "reason" to "tws_disconnected"))
            _uiState.update {
                it.copy(
                    isStreaming = false,
                    silenceWarning = null,
                    statusText = if (it.isAuthenticated) "TWS disconnected — audio back on laptop" else "No allowed TWS connected"
                )
            }
            updateNotification(
                if (_uiState.value.isAuthenticated) "No TWS connected — PC on laptop speakers"
                else "Ready — waiting for TWS & PC"
            )
            return
        }

        if (autoStartIfAllowed && !manualSpeakerOverride) {
            ensureConnectedOrAutoStart()
        } else {
            refreshNotification()
        }
    }

    private fun setTwsState(connected: Boolean, name: String?) {
        val changed = connected != lastTwsConnected || name != lastTwsName
        lastTwsConnected = connected
        lastTwsName = name
        _uiState.update { it.copy(twsConnected = connected, connectedTwsName = name) }
        if (changed && _uiState.value.isAuthenticated) {
            sendTwsStateToPc()
        }
    }

    private fun sendTwsStateToPc() {
        sendJson(
            mapOf(
                "type" to "tws_state",
                "connected" to lastTwsConnected,
                "deviceName" to (lastTwsName ?: "")
            )
        )
    }

    private fun ensureConnectedOrAutoStart() {
        if (!lastTwsConnected) return
        if (_uiState.value.isAuthenticated) {
            sendTwsStateToPc()
            if (!_uiState.value.isStreaming && !manualSpeakerOverride) {
                requestStartStream()
            }
        } else if (webSocket == null) {
            val savedHost = prefs.pairedPcHost
            if (!savedHost.isNullOrBlank() && !prefs.authToken.isNullOrBlank()) {
                connectToPc(
                    DiscoveredPc(
                        pcId = prefs.pairedPcId ?: savedHost,
                        pcName = prefs.pairedPcName ?: savedHost,
                        host = savedHost,
                        wsPort = ProtocolConstants.CONTROL_WS_PORT
                    )
                )
            } else {
                refreshDiscovery()
            }
        }
    }

    private fun refreshDiscovery() {
        _uiState.update { it.copy(statusText = "Searching Wi-Fi LAN for OmniBud PC...") }
        discoveryClient.startMdns { pcs ->
            _uiState.update { it.copy(discoveredPcs = pcs) }
            autoReconnectIfPaired(pcs)
        }
        serviceScope.launch {
            delay(1000)
            discoveryClient.runUdpBroadcastFallback { pcs ->
                _uiState.update { it.copy(discoveredPcs = pcs) }
                autoReconnectIfPaired(pcs)
            }
        }
    }

    private fun autoReconnectIfPaired(pcs: List<DiscoveredPc>) {
        if (_uiState.value.isConnected || webSocket != null) return
        val pairedId = prefs.pairedPcId ?: return
        if (prefs.authToken.isNullOrBlank()) return
        val match = pcs.firstOrNull { it.pcId == pairedId } ?: return
        connectToPc(match)
    }

    private fun formatUrlHost(rawHost: String): String {
        val clean = rawHost.substringBefore('%').trim().removeSurrounding("[", "]")
        return if (clean.contains(':')) "[$clean]" else clean
    }

    private fun connectToPc(pc: DiscoveredPc) {
        disconnectWs("switching_pc")
        activePc = pc
        val formattedHost = formatUrlHost(pc.host)
        val url = "http://$formattedHost:${pc.wsPort}/ws/"
        _uiState.update {
            it.copy(
                connectedPcName = pc.pcName,
                pinRequired = false,
                pairError = null,
                statusText = "Connecting to ${pc.pcName}..."
            )
        }

        val request = runCatching { Request.Builder().url(url).build() }.getOrElse { err ->
            _uiState.update { it.copy(statusText = "Invalid PC address (${pc.host}): ${err.message}") }
            return
        }

        runCatching {
            webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    _uiState.update { it.copy(isConnected = true, statusText = "Authenticating...") }
                    val storedToken = prefs.authToken
                    val samePc = prefs.pairedPcId == pc.pcId
                    if (!storedToken.isNullOrBlank() && samePc) {
                        sendJson(
                            mapOf(
                                "type" to "auth",
                                "deviceId" to prefs.getOrCreateDeviceId(),
                                "deviceName" to Build.MODEL,
                                "authToken" to storedToken
                            )
                        )
                    } else {
                        sendJson(
                            mapOf(
                                "type" to "pair_request",
                                "deviceId" to prefs.getOrCreateDeviceId(),
                                "deviceName" to Build.MODEL
                            )
                        )
                    }
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    handleControlMessage(text)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    handleDisconnected("Connection closed")
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    handleDisconnected("Disconnected: ${t.message ?: "network error"}")
                }
            })
        }.onFailure { err ->
            _uiState.update { it.copy(statusText = "Connection error: ${err.message}") }
        }
    }

    private fun handleControlMessage(text: String) {
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
        when (obj.get("type")?.asString) {
            "pair_pin_required" -> {
                val pcName = obj.get("pcName")?.asString ?: activePc?.pcName ?: "Windows PC"
                _uiState.update {
                    it.copy(
                        pinRequired = true,
                        pairError = null,
                        connectedPcName = pcName,
                        statusText = "Enter the 4-digit PIN shown on $pcName"
                    )
                }
            }

            "pair_result" -> {
                val ok = obj.get("ok")?.asBoolean == true
                if (ok) {
                    val token = obj.get("authToken")?.asString.orEmpty()
                    val pcName = obj.get("pcName")?.asString ?: activePc?.pcName ?: "Windows PC"
                    prefs.authToken = token
                    prefs.pairedPcId = activePc?.pcId
                    prefs.pairedPcName = pcName
                    prefs.pairedPcHost = activePc?.host
                    onAuthenticated(pcName)
                } else {
                    val err = obj.get("error")?.asString ?: "Pairing failed"
                    _uiState.update { it.copy(pairError = err) }
                }
            }

            "auth_result" -> {
                val ok = obj.get("ok")?.asBoolean == true
                if (ok) {
                    val gain = obj.get("streamGain")?.asFloat ?: 1.0f
                    audioPlayer.setStreamGain(gain)
                    onAuthenticated(activePc?.pcName ?: prefs.pairedPcName ?: "Windows PC")
                } else {
                    prefs.clearPairing()
                    sendJson(
                        mapOf(
                            "type" to "pair_request",
                            "deviceId" to prefs.getOrCreateDeviceId(),
                            "deviceName" to Build.MODEL
                        )
                    )
                }
            }

            "stream_started" -> {
                // Hard phone-speaker safeguard: refuse to play if no allowed TWS is connected right now.
                val (twsNow, twsName) = findConnectedAllowedTws()
                setTwsState(twsNow, twsName)
                if (!twsNow) {
                    audioPlayer.stop()
                    sendJson(mapOf("type" to "stop_stream", "reason" to "tws_not_connected"))
                    return
                }

                val sessionId = obj.get("sessionId")?.asLong ?: return
                val mode = obj.get("switchingMode")?.asString ?: "endpoint_mute"
                val host = activePc?.host ?: prefs.pairedPcHost ?: return
                audioPlayer.jitterBufferMs = prefs.jitterBufferMs
                audioPlayer.start(host, sessionId, ProtocolConstants.AUDIO_UDP_PORT)
                duckingMonitor.reevaluate()
                _uiState.update {
                    it.copy(
                        isStreaming = true,
                        switchingMode = mode,
                        silenceWarning = null,
                        statusText = "Streaming PC audio → ${twsName ?: "TWS"}"
                    )
                }
                refreshNotification()
            }

            "stream_stopped" -> {
                audioPlayer.stop()
                _uiState.update {
                    it.copy(
                        isStreaming = false,
                        silenceWarning = null,
                        statusText = if (it.isAuthenticated) {
                            if (lastTwsConnected) "On laptop speakers (TWS ready)" else "No TWS connected — PC on laptop speakers"
                        } else {
                            "Disconnected"
                        }
                    )
                }
                refreshNotification()
            }

            "switch_output" -> {
                when (obj.get("target")?.asString) {
                    "laptop" -> {
                        manualSpeakerOverride = true
                        audioPlayer.stop()
                        _uiState.update { it.copy(isStreaming = false, statusText = "On laptop speakers (TWS ready)") }
                        refreshNotification()
                    }
                    "tws" -> {
                        manualSpeakerOverride = false
                        evaluateCurrentTwsState(autoStartIfAllowed = true)
                    }
                }
            }

            "set_stream_gain" -> {
                val gain = obj.get("gain")?.asFloat ?: return
                audioPlayer.setStreamGain(gain)
            }

            "set_auto_ducking" -> {
                val enabled = obj.get("enabled")?.asBoolean ?: return
                prefs.autoDuckingEnabled = enabled
                _uiState.update { it.copy(autoDuckingEnabled = enabled) }
                if (!enabled) audioPlayer.setDucking(false)
                else duckingMonitor.reevaluate()
            }

            "heartbeat_ack" -> {
                val sentTs = obj.get("ts")?.asLong ?: return
                val rtt = (System.currentTimeMillis() - sentTs).coerceIn(0, 999).toInt()
                _uiState.update { it.copy(latencyMs = rtt) }
                sendJson(mapOf("type" to "latency_report", "latencyMs" to rtt))
            }

            "switching_mode_changed" -> {
                val mode = obj.get("switchingMode")?.asString ?: "endpoint_mute"
                _uiState.update { it.copy(switchingMode = mode, silenceWarning = null) }
            }

            "loopback_silence_warning" -> {
                val active = obj.get("active")?.asBoolean == true
                val msg = if (active) obj.get("message")?.asString else null
                _uiState.update { it.copy(silenceWarning = msg) }
            }

            "media_command" -> {
                val cmd = obj.get("command")?.asString ?: return
                MediaControlBridge.instance?.executeCommand(cmd)
            }

            "set_phone_volume" -> {
                val vol = obj.get("volume")?.asFloat ?: return
                MediaControlBridge.instance?.setPhoneMediaVolume(vol)
            }
        }
    }

    private fun onAuthenticated(pcName: String) {
        activePc?.host?.let { prefs.pairedPcHost = it }
        val (twsNow, twsName) = findConnectedAllowedTws()
        lastTwsConnected = twsNow
        lastTwsName = twsName
        _uiState.update {
            it.copy(
                isAuthenticated = true,
                pinRequired = false,
                pairError = null,
                connectedPcName = pcName,
                twsConnected = twsNow,
                connectedTwsName = twsName,
                statusText = if (twsNow) "Connected to $pcName · TWS ready" else "Connected to $pcName · No TWS (laptop speakers)"
            )
        }
        startHeartbeatLoop()
        sendTwsStateToPc()
        MediaControlBridge.instance?.pushCurrentState()

        // Auto-start immediately if an allowed TWS is already connected!
        if (twsNow && !manualSpeakerOverride) {
            requestStartStream()
        }
        refreshNotification()
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                sendJson(
                    mapOf(
                        "type" to "heartbeat",
                        "ts" to System.currentTimeMillis()
                    )
                )
                delay(ProtocolConstants.HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun submitPairingPin(pin: String) {
        sendJson(
            mapOf(
                "type" to "pair_submit",
                "deviceId" to prefs.getOrCreateDeviceId(),
                "pin" to pin.trim()
            )
        )
    }

    private fun requestStartStream() {
        // Strict TWS-only gate on Android side.
        val (twsNow, twsName) = findConnectedAllowedTws()
        setTwsState(twsNow, twsName)
        if (!twsNow) return

        sendTwsStateToPc()
        sendJson(
            mapOf(
                "type" to "start_stream",
                "udpPort" to ProtocolConstants.AUDIO_UDP_PORT,
                "jitterBufferMs" to prefs.jitterBufferMs
            )
        )
    }

    private fun requestStopStream(reason: String) {
        audioPlayer.stop()
        sendJson(mapOf("type" to "stop_stream", "reason" to reason))
        _uiState.update {
            it.copy(
                isStreaming = false,
                silenceWarning = null,
                statusText = if (it.isAuthenticated && lastTwsConnected) "On laptop speakers (TWS ready)" else it.statusText
            )
        }
        refreshNotification()
    }

    private fun disconnectWs(reason: String) {
        heartbeatJob?.cancel()
        heartbeatJob = null
        audioPlayer.stop()
        runCatching { webSocket?.close(1000, reason) }
        webSocket = null
        _uiState.update {
            it.copy(
                isConnected = false,
                isAuthenticated = false,
                isStreaming = false,
                pinRequired = false,
                silenceWarning = null
            )
        }
        refreshNotification()
    }

    private fun handleDisconnected(status: String) {
        heartbeatJob?.cancel()
        heartbeatJob = null
        audioPlayer.stop()
        webSocket = null
        _uiState.update {
            it.copy(
                isConnected = false,
                isAuthenticated = false,
                isStreaming = false,
                pinRequired = false,
                silenceWarning = null,
                statusText = status
            )
        }
        updateNotification(status)
    }

    private fun sendJson(payload: Any) {
        runCatching { webSocket?.send(gson.toJson(payload)) }
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "OmniBud:LowLatencyAudio").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OmniBud Wireless Audio",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun refreshNotification() {
        val state = _uiState.value
        val text = when {
            state.isStreaming -> "Streaming PC → ${state.connectedTwsName ?: "TWS"} · ${prefs.jitterBufferMs} ms"
            state.isAuthenticated && state.twsConnected -> "On laptop speakers · ${state.connectedTwsName ?: "TWS"} ready"
            state.isAuthenticated -> "No TWS connected — PC on laptop speakers"
            else -> state.statusText
        }
        updateNotification(text)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("OmniBud")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)

        val state = _uiState.value
        if (state.isAuthenticated) {
            if (state.isStreaming) {
                val laptopIntent = PendingIntent.getService(
                    this,
                    1,
                    Intent(this, AudioBridgeService::class.java).setAction(ACTION_SWITCH_TO_LAPTOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(0, "Switch to Laptop Speakers", laptopIntent)
            } else if (state.twsConnected) {
                val twsIntent = PendingIntent.getService(
                    this,
                    2,
                    Intent(this, AudioBridgeService::class.java).setAction(ACTION_SWITCH_TO_TWS),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(0, "Switch to TWS", twsIntent)
            }
        }

        return builder.build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        MediaControlBridge.onMediaStateListener = null
        heartbeatJob?.cancel()
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        runCatching { unregisterReceiver(dynamicBtReceiver) }
        a2dpProxy?.let { proxy ->
            runCatching {
                val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                btManager?.adapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
            }
        }
        discoveryClient.stopMdns()
        duckingMonitor.stop()
        audioPlayer.stop()
        runCatching { webSocket?.close(1000, "destroyed") }
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "omnibud_audio_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_DISCOVER = "com.omnibud.app.action.DISCOVER"
        const val ACTION_CONNECT = "com.omnibud.app.action.CONNECT"
        const val ACTION_SUBMIT_PIN = "com.omnibud.app.action.SUBMIT_PIN"
        const val ACTION_START_STREAM = "com.omnibud.app.action.START_STREAM"
        const val ACTION_STOP_STREAM = "com.omnibud.app.action.STOP_STREAM"
        const val ACTION_SWITCH_TO_LAPTOP = "com.omnibud.app.action.SWITCH_TO_LAPTOP"
        const val ACTION_SWITCH_TO_TWS = "com.omnibud.app.action.SWITCH_TO_TWS"
        const val ACTION_BT_TRIGGER_START = "com.omnibud.app.action.BT_TRIGGER_START"
        const val ACTION_BT_TRIGGER_STOP = "com.omnibud.app.action.BT_TRIGGER_STOP"
        const val ACTION_RECHECK_TWS = "com.omnibud.app.action.RECHECK_TWS"
        const val ACTION_SET_JITTER_MS = "com.omnibud.app.action.SET_JITTER_MS"
        const val ACTION_SET_AUTO_DUCKING = "com.omnibud.app.action.SET_AUTO_DUCKING"
        const val ACTION_DISCONNECT = "com.omnibud.app.action.DISCONNECT"
        const val ACTION_UNPAIR = "com.omnibud.app.action.UNPAIR"
        const val ACTION_SHUTDOWN = "com.omnibud.app.action.SHUTDOWN"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PC_ID = "extra_pc_id"
        const val EXTRA_PC_NAME = "extra_pc_name"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_JITTER_MS = "extra_jitter_ms"
        const val EXTRA_AUTO_DUCKING = "extra_auto_ducking"
        const val EXTRA_BT_NAME = "extra_bt_name"
        const val EXTRA_BT_MAC = "extra_bt_mac"

        private val _uiState = MutableStateFlow(BridgeUiState())
        val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()
    }
}
