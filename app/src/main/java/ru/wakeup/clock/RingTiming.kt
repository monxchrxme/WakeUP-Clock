package ru.wakeup.clock

/** Poll only when volume needs enforcing; feature deadlines must still fire on time. */
object RingTiming {
    const val HEALTH_CHECK_MS = 30_000L

    fun nextDelay(session: RingSession, elapsedMillis: Long, irritationStarted: Boolean): Long {
        val elapsed = elapsedMillis.coerceAtLeast(0)
        var delay = HEALTH_CHECK_MS
        if (session.alarm.persistence == Persistence.STRONG || elapsed < session.alarm.fadeInSeconds * 1_000L)
            delay = 1_000L
        fun deadline(at: Long) {
            val remaining = at - elapsed
            delay = minOf(delay, if (remaining > 0) remaining else 1_000L)
        }
        if (!irritationStarted && IrritationRules.delayMinutes(session) > 0)
            deadline(IrritationRules.delayMinutes(session) * 60_000L)
        if (!session.test && session.alarm.autoRepeatMinutes > 0)
            deadline(session.alarm.ringLimitMinutes * 60_000L)
        return delay
    }
}
