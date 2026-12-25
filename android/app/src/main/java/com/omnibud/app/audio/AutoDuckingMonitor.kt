package com.omnibud.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import java.lang.reflect.Method

/**
 * Loop-safe smart auto-ducking monitor:
 * - Monitors external audio via AudioManager.AudioPlaybackCallback.
 * - Filters out OmniBud's own AudioTrack.audioSessionId AND package UID (Process.myUid()).
 * - Monitors incoming/active calls via OnModeChangedListener (API 31+) or PhoneStateListener (API 29-30).
 * - Reports ducking state changes to OpusAudioPlayer (200 ms ramp to 30%, 500 ms restore to 100%).
 */
class AutoDuckingMonitor(
    context: Context,
    private val hasExternalPlayingMediaSession: () -> Boolean,
    private val isOwnStreamPlaying: () -> Boolean,
    private val onDuckStateChanged: (shouldDuck: Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telephonyManager = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val myUid = Process.myUid()

    @Volatile
    var ownAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

    @Volatile
    private var inCallOrRingtone = false

    @Volatile
    private var externalPlaybackActive = false

    @Volatile
    private var lastReportedDuck = false

    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null

    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private val restoreRunnable = Runnable {
        if (!inCallOrRingtone && !externalPlaybackActive) {
            emitDuckState(false)
        }
    }

    // Cached reflection handles for @SystemApi AudioPlaybackConfiguration methods.
    private val getSessionIdMethod: Method? = runCatching {
        AudioPlaybackConfiguration::class.java.getMethod("getSessionId")
    }.getOrNull()
    private val getClientUidMethod: Method? = runCatching {
        AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
    }.getOrNull()
    private val getPlayerStateMethod: Method? = runCatching {
        AudioPlaybackConfiguration::class.java.getMethod("getPlayerState")
    }.getOrNull()

    fun start() {
        stop()

        // 1. External playback monitoring (loop-safe)
        val callback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                evaluatePlaybackConfigs(configs)
            }
        }
        playbackCallback = callback
        audioManager.registerAudioPlaybackCallback(callback, mainHandler)
        evaluatePlaybackConfigs(audioManager.activePlaybackConfigurations)

        // 2. Incoming / active call monitoring
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                updateCallMode(mode)
            }
            modeChangedListener = listener
            audioManager.addOnModeChangedListener(appContext.mainExecutor, listener)
            updateCallMode(audioManager.mode)
        } else {
            @Suppress("DEPRECATION")
            val phoneListener = object : PhoneStateListener() {
                @Deprecated("Used as API 29-30 fallback")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    inCallOrRingtone = state == TelephonyManager.CALL_STATE_RINGING ||
                        state == TelephonyManager.CALL_STATE_OFFHOOK
                    reconcileDucking()
                }
            }
            legacyPhoneStateListener = phoneListener
            @Suppress("DEPRECATION")
            runCatching {
                telephonyManager?.listen(phoneListener, PhoneStateListener.LISTEN_CALL_STATE)
            }
            updateCallMode(audioManager.mode)
        }
    }

    fun reevaluate() {
        runCatching {
            evaluatePlaybackConfigs(audioManager.activePlaybackConfigurations)
        }
    }

    private fun updateCallMode(mode: Int) {
        inCallOrRingtone = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        reconcileDucking()
    }

    private fun evaluatePlaybackConfigs(configs: List<AudioPlaybackConfiguration>) {
        var inspectedAnyIdentity = false
        var foundExternal = false

        for (cfg in configs) {
            val playerState = runCatching { getPlayerStateMethod?.invoke(cfg) as? Int }.getOrNull()
            // When player state is readable, ignore paused/stopped/released configs (PLAYER_STATE_STARTED == 2).
            if (playerState != null && playerState != PLAYER_STATE_STARTED) continue

            val cfgSessionId = runCatching { getSessionIdMethod?.invoke(cfg) as? Int }.getOrNull()
            val cfgUid = runCatching { getClientUidMethod?.invoke(cfg) as? Int }.getOrNull()

            if (cfgSessionId != null || cfgUid != null) {
                inspectedAnyIdentity = true
                // CRITICAL: Explicitly ignore OmniBud's own AudioTrack session ID and package UID.
                val isOwnSession = ownAudioSessionId > 0 && cfgSessionId == ownAudioSessionId
                val isOwnUid = cfgUid != null && cfgUid == myUid
                if (isOwnSession || isOwnUid) continue

                foundExternal = true
                break
            }
        }

        if (!inspectedAnyIdentity) {
            // Hardened OS fallback when @SystemApi getters are hidden:
            // Combine active MediaSession state (excluding our package) with config count check.
            val externalSessionPlaying = hasExternalPlayingMediaSession()
            val ownPlaying = isOwnStreamPlaying()
            val onlyOurMediaConfig = ownPlaying &&
                configs.size == 1 &&
                configs[0].audioAttributes.usage == AudioAttributes.USAGE_MEDIA &&
                configs[0].audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_MUSIC
            foundExternal = externalSessionPlaying || (configs.isNotEmpty() && !onlyOurMediaConfig && !(ownPlaying && configs.size <= 1))
        }

        externalPlaybackActive = foundExternal
        reconcileDucking()
    }

    private fun reconcileDucking() {
        val shouldDuck = inCallOrRingtone || externalPlaybackActive
        if (shouldDuck) {
            mainHandler.removeCallbacks(restoreRunnable)
            emitDuckState(true)
        } else {
            // 500 ms hysteresis before restoring PC stream volume to 100%.
            mainHandler.removeCallbacks(restoreRunnable)
            mainHandler.postDelayed(restoreRunnable, RESTORE_DELAY_MS)
        }
    }

    private fun emitDuckState(shouldDuck: Boolean) {
        if (shouldDuck != lastReportedDuck) {
            lastReportedDuck = shouldDuck
            onDuckStateChanged(shouldDuck)
        }
    }

    fun stop() {
        mainHandler.removeCallbacks(restoreRunnable)
        playbackCallback?.let {
            runCatching { audioManager.unregisterAudioPlaybackCallback(it) }
        }
        playbackCallback = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeChangedListener?.let {
                runCatching { audioManager.removeOnModeChangedListener(it) }
            }
            modeChangedListener = null
        } else {
            @Suppress("DEPRECATION")
            legacyPhoneStateListener?.let {
                runCatching { telephonyManager?.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
            legacyPhoneStateListener = null
        }

        inCallOrRingtone = false
        externalPlaybackActive = false
        lastReportedDuck = false
    }

    private companion object {
        const val PLAYER_STATE_STARTED = 2
        const val RESTORE_DELAY_MS = 500L
    }
}
