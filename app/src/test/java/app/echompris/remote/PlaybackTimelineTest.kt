package app.echompris.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTimelineTest {
    @Test
    fun cachedReportsCannotRewindPlayingTimeline() {
        val timeline = PlaybackTimeline()
        val reports = listOf(
            0L to 93_025L, 377L to 93_402L, 378L to 92_590L,
            1_484L to 94_510L, 3_377L to 96_402L, 3_378L to 94_510L
        )
        for ((now, position) in reports) {
            val before = timeline.positionAt(now)
            timeline.update(track(position, now), true, now)
            if (before != null) assertEquals(before, timeline.positionAt(now))
        }
        assertTrue(timeline.positionAt(4_000)!! > timeline.positionAt(3_378)!!)
    }

    @Test
    fun pausedScrubHoldsRequestedPositionUntilConfirmed() {
        val timeline = PlaybackTimeline()
        timeline.update(track(10_000, 0, "Paused"), true, 0)
        timeline.requestSeek(65_000, 100)
        timeline.update(track(10_000, 200, "Paused"), true, 200)
        assertEquals(65_000L, timeline.positionAt(200))
        assertTrue(timeline.awaitingSeek)

        val confirmed = track(65_000, 350, "Paused").copy(seekRevision = 1)
        timeline.update(confirmed, true, 350)
        assertEquals(65_000L, timeline.positionAt(700))
        assertFalse(timeline.awaitingSeek)
    }

    @Test
    fun pausedTimelineUsesTheReportedPositionExactly() {
        val timeline = PlaybackTimeline()
        timeline.update(track(10_000, 0), true, 0)
        timeline.update(track(10_700, 1_500, "Paused"), true, 1_500)
        assertEquals(10_700L, timeline.positionAt(3_000))
        timeline.update(track(11_100, 3_050, "Paused"), true, 3_050)
        assertEquals(11_100L, timeline.positionAt(4_000))
    }

    @Test
    fun smallScrubDoesNotAcknowledgeAnUnchangedPosition() {
        val timeline = PlaybackTimeline()
        timeline.update(track(10_000, 0, "Paused"), true, 0)
        timeline.requestSeek(10_600, 100)
        timeline.update(track(10_000, 150, "Paused"), true, 150)
        assertEquals(10_600L, timeline.positionAt(150))
        assertTrue(timeline.awaitingSeek)

        timeline.update(track(10_600, 250, "Paused").copy(seekRevision = 1), true, 250)
        assertEquals(10_600L, timeline.positionAt(250))
        assertFalse(timeline.awaitingSeek)
    }

    @Test
    fun timelineStopsAdvancingWhenReportsRunOut() {
        val timeline = PlaybackTimeline()
        val latest = track(11_000, 0).copy(positionAdvanceMs = 1_500)
        timeline.update(latest, true, 0)
        assertEquals(12_500L, timeline.positionAt(10_000))

        val stalled = track(11_000, 10_000).copy(positionAdvanceMs = 0)
        timeline.update(stalled, true, 10_000)
        assertEquals(11_000L, timeline.positionAt(20_000))

        timeline.update(track(40_000, 21_000), false, 21_000)
        timeline.update(track(40_000, 22_000), true, 22_000)
        assertEquals(40_000L, timeline.positionAt(22_000))
    }

    @Test
    fun mostRecentSeekSurvivesAnOlderFailureAndTimesOut() {
        val timeline = PlaybackTimeline()
        timeline.update(track(10_000, 0, "Paused"), true, 0)
        val first = timeline.requestSeek(65_000, 100)
        timeline.requestSeek(32_000, 200)
        timeline.seekFailed(first)
        assertEquals(32_000L, timeline.positionAt(300))
        assertEquals(10_000L, timeline.positionAt(4_000))
        assertFalse(timeline.awaitingSeek)
    }

    @Test
    fun realSmallSeekMovesAndLosingConnectionFreezes() {
        val timeline = PlaybackTimeline()
        timeline.update(track(10_000, 0), true, 0)
        timeline.update(track(9_500, 500).copy(seekRevision = 1), true, 500)
        assertEquals(9_500L, timeline.positionAt(500))

        val playing = track(9_500, 500).copy(seekRevision = 1, durationMs = 154_580L)
        timeline.update(playing, false, 1_000)
        assertEquals(155_000L, timeline.durationMs)
        assertEquals(10_000L, timeline.positionAt(4_000))
    }

    private fun track(position: Long, received: Long, status: String = "Playing") = Track(
        playerId = "player", id = "track", label = "Music", status = status,
        title = "Title", artist = "Artist", album = "Album", artworkId = "",
        positionMs = position, durationMs = 155_000, rate = 1.0,
        canPlay = true, canPause = true, canPrevious = true, canNext = true, canSeek = true,
        receivedAt = received
    )
}
