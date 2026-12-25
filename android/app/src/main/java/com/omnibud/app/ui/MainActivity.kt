package com.omnibud.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.omnibud.app.data.BluetoothDeviceEntry
import com.omnibud.app.data.DevicePrefs
import com.omnibud.app.data.UnlistedDeviceRule
import com.omnibud.app.media.MediaControlBridge
import com.omnibud.app.protocol.DiscoveredPc
import com.omnibud.app.protocol.ProtocolConstants
import com.omnibud.app.service.AudioBridgeService
import com.omnibud.app.ui.components.BluetoothRuleSegmentedControl
import com.omnibud.app.ui.components.BtRuleChipState
import com.omnibud.app.ui.components.HardwareCard
import com.omnibud.app.ui.components.OmniBudPillVisualizer
import com.omnibud.app.ui.components.OmniSlider
import com.omnibud.app.ui.components.OmniSwitch
import com.omnibud.app.ui.components.TelemetryBadge
import com.omnibud.app.ui.theme.OmniBudTheme
import com.omnibud.app.ui.theme.OmniColors
import com.omnibud.app.ui.theme.OmniMonoFamily
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )

        ContextCompat.startForegroundService(this, Intent(this, AudioBridgeService::class.java))

        setContent {
            OmniBudTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(OmniColors.BgBlack)
                        .safeDrawingPadding(),
                    color = OmniColors.BgBlack
                ) {
                    OmniBudDashboard()
                }
            }
        }
    }
}

@Composable
private fun OmniBudDashboard() {
    val context = LocalContext.current
    val prefs = remember { DevicePrefs(context) }
    val uiState by AudioBridgeService.uiState.collectAsState()

    var inclusionList by remember { mutableStateOf(prefs.getInclusionList()) }
    var exclusionList by remember { mutableStateOf(prefs.getExclusionList()) }
    var unlistedRule by remember { mutableStateOf(prefs.unlistedRule) }
    var bondedDevices by remember { mutableStateOf(loadBondedBluetoothDevices(context)) }
    var pinInput by remember { mutableStateOf("") }

    var hasBtPerm by remember { mutableStateOf(hasBluetoothConnectPermission(context)) }
    val notifAccessGranted = MediaControlBridge.isPermissionGranted(context)
    val batteryExempt = isIgnoringBatteryOptimizations(context)

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasBtPerm = hasBluetoothConnectPermission(context)
        bondedDevices = loadBondedBluetoothDevices(context)
    }

    LaunchedEffect(Unit) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothConnectPermission(context)) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.READ_PHONE_STATE)
            }
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    fun sendServiceAction(action: String, extras: Intent.() -> Unit = {}) {
        val intent = Intent(context, AudioBridgeService::class.java).apply {
            this.action = action
            extras()
        }
        ContextCompat.startForegroundService(context, intent)
    }

    // Modal 4-digit PIN pairing dialog so it always opens directly in front of the user.
    if (uiState.pinRequired) {
        AlertDialog(
            onDismissRequest = { sendServiceAction(AudioBridgeService.ACTION_DISCONNECT) },
            containerColor = OmniColors.SurfaceDark,
            titleContentColor = OmniColors.OmniWhite,
            textContentColor = OmniColors.OmniWhite,
            shape = RoundedCornerShape(12.dp),
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("PAIRING CODE", style = MaterialTheme.typography.labelSmall, color = OmniColors.OmniMint)
                    Text(
                        text = uiState.connectedPcName ?: "Windows PC",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter the 4-digit PIN shown in the OmniBud Windows tray flyout.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) pinInput = it },
                        label = { Text("4-DIGIT PIN", style = MaterialTheme.typography.labelSmall) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = OmniColors.OmniEmerald,
                            unfocusedBorderColor = OmniColors.OmniSlate,
                            focusedTextColor = OmniColors.OmniWhite,
                            unfocusedTextColor = OmniColors.OmniWhite,
                            cursorColor = OmniColors.OmniMint
                        )
                    )
                    uiState.pairError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = OmniColors.OmniMint)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        sendServiceAction(AudioBridgeService.ACTION_SUBMIT_PIN) {
                            putExtra(AudioBridgeService.EXTRA_PIN, pinInput)
                        }
                        pinInput = ""
                    },
                    enabled = pinInput.length == 4,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = OmniColors.OmniEmerald,
                        contentColor = OmniColors.OmniWhite,
                        disabledContainerColor = OmniColors.SurfaceElevated,
                        disabledContentColor = OmniColors.OmniSlate
                    ),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("VERIFY PIN", fontFamily = OmniMonoFamily, fontSize = 11.sp, letterSpacing = 0.06.em)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pinInput = ""
                    sendServiceAction(AudioBridgeService.ACTION_DISCONNECT)
                }) {
                    Text("CANCEL", fontFamily = OmniMonoFamily, fontSize = 11.sp, color = OmniColors.OmniMuted)
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(OmniColors.BgBlack)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Brand Header Bar
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "OmniBud",
                        style = MaterialTheme.typography.headlineSmall,
                        color = OmniColors.OmniWhite
                    )
                    Text(
                        text = "WIRELESS AUDIO BRIDGE",
                        style = MaterialTheme.typography.labelSmall,
                        color = OmniColors.OmniMuted
                    )
                }
                val badgeText = when {
                    uiState.isStreaming && uiState.latencyMs > 0 -> "TWS LIVE · ${uiState.latencyMs} MS"
                    uiState.isStreaming -> "TWS CONNECTED"
                    else -> "LAPTOP SPEAKERS"
                }
                TelemetryBadge(text = badgeText, isActive = uiState.isStreaming)
            }
        }

        // Top Status Hero Card (5-Pill Visualizer + Active Host + Routing Target)
        item {
            HardwareCard(isActive = uiState.isStreaming) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    OmniBudPillVisualizer(
                        isActive = uiState.isStreaming,
                        audioLevel = uiState.audioLevel,
                        size = 76.dp
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = uiState.connectedPcName ?: "No PC Linked",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                uiState.isStreaming -> "Routing to: ${uiState.connectedTwsName ?: "TWS"}"
                                uiState.twsConnected -> "Idle: Laptop Speakers (${uiState.connectedTwsName ?: "TWS"} ready)"
                                else -> "Idle: Laptop Speakers"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uiState.isStreaming) OmniColors.OmniMint else OmniColors.OmniMuted
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TelemetryBadge(
                                text = "160 KBPS OPUS",
                                isActive = uiState.isStreaming
                            )
                            TelemetryBadge(
                                text = "${uiState.jitterBufferMs} MS",
                                isActive = false
                            )
                        }
                    }
                }

                // Effective Gain / Ducking Readout
                val effPct = (uiState.streamGain * uiState.duckMultiplier * 100).roundToInt()
                val duckTag = if (uiState.duckMultiplier < 0.99f) " · DUCKED ${(uiState.duckMultiplier * 100).roundToInt()}%" else ""
                Text(
                    text = "GAIN ${(uiState.streamGain * 100).roundToInt()}%  ·  OUTPUT $effPct%$duckTag",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (uiState.duckMultiplier < 0.99f) OmniColors.OmniMint else OmniColors.OmniMuted
                )

                uiState.silenceWarning?.let { warning ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(OmniColors.SurfaceElevated, RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    ) {
                        Text(warning, style = MaterialTheme.typography.bodySmall, color = OmniColors.OmniMint)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (uiState.isStreaming) sendServiceAction(AudioBridgeService.ACTION_SWITCH_TO_LAPTOP)
                            else sendServiceAction(AudioBridgeService.ACTION_SWITCH_TO_TWS)
                        },
                        enabled = uiState.isAuthenticated && (uiState.isStreaming || uiState.twsConnected),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (uiState.isStreaming) OmniColors.SurfaceElevated else OmniColors.OmniEmerald,
                            contentColor = OmniColors.OmniWhite,
                            disabledContainerColor = OmniColors.SurfaceElevated,
                            disabledContentColor = OmniColors.OmniSlate
                        ),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (uiState.isStreaming) "LAPTOP SPEAKERS" else "ROUTE TO TWS",
                            fontFamily = OmniMonoFamily,
                            fontSize = 11.sp,
                            letterSpacing = 0.06.em
                        )
                    }
                    OutlinedButton(
                        onClick = { sendServiceAction(AudioBridgeService.ACTION_DISCOVER) },
                        border = BorderStroke(1.dp, OmniColors.OmniSlate),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = OmniColors.OmniWhite),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("RESCAN", fontFamily = OmniMonoFamily, fontSize = 11.sp, letterSpacing = 0.06.em)
                    }
                    if (prefs.authToken != null) {
                        TextButton(onClick = { sendServiceAction(AudioBridgeService.ACTION_UNPAIR) }) {
                            Text("UNPAIR", fontFamily = OmniMonoFamily, fontSize = 11.sp, color = OmniColors.OmniMuted)
                        }
                    }
                }
            }
        }

        // Audio Behavior Card (Smart Auto-Ducking, Jitter Buffer, Unlisted BT Default)
        item {
            HardwareCard {
                Text("AUDIO BEHAVIOR", style = MaterialTheme.typography.labelSmall, color = OmniColors.OmniMint)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Smart Auto-Ducking (70%)", style = MaterialTheme.typography.bodyMedium)
                        Text("Ramp to 30% on external media or calls", style = MaterialTheme.typography.bodySmall)
                    }
                    OmniSwitch(
                        checked = uiState.autoDuckingEnabled,
                        onCheckedChange = { enabled ->
                            sendServiceAction(AudioBridgeService.ACTION_SET_AUTO_DUCKING) {
                                putExtra(AudioBridgeService.EXTRA_AUTO_DUCKING, enabled)
                            }
                        }
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Jitter Buffer", style = MaterialTheme.typography.bodyMedium)
                    TelemetryBadge(text = "${uiState.jitterBufferMs} MS", isActive = false)
                }
                OmniSlider(
                    value = uiState.jitterBufferMs.toFloat(),
                    onValueChange = { raw ->
                        val snapped = raw.roundToInt()
                            .coerceIn(ProtocolConstants.MIN_JITTER_BUFFER_MS, ProtocolConstants.MAX_JITTER_BUFFER_MS)
                        sendServiceAction(AudioBridgeService.ACTION_SET_JITTER_MS) {
                            putExtra(AudioBridgeService.EXTRA_JITTER_MS, snapped)
                        }
                    },
                    valueRange = ProtocolConstants.MIN_JITTER_BUFFER_MS.toFloat()..ProtocolConstants.MAX_JITTER_BUFFER_MS.toFloat()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Trigger Unlisted Bluetooth", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (unlistedRule == UnlistedDeviceRule.IGNORE) "Default: Ignore unlisted devices"
                            else "Auto-stream on any non-excluded BT device",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OmniSwitch(
                        checked = unlistedRule == UnlistedDeviceRule.AUTO_TRIGGER,
                        onCheckedChange = { checked ->
                            val next = if (checked) UnlistedDeviceRule.AUTO_TRIGGER else UnlistedDeviceRule.IGNORE
                            unlistedRule = next
                            prefs.unlistedRule = next
                            sendServiceAction(AudioBridgeService.ACTION_RECHECK_TWS)
                        }
                    )
                }
            }
        }

        // Discovered PCs
        if (uiState.discoveredPcs.isNotEmpty() || !uiState.isAuthenticated) {
            item {
                HardwareCard {
                    Text("LAN DISCOVERY", style = MaterialTheme.typography.labelSmall, color = OmniColors.OmniMint)
                    if (uiState.discoveredPcs.isEmpty()) {
                        Text(
                            "Searching for OmniBud companion on Wi-Fi...",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        uiState.discoveredPcs.forEach { pc ->
                            DiscoveredPcItem(pc = pc) {
                                sendServiceAction(AudioBridgeService.ACTION_CONNECT) {
                                    putExtra(AudioBridgeService.EXTRA_HOST, pc.host)
                                    putExtra(AudioBridgeService.EXTRA_PORT, pc.wsPort)
                                    putExtra(AudioBridgeService.EXTRA_PC_ID, pc.pcId)
                                    putExtra(AudioBridgeService.EXTRA_PC_NAME, pc.pcName)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bluetooth Device Rules List
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "BLUETOOTH DEVICE RULES (${inclusionList.size} INC · ${exclusionList.size} EXC)",
                    style = MaterialTheme.typography.labelSmall,
                    color = OmniColors.OmniMint
                )
                TextButton(onClick = { bondedDevices = loadBondedBluetoothDevices(context) }) {
                    Text("REFRESH", fontFamily = OmniMonoFamily, fontSize = 11.sp, color = OmniColors.OmniMuted)
                }
            }
        }

        if (bondedDevices.isEmpty()) {
            item {
                HardwareCard {
                    Text(
                        text = if (hasBtPerm) "No paired Bluetooth devices found." else "Grant Bluetooth permission below to list paired TWS devices.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        } else {
            items(bondedDevices, key = { "${it.macAddress}|${it.deviceName}" }) { dev ->
                val state = when {
                    prefs.matchesAny(inclusionList, dev) -> BtRuleChipState.INCLUDE
                    prefs.matchesAny(exclusionList, dev) -> BtRuleChipState.EXCLUDE
                    else -> BtRuleChipState.IGNORE
                }
                HardwareCard(isActive = state == BtRuleChipState.INCLUDE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = dev.deviceName.ifBlank { "Unnamed Device" },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = dev.macAddress.ifBlank { "MAC RESTRICTED" },
                                style = MaterialTheme.typography.labelSmall,
                                color = OmniColors.OmniMuted
                            )
                        }
                        BluetoothRuleSegmentedControl(
                            selected = state,
                            onSelect = { next ->
                                when (next) {
                                    BtRuleChipState.INCLUDE -> prefs.addOrUpdateInclusion(dev)
                                    BtRuleChipState.EXCLUDE -> prefs.addOrUpdateExclusion(dev)
                                    BtRuleChipState.IGNORE -> {
                                        prefs.removeFromInclusion(dev)
                                        prefs.removeFromExclusion(dev)
                                    }
                                }
                                inclusionList = prefs.getInclusionList()
                                exclusionList = prefs.getExclusionList()
                                sendServiceAction(AudioBridgeService.ACTION_RECHECK_TWS)
                            }
                        )
                    }
                }
            }
        }

        // Permissions & Background Reliability
        item {
            HardwareCard {
                Text("SYSTEM PERMISSIONS", style = MaterialTheme.typography.labelSmall, color = OmniColors.OmniMint)
                PermissionRow("Bluetooth Connect (API 31+)", hasBtPerm, "GRANT") {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                    }
                }
                PermissionRow("Notification Access (Media Deck)", notifAccessGranted, "OPEN") {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                PermissionRow("Battery Unrestricted", batteryExempt, "ALLOW") {
                    requestIgnoreBatteryOptimizations(context)
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }
}

@Composable
private fun DiscoveredPcItem(pc: DiscoveredPc, onConnect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(OmniColors.SurfaceElevated, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(pc.pcName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text("${pc.host}:${pc.wsPort} · ${pc.via.uppercase()}", style = MaterialTheme.typography.labelSmall)
        }
        Button(
            onClick = onConnect,
            colors = ButtonDefaults.buttonColors(
                containerColor = OmniColors.OmniEmerald,
                contentColor = OmniColors.OmniWhite
            ),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text("CONNECT", fontFamily = OmniMonoFamily, fontSize = 11.sp, letterSpacing = 0.06.em)
        }
    }
}

@Composable
private fun PermissionRow(
    label: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (granted) OmniColors.OmniWhite else OmniColors.OmniMuted,
            modifier = Modifier.weight(1f)
        )
        if (granted) {
            TelemetryBadge(text = "OK", isActive = true)
        } else {
            OutlinedButton(
                onClick = onAction,
                border = BorderStroke(1.dp, OmniColors.OmniSlate),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = OmniColors.OmniMint),
                shape = RoundedCornerShape(999.dp)
            ) {
                Text(actionLabel, fontFamily = OmniMonoFamily, fontSize = 10.sp, letterSpacing = 0.06.em)
            }
        }
    }
}

private fun hasBluetoothConnectPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    runCatching { context.startActivity(intent) }
}

@SuppressLint("MissingPermission")
private fun loadBondedBluetoothDevices(context: Context): List<BluetoothDeviceEntry> {
    if (!hasBluetoothConnectPermission(context)) return emptyList()
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return emptyList()
    val adapter = manager.adapter ?: return emptyList()
    return runCatching {
        adapter.bondedDevices.orEmpty().map {
            BluetoothDeviceEntry(
                macAddress = it.address.orEmpty(),
                deviceName = it.name.orEmpty()
            )
        }.sortedBy { it.deviceName.lowercase() }
    }.getOrDefault(emptyList())
}
