package dev.freedive

import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight in-memory health and cooldown tracker for free model lanes.
 * Stores only per-lane aggregate status codes and latency (no user data,
 * no prompts, no pairing IDs, and no disk writes), keeping RAM negligible
 * on 4 GB devices.
 */
internal class FreeLaneHealth(
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    internal data class LaneSnapshot(
        val laneId: String,
        val successes: Int,
        val failures: Int,
        val ewmaLatencyMs: Long,
        val cooldownRemainingMs: Long
    )

    private class LaneState {
        var successes = 0
        var failureStreak = 0
        var totalFailures = 0
        var ewmaLatencyMs = 0L
        var cooldownUntilMs = 0L
    }

    private val states = ConcurrentHashMap<String, LaneState>()

    fun recordSuccess(laneId: String, latencyMs: Long) {
        val safeLatency = latencyMs.coerceAtLeast(0L)
        synchronized(this) {
            val state = states.getOrPut(laneId) { LaneState() }
            state.successes++
            state.failureStreak = 0
            state.cooldownUntilMs = 0L
            state.ewmaLatencyMs = if (state.ewmaLatencyMs == 0L) safeLatency
            else (state.ewmaLatencyMs * 7L + safeLatency * 3L) / 10L
        }
    }

    fun recordHttpFailure(laneId: String, httpCode: Int) {
        // 401 is a pairing credential issue, not a lane outage.
        if (httpCode == 401) return
        val now = clockMs()
        synchronized(this) {
            val state = states.getOrPut(laneId) { LaneState() }
            state.totalFailures++
            state.failureStreak++
            state.cooldownUntilMs = now + cooldownDurationMs(httpCode, state.failureStreak)
        }
    }

    /**
     * Orders healthy lanes first (preserving their original priority order),
     * then cooling lanes ordered by earliest expiry so the router never
     * deadlocks if every lane temporarily cools down.
     */
    fun orderedLanes(lanes: List<FreeLane>): List<FreeLane> {
        val now = clockMs()
        synchronized(this) {
            val healthy = ArrayList<FreeLane>(lanes.size)
            val cooling = ArrayList<Pair<FreeLane, Long>>()
            for (lane in lanes) {
                val until = states[lane.id]?.cooldownUntilMs ?: 0L
                if (until <= now) healthy.add(lane) else cooling.add(lane to until)
            }
            if (cooling.isEmpty()) return lanes
            cooling.sortBy { it.second }
            return healthy + cooling.map { it.first }
        }
    }

    fun snapshot(lanes: List<FreeLane> = FREE_LANES): List<LaneSnapshot> {
        val now = clockMs()
        synchronized(this) {
            return lanes.map { lane ->
                val state = states[lane.id]
                LaneSnapshot(
                    laneId = lane.id,
                    successes = state?.successes ?: 0,
                    failures = state?.totalFailures ?: 0,
                    ewmaLatencyMs = state?.ewmaLatencyMs ?: 0L,
                    cooldownRemainingMs = ((state?.cooldownUntilMs ?: 0L) - now).coerceAtLeast(0L)
                )
            }
        }
    }

    fun reset() {
        synchronized(this) { states.clear() }
    }

    companion object {
        val shared = FreeLaneHealth()

        internal fun cooldownDurationMs(httpCode: Int, streak: Int): Long {
            val step = (streak - 1).coerceIn(0, 2)
            return when {
                httpCode == 429 -> longArrayOf(60_000L, 180_000L, 300_000L)[step]
                httpCode in 500..599 -> longArrayOf(30_000L, 90_000L, 240_000L)[step]
                httpCode in 400..499 -> 120_000L
                else -> 30_000L
            }
        }
    }
}
