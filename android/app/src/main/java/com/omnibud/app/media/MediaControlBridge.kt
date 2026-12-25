package com.omnibud.app.media

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.view.KeyEvent
import com.omnibud.app.protocol.PhoneMediaPayload
import java.io.ByteArrayOutputStream

/**
 * NotificationListenerService + MediaSessionManager bridge that observes active phone media
 * metadata/album art/volume, pushes state updates to Windows, executes remote transport commands,
 * and exposes external playback checks for loop-safe auto-ducking fallback.
 */
class MediaControlBridge : NotificationListenerService() {
    private var sessionManager: MediaSessionManager? = null
    private var audioManager: AudioManager? = null
    private var activeControllers: List<MediaController> = emptyList()
    private var lastArtHash: Int = 0
    private var lastArtBase64: String? = null

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachControllers(controllers.orEmpty())
            pushCurrentState()
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            pushCurrentState()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            pushCurrentState()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager

        val component = ComponentName(this, MediaControlBridge::class.java)
        runCatching {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            attachControllers(sessionManager?.getActiveSessions(component).orEmpty())
        }
        pushCurrentState()
    }

    override fun onListenerDisconnected() {
        detachAll()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        detachAll()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun attachControllers(controllers: List<MediaController>) {
        detachAll()
        activeControllers = controllers
        for (controller in controllers) {
            runCatching { controller.registerCallback(controllerCallback) }
        }
    }

    private fun detachAll() {
        for (controller in activeControllers) {
            runCatching { controller.unregisterCallback(controllerCallback) }
        }
        activeControllers = emptyList()
    }

    private fun pickPrimaryController(): MediaController? {
        val external = activeControllers.filter { it.packageName != packageName }
        return external.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: external.firstOrNull()
    }

    fun hasExternalPlayingSession(): Boolean =
        activeControllers.any {
            it.packageName != packageName && it.playbackState?.state == PlaybackState.STATE_PLAYING
        }

    fun pushCurrentState() {
        val controller = pickPrimaryController()
        val metadata = controller?.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val isPlaying = controller?.playbackState?.state == PlaybackState.STATE_PLAYING

        val artBitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val artBase64 = encodeThumbnailCached(artBitmap)

        val payload = PhoneMediaPayload(
            title = title,
            artist = artist,
            isPlaying = isPlaying,
            albumArtBase64 = artBase64,
            phoneMediaVolume = getPhoneMediaVolume()
        )
        onMediaStateListener?.invoke(payload)
    }

    fun executeCommand(command: String) {
        val controller = pickPrimaryController()
        val controls = controller?.transportControls
        when (command) {
            "play_pause" -> {
                if (controller?.playbackState?.state == PlaybackState.STATE_PLAYING) {
                    controls?.pause() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                } else {
                    controls?.play() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                }
            }
            "play" -> controls?.play() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            "pause" -> controls?.pause() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "next" -> controls?.skipToNext() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            "previous" -> controls?.skipToPrevious() ?: dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        pushCurrentState()
    }

    fun setPhoneMediaVolume(normalizedVolume: Float) {
        val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (normalizedVolume.coerceIn(0f, 1f) * max).toInt()
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
        pushCurrentState()
    }

    private fun getPhoneMediaVolume(): Float {
        val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = audioManager ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun encodeThumbnailCached(bitmap: Bitmap?): String? {
        if (bitmap == null) {
            lastArtHash = 0
            lastArtBase64 = null
            return null
        }
        val hash = bitmap.generationId
        if (hash == lastArtHash && lastArtBase64 != null) {
            return lastArtBase64
        }
        return runCatching {
            val maxDim = 160
            val scale = minOf(maxDim.toFloat() / bitmap.width, maxDim.toFloat() / bitmap.height, 1f)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
            if (scaled !== bitmap) scaled.recycle()
            val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            lastArtHash = hash
            lastArtBase64 = encoded
            encoded
        }.getOrNull()
    }

    companion object {
        @Volatile
        var instance: MediaControlBridge? = null
            private set

        @Volatile
        var onMediaStateListener: ((PhoneMediaPayload) -> Unit)? = null

        fun isPermissionGranted(context: Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            return flat.contains(context.packageName)
        }
    }
}
