package com.tuancr.idotmatrix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri

/**
 * One track at a time on the phone speaker. Prepares in the background, takes the audio focus
 * while it plays (a call or another player pauses it) and pauses when headphones are pulled.
 * Use it from the main thread; the callbacks arrive there too.
 */
class MusicPlayer(context: Context, private val events: Events) {

    interface Events {
        fun onLoaded(title: String, artist: String, durationMs: Int)
        fun onPlayingChanged(playing: Boolean)
        fun onCompleted()
        fun onError(message: String)
    }

    private val context = context.applicationContext
    private val audioManager = this.context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change -> if (change < 0 && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) pause() }
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pause()
    }
    private var noisyRegistered = false

    private var player: MediaPlayer? = null
    private var prepared = false

    var title: String? = null
        private set
    var artist: String = ""
        private set

    val isLoaded: Boolean get() = prepared
    val isPlaying: Boolean get() = prepared && player?.isPlaying == true
    val positionMs: Int get() = if (prepared) player?.currentPosition ?: 0 else 0
    val durationMs: Int get() = if (prepared) (player?.duration ?: 0).coerceAtLeast(0) else 0
    val audioSessionId: Int get() = player?.audioSessionId ?: 0

    fun load(uri: Uri, title: String, artist: String, playWhenReady: Boolean) {
        releasePlayer()
        this.title = title
        this.artist = artist
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(attributes)
            next.setDataSource(context, uri)
            next.setOnPreparedListener {
                if (player !== next) return@setOnPreparedListener
                prepared = true
                events.onLoaded(title, artist, durationMs)
                if (playWhenReady) play()
            }
            next.setOnCompletionListener {
                // a queued completion of a replaced player must not touch the new track
                if (player !== next) return@setOnCompletionListener
                stopListening()
                events.onPlayingChanged(false)
                events.onCompleted()
            }
            next.setOnErrorListener { _, what, extra ->
                if (player === next) {
                    releasePlayer()
                    events.onPlayingChanged(false)
                    events.onError("Could not play \"$title\" ($what/$extra).")
                }
                true
            }
            next.prepareAsync()
        } catch (e: Exception) {
            releasePlayer()
            events.onError("Could not play \"$title\": ${e.message}")
        }
    }

    fun play() {
        val current = player?.takeIf { prepared } ?: return
        if (audioManager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            events.onError("Another app is using the sound right now.")
            return
        }
        if (!noisyRegistered) {
            context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            noisyRegistered = true
        }
        current.start()
        events.onPlayingChanged(true)
    }

    fun pause() {
        if (!isPlaying) return
        player?.pause()
        stopListening()
        events.onPlayingChanged(false)
    }

    fun stop() {
        pause()
        seekTo(0)
    }

    fun seekTo(positionMs: Int) {
        if (prepared) player?.seekTo(positionMs)
    }

    fun release() {
        releasePlayer()
        title = null
        artist = ""
    }

    private fun releasePlayer() {
        stopListening()
        prepared = false
        player?.release()
        player = null
    }

    private fun stopListening() {
        audioManager.abandonAudioFocusRequest(focusRequest)
        if (noisyRegistered) {
            context.unregisterReceiver(noisyReceiver)
            noisyRegistered = false
        }
    }
}
