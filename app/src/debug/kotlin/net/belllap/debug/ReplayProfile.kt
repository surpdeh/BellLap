package net.belllap.debug

import net.belllap.core.replay.ReplayProbe
import net.belllap.vision.core.Frame
import net.belllap.vision.core.VideoDecoder
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Wall-clock time spent in each stage of a replay, so CI shows where a slow replay goes. Measurement only: the
 * replay's own time base is still the frame PTS. Decode time is the time spent inside the decoder's iterator, so
 * it includes waiting for MediaCodec output.
 */
object ReplayProfile {
    val bellNs = AtomicLong()
    val flagNs = AtomicLong()
    val crossingNs = AtomicLong()
    val decodeNs = AtomicLong()
    val sleepNs = AtomicLong()
    val waitAudioNs = AtomicLong()
    val waitVideoNs = AtomicLong()
    val listenerNs = AtomicLong()

    /** Feeds the session's own stage times into this profile. */
    val probe = ReplayProbe { stage, nanos ->
        when (stage) {
            ReplayProbe.SLEEP -> sleepNs
            ReplayProbe.WAIT_AUDIO -> waitAudioNs
            ReplayProbe.WAIT_VIDEO -> waitVideoNs
            ReplayProbe.LISTENER -> listenerNs
            else -> null
        }?.addAndGet(nanos)
    }

    fun reset() {
        listOf(bellNs, flagNs, crossingNs, decodeNs, sleepNs, waitAudioNs, waitVideoNs, listenerNs).forEach { it.set(0) }
    }

    inline fun <T> time(into: AtomicLong, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            into.addAndGet(System.nanoTime() - start)
        }
    }

    /** `bell=12ms flag=3ms crossing=4ms decode=5ms`, for logs. */
    fun summary(): String =
        "bell=${bellNs.get() / NS_PER_MS}ms flag=${flagNs.get() / NS_PER_MS}ms " +
            "crossing=${crossingNs.get() / NS_PER_MS}ms decode=${decodeNs.get() / NS_PER_MS}ms " +
            "sleep=${sleepNs.get() / NS_PER_MS}ms wait_audio=${waitAudioNs.get() / NS_PER_MS}ms " +
            "wait_video=${waitVideoNs.get() / NS_PER_MS}ms listener=${listenerNs.get() / NS_PER_MS}ms"

    fun timed(inner: VideoDecoder): VideoDecoder = object : VideoDecoder {
        override fun decode(file: File): Sequence<Frame> = Sequence {
            val it = inner.decode(file).iterator()
            object : Iterator<Frame> {
                override fun hasNext() = time(decodeNs) { it.hasNext() }

                override fun next() = time(decodeNs) { it.next() }
            }
        }
    }

    private const val NS_PER_MS = 1_000_000L
}
