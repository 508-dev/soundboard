package dev.co508.soundboard.audio

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.util.EventLogger
import dev.co508.soundboard.BuildConfig
import dev.co508.soundboard.data.Sound
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Mixes any number of one-shot or looping sounds, each with its own gain.
 *
 * One [ExoPlayer] per sound (see `DECISIONS.md` → "Media3 ExoPlayer, One Player
 * Per Sound"). A player is created on play and kept while the sound is audible,
 * and after a one-shot ends so an effect re-triggers instantly. Pausing releases
 * it and remembers the position, so every resume starts from a fresh player
 * (see `DECISIONS.md` → "A Paused Sound Gives Up Its Player"). The only pause
 * that keeps players is a transient audio-focus loss, which resumes them
 * itself.
 *
 * **Threading:** ExoPlayer instances must be touched only from the thread that
 * built them. Every method here is main-thread-only, and the engine is built on
 * the main thread by [dev.co508.soundboard.SoundboardApp].
 *
 * **Audio focus** is requested once for the engine as a whole rather than per
 * player: N players each requesting focus would be N competing requests from
 * the same app, and the last one would win against its own siblings.
 */
@MainThread
class SoundboardEngine(
    private val context: Context,
) {
    private val players = mutableMapOf<String, ExoPlayer>()

    /** Gains last requested by the UI, kept so ducking can be applied on top. */
    private val gains = mutableMapOf<String, Float>()

    /** Where each paused sound resumes. A paused sound holds no player. */
    private val resumePositionsMs = mutableMapOf<String, Long>()

    private val _statuses = MutableStateFlow<Map<String, PlaybackStatus>>(emptyMap())

    /** Per-sound status, keyed by [Sound.id]. Absent means [PlaybackStatus.IDLE]. */
    val statuses: StateFlow<Map<String, PlaybackStatus>> = _statuses.asStateFlow()

    /**
     * Sounds paused by a transient focus loss, with the stage to restore when
     * focus returns. Observable because the foreground service must stay up
     * while any are waiting.
     */
    private val waitingForFocus = MutableStateFlow<Map<String, PlaybackStatus>>(emptyMap())

    /**
     * What the foreground service should mirror; see [EngineActivity].
     *
     * Recomputed from the current state on every change to either source,
     * rather than `combine`d: `combine` can pair a fresh value from one source
     * with a stale one from the other, and a stale empty waiting set next to
     * freshly paused statuses reads as silence and stops the service.
     */
    val activity: Flow<EngineActivity> =
        merge(_statuses, waitingForFocus)
            .map { currentActivity }
            .distinctUntilChanged()

    /** Synchronous read of [activity], for the service's first frame. */
    val currentActivity: EngineActivity
        get() = engineActivityOf(_statuses.value, waitingForFocus.value.keys)

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focus = AudioFocusHolder(audioManager, ::onFocusChanged)

    /** Multiplier applied to every player while another app has ducked us. */
    private var duckFactor = 1f

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Turns a transient focus loss that never ends into an ordinary pause. */
    private val focusWaitTimeout = Runnable { giveUpOnFocus() }

    /**
     * When the current focus wait began, on the elapsed-realtime clock. The
     * handler above runs on uptime, which stops during deep sleep, so a long
     * interruption with the screen off is caught here when focus returns.
     */
    private var waitingSinceMs = 0L

    /** True while any sound is audible. */
    private val isAnythingPlaying: Boolean
        get() = _statuses.value.any { it.value.isPlaying }

    fun play(sound: Sound) {
        // Ask first, so a refusal leaves no half-started player behind.
        if (!focus.request()) return
        players[sound.id]?.let { existing ->
            // A player that hit an error, or was stopped, stays idle and
            // ignores play(), so retrying needs a fresh one.
            if (existing.playerError != null || existing.playbackState == Player.STATE_IDLE) {
                players.remove(sound.id)
                existing.release()
            }
        }
        val player =
            players.getOrPut(sound.id) {
                buildPlayer(sound, startPositionMs = resumePositionsMs.remove(sound.id) ?: 0L)
            }
        gains[sound.id] = sound.gain
        player.volume = sound.gain * duckFactor
        player.repeatMode = Player.REPEAT_MODE_OFF
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        player.play()
        setStatus(sound.id, PlaybackStatus.PLAYING)
        stopWaitingForFocus(sound.id)
    }

    /**
     * Pauses one sound and releases its player, remembering the position.
     *
     * Releasing rather than keeping the player is deliberate: a player whose
     * output went silent stays silent across pause and play (issue #21), so a
     * resume has to start from a fresh one to be a reliable way out.
     */
    fun pause(id: String) {
        stopWaitingForFocus(id)
        if (!park(id)) return
        // An unavailable sound stays unavailable; pausing it must not present
        // it as a healthy, paused row.
        if (_statuses.value[id] != PlaybackStatus.UNAVAILABLE) {
            setStatus(id, PlaybackStatus.PAUSED)
        }
        abandonFocusIfSilent()
    }

    fun toggle(sound: Sound) {
        when ((_statuses.value[sound.id] ?: PlaybackStatus.IDLE).nextPlaybackAction()) {
            PlaybackAction.PLAY_ONCE -> play(sound)
            PlaybackAction.LOOP -> loop(sound.id)
            PlaybackAction.PAUSE -> pause(sound.id)
        }
    }

    /** Starts repeating a one-shot player without restarting or seeking it. */
    private fun loop(id: String) {
        val player = players[id] ?: return
        player.repeatMode = Player.REPEAT_MODE_ONE
        setStatus(id, PlaybackStatus.LOOPING)
    }

    /** Applies a new relative volume live, without interrupting playback. */
    fun setGain(
        id: String,
        gain: Float,
    ) {
        gains[id] = gain
        players[id]?.volume = gain * duckFactor
    }

    /**
     * Pauses every sound, including any waiting to resume after a focus loss.
     * Backs the notification's "Stop all" action.
     */
    fun pauseAll() {
        val audible = _statuses.value.filterValues { it.isPlaying }.keys
        (audible + waitingForFocus.value.keys).forEach(::pause)
    }

    /** Releases one sound's player — call when it is removed from the board. */
    fun release(id: String) {
        players.remove(id)?.release()
        gains.remove(id)
        resumePositionsMs.remove(id)
        stopWaitingForFocus(id)
        _statuses.value = _statuses.value - id
        abandonFocusIfSilent()
    }

    /** Releases everything. The engine is unusable afterwards. */
    fun releaseAll() {
        mainHandler.removeCallbacks(focusWaitTimeout)
        players.values.forEach(ExoPlayer::release)
        players.clear()
        gains.clear()
        resumePositionsMs.clear()
        waitingForFocus.value = emptyMap()
        _statuses.value = emptyMap()
        focus.abandon()
    }

    /**
     * Releases a sound's player, remembering where to resume it. Returns false
     * if it had no player.
     */
    private fun park(id: String): Boolean {
        val player = players.remove(id) ?: return false
        if (player.playerError == null && player.playbackState != Player.STATE_ENDED) {
            resumePositionsMs[id] = player.currentPosition
        }
        player.release()
        return true
    }

    private fun buildPlayer(
        sound: Sound,
        startPositionMs: Long,
    ): ExoPlayer {
        Log.i(TAG, "Building player for ${sound.id} (${sound.name}) at ${startPositionMs}ms")
        return ExoPlayer
            .Builder(context)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    // handleAudioFocus: false, because AudioFocusHolder owns
                    // one request for the whole engine. See AudioFocusHolder.
                    false,
                )
                repeatMode = Player.REPEAT_MODE_OFF
                setMediaItem(MediaItem.fromUri(sound.uri.toUri()), startPositionMs)
                if (BuildConfig.BUILD_TYPE != "release") {
                    // Debug and beta builds only: full player event trace in
                    // logcat, keyed by sound id, for diagnosing playback bugs.
                    addAnalyticsListener(EventLogger("$TAG/${sound.id.take(LOG_ID_LENGTH)}"))
                }
                addListener(
                    object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState != Player.STATE_ENDED) return
                            // One-shot sounds only: a looping player never ends.
                            setStatus(sound.id, PlaybackStatus.IDLE)
                            stopWaitingForFocus(sound.id)
                            abandonFocusIfSilent()
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            Log.w(TAG, "Player for ${sound.id} failed: ${error.errorCodeName}", error)
                            setStatus(sound.id, PlaybackStatus.UNAVAILABLE)
                            // A failed player ignores play(), so focus regain
                            // must not restore it as a silent "playing" row.
                            stopWaitingForFocus(sound.id)
                            abandonFocusIfSilent()
                        }
                    },
                )
                prepare()
            }
    }

    private fun setStatus(
        id: String,
        status: PlaybackStatus,
    ) {
        _statuses.value = _statuses.value + (id to status)
    }

    private fun stopWaitingForFocus(id: String) {
        if (id in waitingForFocus.value) waitingForFocus.value = waitingForFocus.value - id
    }

    private fun abandonFocusIfSilent() {
        if (isAnythingPlaying || waitingForFocus.value.isNotEmpty()) return
        mainHandler.removeCallbacks(focusWaitTimeout)
        focus.abandon()
    }

    private fun onFocusChanged(change: Int) {
        Log.i(TAG, "Audio focus change: $change")
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                mainHandler.removeCallbacks(focusWaitTimeout)
                pauseAll()
                // Permanent loss removes our request from the system's stack;
                // drop it here too so the next play asks again.
                focus.abandon()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val audible = _statuses.value.filterValues { it.isPlaying }
                if (audible.isEmpty()) return
                // Mark the set as waiting *before* pausing it: the service
                // watches both, and must never see a moment with neither.
                waitingForFocus.value = waitingForFocus.value + audible
                audible.keys.forEach { id ->
                    players[id]?.pause()
                    setStatus(id, PlaybackStatus.PAUSED)
                }
                waitingSinceMs = SystemClock.elapsedRealtime()
                mainHandler.removeCallbacks(focusWaitTimeout)
                mainHandler.postDelayed(focusWaitTimeout, MAX_WAIT_FOR_FOCUS_MS)
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> applyDuck(DUCK_FACTOR)

            AudioManager.AUDIOFOCUS_GAIN -> {
                mainHandler.removeCallbacks(focusWaitTimeout)
                applyDuck(1f)
                if (waitingForFocus.value.isNotEmpty() &&
                    SystemClock.elapsedRealtime() - waitingSinceMs >= MAX_WAIT_FOR_FOCUS_MS
                ) {
                    // The wait outlasted the cap while the device slept.
                    giveUpOnFocus()
                    return
                }
                // Restore statuses *before* clearing the waiting set, for the
                // same reason as above.
                waitingForFocus.value.forEach { (id, status) ->
                    val player = players[id] ?: return@forEach
                    player.play()
                    setStatus(id, status)
                }
                waitingForFocus.value = emptyMap()
                abandonFocusIfSilent()
            }
        }
    }

    /**
     * A transient loss that outlasts [MAX_WAIT_FOR_FOCUS_MS] becomes an
     * ordinary pause, so the foreground service is not held open indefinitely
     * for playback that may never come back.
     */
    private fun giveUpOnFocus() {
        Log.i(TAG, "Gave up waiting for audio focus; pausing ${waitingForFocus.value.size} sound(s)")
        waitingForFocus.value.keys
            .toList()
            .forEach(::pause)
    }

    private fun applyDuck(factor: Float) {
        duckFactor = factor
        players.forEach { (id, player) ->
            player.volume = (gains[id] ?: 1f) * factor
        }
    }

    private companion object {
        const val TAG = "SoundboardEngine"

        /** Conventional ducking level while another app speaks over us. */
        const val DUCK_FACTOR = 0.2f

        /**
         * How long a transient focus loss may hold the foreground service.
         * Android's background-audio guidance uses ten minutes for "transient".
         */
        const val MAX_WAIT_FOR_FOCUS_MS = 10 * 60 * 1000L

        const val LOG_ID_LENGTH = 8
    }
}
