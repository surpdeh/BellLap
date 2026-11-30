package net.belllap.core.replay

/**
 * Receives how long a [ReplaySession] spent in each of its own stages, in wall-clock nanoseconds, so a slow replay
 * can be explained. Measurement only: the session's time base is the PTS.
 */
fun interface ReplayProbe {
    fun record(stage: String, nanos: Long)

    companion object {
        /** The real-time pacing sleep. */
        const val SLEEP = "sleep"

        /** Time spent waiting for the next audio chunk from its producer. */
        const val WAIT_AUDIO = "wait_audio"

        /** Time spent waiting for the next video frame from its producer (decode). */
        const val WAIT_VIDEO = "wait_video"

        /** Time spent in the listener callbacks (the UI and event log). */
        const val LISTENER = "listener"

        val NONE = ReplayProbe { _, _ -> }
    }
}
