package com.omnibud.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import com.omnibud.app.protocol.AudioPacket
import com.omnibud.app.protocol.ProtocolConstants
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Receives raw Opus frames over UDP 49154, orders them in a configurable jitter buffer (10–100 ms),
 * decodes via Android built-in MediaCodec (audio/opus), and plays via low-latency AudioTrack
 * with NO AudioFocus request so simultaneous playback alongside other apps works seamlessly.
 */
class OpusAudioPlayer(
    private val onSessionIdReady: (Int) -> Unit,
    private val onEffectiveGainChanged: (streamGain: Float, duckMultiplier: Float) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit = {}
) {
    @Volatile
    var jitterBufferMs: Int = ProtocolConstants.DEFAULT_JITTER_BUFFER_MS
        set(value) {
            field = value.coerceIn(ProtocolConstants.MIN_JITTER_BUFFER_MS, ProtocolConstants.MAX_JITTER_BUFFER_MS)
        }

    @Volatile
    private var streamGain: Float = 1.0f

    @Volatile
    private var duckTarget: Float = 1.0f

    @Volatile
    private var duckCurrent: Float = 1.0f

    @Volatile
    private var running = false

    private var socket: DatagramSocket? = null
    private var codec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var rxThread: Thread? = null
    private var playThread: Thread? = null
    private var gainThread: Thread? = null

    private val bufferLock = Object()
    private val jitterMap = TreeMap<Long, AudioPacket>()
    private var nextExpectedSeq = 0L
    private var primed = false

    val isPlaying: Boolean
        get() = running

    fun setStreamGain(gain: Float) {
        streamGain = gain.coerceIn(0f, 1f)
        applyVolumeImmediate()
    }

    fun setDucking(shouldDuck: Boolean) {
        duckTarget = if (shouldDuck) DUCK_MULTIPLIER else 1.0f
    }

    fun start(expectedHost: String, expectedSessionId: Long, udpPort: Int = ProtocolConstants.AUDIO_UDP_PORT) {
        stop()

        val expectedAddr = runCatching { InetAddress.getByName(expectedHost) }.getOrNull()
        val sampleRate = ProtocolConstants.SAMPLE_RATE
        val channels = ProtocolConstants.CHANNELS
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO

        val minTrackBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        // Low-latency AudioTrack: NO AudioFocus request so PC audio mixes with Spotify/YouTube.
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minTrackBytes, sampleRate * channels * 2 * 40 / 1000))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack = track
        onSessionIdReady(track.audioSessionId)
        duckCurrent = duckTarget
        applyVolumeImmediate()
        track.play()

        val decoder = createOpusDecoder(sampleRate, channels)
        codec = decoder

        val udpSocket = DatagramSocket(udpPort).apply {
            reuseAddress = true
            receiveBufferSize = 128 * 1024
            soTimeout = 100
        }
        socket = udpSocket

        synchronized(bufferLock) {
            jitterMap.clear()
            nextExpectedSeq = 0L
            primed = false
        }

        running = true

        rxThread = thread(name = "OmniBud-UdpRx", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val rxBuf = ByteArray(2048)
            while (running) {
                try {
                    val dp = DatagramPacket(rxBuf, rxBuf.size)
                    udpSocket.receive(dp)
                    if (expectedAddr != null && dp.address != expectedAddr) continue
                    val packet = AudioPacket.parse(dp.data, dp.length) ?: continue
                    if (packet.sessionId != expectedSessionId) continue

                    synchronized(bufferLock) {
                        if (packet.flags and 0x0001 != 0) {
                            jitterMap.clear()
                            nextExpectedSeq = packet.sequenceNumber
                            primed = false
                        }
                        if (packet.sequenceNumber >= nextExpectedSeq) {
                            jitterMap[packet.sequenceNumber] = packet
                            // Cap runaway queue latency (~200 ms)
                            while (jitterMap.size > 12) {
                                jitterMap.pollFirstEntry()
                            }
                        }
                        bufferLock.notifyAll()
                    }
                } catch (_: SocketTimeoutException) {
                    // Check running flag.
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }

        playThread = thread(name = "OmniBud-DecodePlay", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val info = MediaCodec.BufferInfo()
            val pcmOut = ByteArray(8192)

            while (running) {
                val packet = takeNextPacket()
                if (packet != null) {
                    queueToDecoder(decoder, packet)
                }
                drainDecoderToTrack(decoder, info, track, pcmOut)
            }
        }

        gainThread = thread(name = "OmniBud-GainRamp", isDaemon = true) {
            // Smooth ramp: 1.0 -> 0.30 in 200 ms (10 steps of 20 ms)
            val stepMs = 20L
            val maxDelta = (1.0f - DUCK_MULTIPLIER) / (RAMP_DURATION_MS / stepMs.toFloat())
            while (running) {
                val target = duckTarget
                val current = duckCurrent
                if (current != target) {
                    val next = if (target < current) {
                        max(target, current - maxDelta)
                    } else {
                        (current + maxDelta).coerceAtMost(target)
                    }
                    duckCurrent = next
                    applyVolumeImmediate()
                }
                try {
                    Thread.sleep(stepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun takeNextPacket(): AudioPacket? {
        synchronized(bufferLock) {
            val targetPackets = max(1, (jitterBufferMs + 10) / ProtocolConstants.FRAME_DURATION_MS)
            if (!primed) {
                if (jitterMap.size < targetPackets) {
                    runCatching { bufferLock.wait(15) }
                    if (jitterMap.size < targetPackets) return null
                }
                primed = true
                nextExpectedSeq = jitterMap.firstKey()
            }

            if (jitterMap.isEmpty()) {
                primed = false
                runCatching { bufferLock.wait(15) }
                return null
            }

            val exact = jitterMap.remove(nextExpectedSeq)
            if (exact != null) {
                nextExpectedSeq++
                return exact
            }

            // Packet missing: wait briefly up to half frame if buffer has slack, otherwise skip ahead.
            if (jitterMap.size <= targetPackets) {
                runCatching { bufferLock.wait(10) }
                val late = jitterMap.remove(nextExpectedSeq)
                if (late != null) {
                    nextExpectedSeq++
                    return late
                }
            }

            val earliest = jitterMap.pollFirstEntry() ?: return null
            nextExpectedSeq = earliest.key + 1
            return earliest.value
        }
    }

    private fun queueToDecoder(decoder: MediaCodec, packet: AudioPacket) {
        runCatching {
            val inIdx = decoder.dequeueInputBuffer(5_000)
            if (inIdx >= 0) {
                val inBuf = decoder.getInputBuffer(inIdx) ?: return
                inBuf.clear()
                inBuf.put(packet.payload)
                val ptsUs = (packet.timestamp * 1_000_000L) / ProtocolConstants.SAMPLE_RATE
                decoder.queueInputBuffer(inIdx, 0, packet.payload.size, ptsUs, 0)
            }
        }
    }

    private fun drainDecoderToTrack(
        decoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        track: AudioTrack,
        pcmOut: ByteArray
    ) {
        runCatching {
            while (running) {
                val outIdx = decoder.dequeueOutputBuffer(info, 2_000)
                if (outIdx < 0) break
                val outBuf = decoder.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    var remaining = info.size
                    var sumSq = 0.0
                    var sampleCount = 0
                    while (remaining > 0 && running) {
                        val chunk = minOf(remaining, pcmOut.size)
                        outBuf.get(pcmOut, 0, chunk)
                        track.write(pcmOut, 0, chunk, AudioTrack.WRITE_BLOCKING)
                        var idx = 0
                        while (idx + 1 < chunk) {
                            val s = ((pcmOut[idx + 1].toInt() shl 8) or (pcmOut[idx].toInt() and 0xFF)).toShort()
                            val n = s / 32768.0
                            sumSq += n * n
                            sampleCount++
                            idx += 8 // Subsample lightly for zero CPU overhead
                        }
                        remaining -= chunk
                    }
                    if (sampleCount > 0) {
                        val rms = kotlin.math.sqrt(sumSq / sampleCount).toFloat()
                        onAudioLevelChanged((rms * 4.0f).coerceIn(0f, 1f))
                    }
                }
                decoder.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun applyVolumeImmediate() {
        val effective = (streamGain * duckCurrent).coerceIn(0f, 1f)
        runCatching { audioTrack?.setVolume(effective) }
        onEffectiveGainChanged(streamGain, duckCurrent)
    }

    private fun createOpusDecoder(sampleRate: Int, channels: Int): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels)

        // csd-0: RFC 7845 OpusHead identification header (19 bytes, little-endian numeric fields)
        val preSkipSamples: Short = 312
        val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1.toByte())            // version
            put(channels.toByte())     // channel count
            putShort(preSkipSamples)   // pre-skip in 48 kHz samples
            putInt(sampleRate)         // input sample rate
            putShort(0.toShort())      // output gain (Q7.8 dB)
            put(0.toByte())            // channel mapping family 0 (mono/stereo)
            flip()
        }
        format.setByteBuffer("csd-0", opusHead)

        // csd-1: pre-skip in nanoseconds (8-byte native-endian)
        val preSkipNs = (preSkipSamples.toLong() * 1_000_000_000L) / sampleRate
        val csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
            putLong(preSkipNs)
            flip()
        }
        format.setByteBuffer("csd-1", csd1)

        // csd-2: seek pre-roll in nanoseconds (8-byte native-endian)
        val csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
            putLong(80_000_000L)
            flip()
        }
        format.setByteBuffer("csd-2", csd2)

        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(format, null, null, 0)
            start()
        }
    }

    fun stop() {
        running = false
        synchronized(bufferLock) { bufferLock.notifyAll() }

        runCatching { socket?.close() }
        socket = null

        rxThread?.interrupt()
        playThread?.interrupt()
        gainThread?.interrupt()
        runCatching { rxThread?.join(250) }
        runCatching { playThread?.join(250) }
        runCatching { gainThread?.join(250) }
        rxThread = null
        playThread = null
        gainThread = null

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null

        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        onAudioLevelChanged(0f)
    }

    private companion object {
        const val DUCK_MULTIPLIER = 0.30f // 30% volume (70% reduction)
        const val RAMP_DURATION_MS = 200f
    }
}
