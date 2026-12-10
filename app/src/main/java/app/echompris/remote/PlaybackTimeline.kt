package app.echompris.remote

import kotlin.math.abs

internal class PlaybackTimeline {
    private data class Anchor(
        val position: Double,
        val at: Long,
        val rate: Double,
        val correction: Double = 0.0,
        val advanceMs: Long = Long.MAX_VALUE
    ) {
        fun positionAt(now: Long): Double {
            val elapsed = elapsedAt(now).coerceAtMost(advanceMs)
            return position + rate * elapsed + correction * (elapsed / CORRECTION_MS).coerceAtMost(1.0)
        }

        fun remainingAt(now: Long): Long = (advanceMs - elapsedAt(now)).coerceAtLeast(0)

        private fun elapsedAt(now: Long) = (now - at).coerceAtLeast(0)
    }

    private data class PendingSeek(
        val id: Long,
        val expiresAt: Long,
        val revision: Long,
        val before: Anchor?
    )

    var durationMs = -1L
        private set
    val awaitingSeek: Boolean get() = pending != null

    private var track: Track? = null
    private var connected = false
    private var shown: Anchor? = null
    private var observed: Anchor? = null
    private var pending: PendingSeek? = null
    private var seekId = 0L

    fun update(next: Track?, online: Boolean, now: Long) {
        val previousTrack = track
        val sameTrack = next != null && next.id == previousTrack?.id
        val continuous = sameTrack && connected && online
        val previous = shown?.positionAt(now)?.let(::bounded)
        track = next
        connected = online

        if (!sameTrack) durationMs = -1
        if (next == null) {
            shown = null
            observed = null
            pending = null
            return
        }
        if (next.durationMs > 0 && (durationMs < 0 || abs(next.durationMs - durationMs) > 1_000)) {
            durationMs = next.durationMs
        }
        val rate = playbackRate()
        val sample = next.positionMs.takeIf { it >= 0 }?.let {
            Anchor(bounded(it.toDouble()), next.receivedAt, rate, advanceMs = next.positionAdvanceMs)
        }

        if (!continuous) {
            pending = null
            observed = if (online) sample else null
            shown = if (!online && sameTrack && previous != null) Anchor(previous, now, 0.0) else sample
            return
        }
        if (sample == null) {
            if (previous != null) shown = Anchor(previous, now, 0.0)
            return
        }
        observed = sample
        if (previous == null) {
            shown = sample
            return
        }

        val actual = bounded(sample.positionAt(now))
        val offset = actual - previous
        val seek = pending
        if (seek != null && now < seek.expiresAt) {
            val moved = seek.before?.let { abs(actual - bounded(it.positionAt(now))) > 200 } ?: true
            val confirmed = abs(offset) <= 1_100 && (next.seekRevision != seek.revision || moved)
            if (!confirmed) {
                if (shown?.rate != rate) shown = Anchor(previous, now, rate)
                return
            }
        }
        pending = null

        val seekReported = next.seekRevision != previousTrack?.seekRevision
        val seekExpired = seek != null && now >= seek.expiresAt
        val clockChanged = next.status != previousTrack?.status || next.rate != previousTrack?.rate
        val remaining = sample.remainingAt(now)
        shown = if (seekReported || seekExpired || clockChanged || !next.playing || remaining == 0L ||
            abs(offset) > 2_500) {
            sample
        } else {
            // Bring the display clock back into sync gradually. The correction
            // changes its speed by at most a third and cannot run it backward.
            val limit = rate * CORRECTION_MS / 3
            Anchor(previous, now, rate, offset.coerceIn(-limit, limit), remaining)
        }
    }

    fun positionAt(now: Long): Long? {
        val seek = pending
        if (seek != null && now >= seek.expiresAt) seekFailed(seek.id)
        return shown?.positionAt(now)?.let { bounded(it).toLong() }
    }

    fun requestSeek(position: Long, now: Long): Long {
        val id = ++seekId
        pending = PendingSeek(id, now + 3_800, track?.seekRevision ?: 0, observed)
        shown = Anchor(bounded(position.toDouble()), now, playbackRate())
        return id
    }

    fun seekFailed(id: Long) {
        if (pending?.id != id) return
        pending = null
        shown = observed
    }

    private fun playbackRate(): Double = track?.takeIf { connected && it.playing }?.rate ?: 0.0

    private fun bounded(position: Double): Double =
        if (durationMs > 0) position.coerceIn(0.0, durationMs.toDouble()) else position.coerceAtLeast(0.0)

    private companion object {
        const val CORRECTION_MS = 4_000.0
    }
}
