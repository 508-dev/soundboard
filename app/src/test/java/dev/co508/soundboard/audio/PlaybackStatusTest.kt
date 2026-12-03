package dev.co508.soundboard.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStatusTest {
    @Test
    fun `stopped and paused sounds play once next`() {
        listOf(PlaybackStatus.IDLE, PlaybackStatus.PAUSED, PlaybackStatus.UNAVAILABLE).forEach { status ->
            assertEquals(PlaybackAction.PLAY_ONCE, status.nextPlaybackAction())
        }
    }

    @Test
    fun `a one-shot sound loops next`() {
        assertEquals(PlaybackAction.LOOP, PlaybackStatus.PLAYING.nextPlaybackAction())
    }

    @Test
    fun `a looping sound pauses next`() {
        assertEquals(PlaybackAction.PAUSE, PlaybackStatus.LOOPING.nextPlaybackAction())
    }

    @Test
    fun `both playing stages count as audible`() {
        assertTrue(PlaybackStatus.PLAYING.isPlaying)
        assertTrue(PlaybackStatus.LOOPING.isPlaying)
        listOf(PlaybackStatus.IDLE, PlaybackStatus.PAUSED, PlaybackStatus.UNAVAILABLE).forEach { status ->
            assertFalse(status.isPlaying)
        }
    }

    @Test
    fun `nothing playing or waiting lets the service stop`() {
        val activity =
            engineActivityOf(
                statuses = mapOf("a" to PlaybackStatus.PAUSED, "b" to PlaybackStatus.IDLE),
                waitingForFocus = emptySet(),
            )
        assertEquals(EngineActivity.SILENT, activity)
        assertFalse(activity.keepsServiceAlive)
    }

    @Test
    fun `sounds waiting on a transient focus loss keep the service alive`() {
        // Issue #21: the service used to stop here, so the resumed mix played
        // from the background without one and was silenced.
        val activity =
            engineActivityOf(
                statuses = mapOf("a" to PlaybackStatus.PAUSED, "b" to PlaybackStatus.PAUSED),
                waitingForFocus = setOf("a", "b"),
            )
        assertEquals(EngineActivity(playing = 0, waitingForFocus = 2), activity)
        assertTrue(activity.keepsServiceAlive)
    }

    @Test
    fun `a sound both playing and waiting mid-transition counts once`() {
        val activity =
            engineActivityOf(
                statuses = mapOf("a" to PlaybackStatus.LOOPING, "b" to PlaybackStatus.PAUSED),
                waitingForFocus = setOf("a", "b"),
            )
        assertEquals(EngineActivity(playing = 1, waitingForFocus = 1), activity)
    }
}
