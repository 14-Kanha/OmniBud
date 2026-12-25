package com.omnibud.app.bluetooth

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.omnibud.app.data.BluetoothMatchOutcome
import com.omnibud.app.data.DevicePrefs
import com.omnibud.app.service.AudioBridgeService

/**
 * Monitors Bluetooth A2DP & ACL events and notifies AudioBridgeService instantly:
 * - Allowed TWS connects -> sync tws_state(true) + auto-start PC audio stream.
 * - Allowed TWS disconnects (instant on A2DP STATE_DISCONNECTED!) -> stop phone playback & return PC audio to laptop speakers.
 */
class BluetoothStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val mac = runCatching { device?.address }.getOrNull()
        val name = runCatching { device?.name }.getOrNull()
        val prefs = DevicePrefs(context)

        val isConnectedEvent = when (action) {
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTED -> true
                    BluetoothProfile.STATE_DISCONNECTED -> false
                    else -> return
                }
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            else -> return
        }

        if (isConnectedEvent && prefs.evaluateBluetoothDevice(mac, name) != BluetoothMatchOutcome.TRIGGER_STREAM) {
            return
        }

        // On disconnect, always notify service so it re-probes remaining A2DP devices immediately.
        val serviceIntent = Intent(context, AudioBridgeService::class.java).apply {
            this.action = if (isConnectedEvent) {
                AudioBridgeService.ACTION_BT_TRIGGER_START
            } else {
                AudioBridgeService.ACTION_BT_TRIGGER_STOP
            }
            putExtra(AudioBridgeService.EXTRA_BT_NAME, name ?: mac ?: "Bluetooth TWS")
            putExtra(AudioBridgeService.EXTRA_BT_MAC, mac.orEmpty())
        }

        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
