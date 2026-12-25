package com.omnibud.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

object ProtocolConstants {
    const val DISCOVERY_UDP_PORT = 49152
    const val CONTROL_WS_PORT = 49153
    const val AUDIO_UDP_PORT = 49154
    const val PROTOCOL_VERSION = 1

    const val MDNS_SERVICE_TYPE = "_omnibud._tcp."
    const val DISCOVER_REQUEST_MAGIC = "OMNIBUD_DISCOVER_V1"

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val FRAME_DURATION_MS = 20
    const val FRAME_SAMPLES_PER_CHANNEL = SAMPLE_RATE * FRAME_DURATION_MS / 1000 // 960
    const val UDP_HEADER_BYTES = 16
    const val MAX_OPUS_PAYLOAD_BYTES = 1276

    const val HEARTBEAT_INTERVAL_MS = 1000L
    const val DEFAULT_JITTER_BUFFER_MS = 30
    const val MIN_JITTER_BUFFER_MS = 10
    const val MAX_JITTER_BUFFER_MS = 100
}

data class DiscoveredPc(
    val pcId: String,
    val pcName: String,
    val host: String,
    val wsPort: Int = ProtocolConstants.CONTROL_WS_PORT,
    val via: String = "mDNS"
)

data class AudioPacket(
    val sequenceNumber: Long, // uint32 widened
    val timestamp: Long,      // uint32 widened
    val sessionId: Long,      // uint32 widened
    val flags: Int,
    val payload: ByteArray
) {
    companion object {
        fun parse(raw: ByteArray, length: Int): AudioPacket? {
            if (length < ProtocolConstants.UDP_HEADER_BYTES) return null
            val buf = ByteBuffer.wrap(raw, 0, length).order(ByteOrder.BIG_ENDIAN)
            val seq = buf.int.toLong() and 0xFFFF_FFFFL
            val ts = buf.int.toLong() and 0xFFFF_FFFFL
            val sessionId = buf.int.toLong() and 0xFFFF_FFFFL
            val payloadLen = buf.short.toInt() and 0xFFFF
            val flags = buf.short.toInt() and 0xFFFF
            if (payloadLen <= 0 ||
                payloadLen > ProtocolConstants.MAX_OPUS_PAYLOAD_BYTES ||
                ProtocolConstants.UDP_HEADER_BYTES + payloadLen > length
            ) {
                return null
            }
            val payload = ByteArray(payloadLen)
            System.arraycopy(raw, ProtocolConstants.UDP_HEADER_BYTES, payload, 0, payloadLen)
            return AudioPacket(seq, ts, sessionId, flags, payload)
        }
    }
}

data class PhoneMediaPayload(
    val type: String = "media_state",
    val title: String,
    val artist: String,
    val isPlaying: Boolean,
    val albumArtBase64: String?,
    val phoneMediaVolume: Float
)
