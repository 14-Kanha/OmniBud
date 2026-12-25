package com.omnibud.app.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.omnibud.app.protocol.ProtocolConstants
import java.util.UUID

enum class UnlistedDeviceRule {
    IGNORE,       // Default: ignore unlisted Bluetooth audio devices
    AUTO_TRIGGER  // Auto-start PC stream when an unlisted BT audio device connects
}

data class BluetoothDeviceEntry(
    val macAddress: String,
    val deviceName: String
)

enum class BluetoothMatchOutcome {
    TRIGGER_STREAM,
    IGNORE
}

class DevicePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("omnibud_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val listType = object : TypeToken<List<BluetoothDeviceEntry>>() {}.type

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    var pairedPcId: String?
        get() = prefs.getString(KEY_PAIRED_PC_ID, null)
        set(value) = prefs.edit().putString(KEY_PAIRED_PC_ID, value).apply()

    var pairedPcName: String?
        get() = prefs.getString(KEY_PAIRED_PC_NAME, null)
        set(value) = prefs.edit().putString(KEY_PAIRED_PC_NAME, value).apply()

    var pairedPcHost: String?
        get() = prefs.getString(KEY_PAIRED_PC_HOST, null)
        set(value) = prefs.edit().putString(KEY_PAIRED_PC_HOST, value).apply()

    var authToken: String?
        get() = prefs.getString(KEY_AUTH_TOKEN, null)
        set(value) = prefs.edit().putString(KEY_AUTH_TOKEN, value).apply()

    var jitterBufferMs: Int
        get() = prefs.getInt(KEY_JITTER_MS, ProtocolConstants.DEFAULT_JITTER_BUFFER_MS)
            .coerceIn(ProtocolConstants.MIN_JITTER_BUFFER_MS, ProtocolConstants.MAX_JITTER_BUFFER_MS)
        set(value) = prefs.edit()
            .putInt(KEY_JITTER_MS, value.coerceIn(ProtocolConstants.MIN_JITTER_BUFFER_MS, ProtocolConstants.MAX_JITTER_BUFFER_MS))
            .apply()

    var autoDuckingEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DUCKING_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DUCKING_ENABLED, value).apply()

    var unlistedRule: UnlistedDeviceRule
        get() {
            val raw = prefs.getString(KEY_UNLISTED_RULE, UnlistedDeviceRule.IGNORE.name)
            return runCatching { UnlistedDeviceRule.valueOf(raw ?: UnlistedDeviceRule.IGNORE.name) }
                .getOrDefault(UnlistedDeviceRule.IGNORE)
        }
        set(value) = prefs.edit().putString(KEY_UNLISTED_RULE, value.name).apply()

    fun getInclusionList(): List<BluetoothDeviceEntry> = loadList(KEY_INCLUSION_LIST)
    fun getExclusionList(): List<BluetoothDeviceEntry> = loadList(KEY_EXCLUSION_LIST)

    fun saveInclusionList(list: List<BluetoothDeviceEntry>) = saveList(KEY_INCLUSION_LIST, list)
    fun saveExclusionList(list: List<BluetoothDeviceEntry>) = saveList(KEY_EXCLUSION_LIST, list)

    fun addOrUpdateInclusion(entry: BluetoothDeviceEntry) {
        val norm = normalize(entry)
        saveExclusionList(getExclusionList().filterNot { matchesEntry(it, norm.macAddress, norm.deviceName) })
        val updated = getInclusionList().filterNot { matchesEntry(it, norm.macAddress, norm.deviceName) } + norm
        saveInclusionList(updated)
    }

    fun addOrUpdateExclusion(entry: BluetoothDeviceEntry) {
        val norm = normalize(entry)
        saveInclusionList(getInclusionList().filterNot { matchesEntry(it, norm.macAddress, norm.deviceName) })
        val updated = getExclusionList().filterNot { matchesEntry(it, norm.macAddress, norm.deviceName) } + norm
        saveExclusionList(updated)
    }

    fun removeFromInclusion(entry: BluetoothDeviceEntry) {
        saveInclusionList(getInclusionList().filterNot { matchesEntry(it, entry.macAddress, entry.deviceName) })
    }

    fun removeFromExclusion(entry: BluetoothDeviceEntry) {
        saveExclusionList(getExclusionList().filterNot { matchesEntry(it, entry.macAddress, entry.deviceName) })
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_AUTH_TOKEN)
            .remove(KEY_PAIRED_PC_ID)
            .remove(KEY_PAIRED_PC_HOST)
            .remove(KEY_PAIRED_PC_NAME)
            .apply()
    }

    /**
     * Dual-key Bluetooth matcher:
     * 1. Exclusion List always wins (MAC primary, Name secondary fallback when MAC is restricted/empty).
     * 2. Inclusion List triggers stream.
     * 3. Unlisted device obeys the global default rule (Ignore by default vs Auto-Trigger).
     */
    fun evaluateBluetoothDevice(macAddress: String?, deviceName: String?): BluetoothMatchOutcome {
        if (getExclusionList().any { matchesEntry(it, macAddress, deviceName) }) {
            return BluetoothMatchOutcome.IGNORE
        }
        if (getInclusionList().any { matchesEntry(it, macAddress, deviceName) }) {
            return BluetoothMatchOutcome.TRIGGER_STREAM
        }
        return when (unlistedRule) {
            UnlistedDeviceRule.AUTO_TRIGGER -> BluetoothMatchOutcome.TRIGGER_STREAM
            UnlistedDeviceRule.IGNORE -> BluetoothMatchOutcome.IGNORE
        }
    }

    fun matchesAny(list: List<BluetoothDeviceEntry>, candidate: BluetoothDeviceEntry): Boolean =
        list.any { matchesEntry(it, candidate.macAddress, candidate.deviceName) }

    private fun matchesEntry(entry: BluetoothDeviceEntry, mac: String?, name: String?): Boolean {
        val entryMac = normalizeMac(entry.macAddress)
        val candMac = normalizeMac(mac)
        if (entryMac.isNotEmpty() && candMac.isNotEmpty()) {
            return entryMac == candMac
        }
        // Fallback match by device name when hardware MAC access is restricted or missing.
        val entryName = entry.deviceName.trim()
        val candName = name?.trim().orEmpty()
        return entryName.isNotEmpty() && candName.isNotEmpty() && entryName.equals(candName, ignoreCase = true)
    }

    private fun normalize(entry: BluetoothDeviceEntry) = BluetoothDeviceEntry(
        macAddress = normalizeMac(entry.macAddress),
        deviceName = entry.deviceName.trim()
    )

    private fun normalizeMac(raw: String?): String {
        val clean = raw?.trim()?.uppercase().orEmpty()
        // Android returns 02:00:00:00:00:00 when MAC address access is redacted.
        return if (clean == "02:00:00:00:00:00") "" else clean
    }

    private fun loadList(key: String): List<BluetoothDeviceEntry> {
        val json = prefs.getString(key, null) ?: return emptyList()
        return runCatching<List<BluetoothDeviceEntry>> { gson.fromJson(json, listType) }.getOrDefault(emptyList())
    }

    private fun saveList(key: String, list: List<BluetoothDeviceEntry>) {
        prefs.edit().putString(key, gson.toJson(list)).apply()
    }

    private companion object {
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_PAIRED_PC_ID = "paired_pc_id"
        const val KEY_PAIRED_PC_NAME = "paired_pc_name"
        const val KEY_PAIRED_PC_HOST = "paired_pc_host"
        const val KEY_AUTH_TOKEN = "auth_token"
        const val KEY_JITTER_MS = "jitter_buffer_ms"
        const val KEY_AUTO_DUCKING_ENABLED = "auto_ducking_enabled"
        const val KEY_UNLISTED_RULE = "unlisted_rule"
        const val KEY_INCLUSION_LIST = "inclusion_list"
        const val KEY_EXCLUSION_LIST = "exclusion_list"
    }
}
