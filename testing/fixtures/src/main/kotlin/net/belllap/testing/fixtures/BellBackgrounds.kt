package net.belllap.testing.fixtures

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.belllap.audio.source.WavIo
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** One WAV written by [BellBackgrounds], as `ml/bell/dataset.py` reads it from `index.json`. */
@Serializable
data class BackgroundEntry(val file: String, val kind: String, val seed: Long, val durationS: Double)

/**
 * Bell-free sound for the bell training set (F50b): hours-style ambience from [AmbienceStream] and short
 * distractor clips (whistle, claps, car horn) over a quiet pink floor. Seeded, so a rerun writes the same bytes.
 * Run `./gradlew :testing:fixtures:bellBackgrounds`; the WAVs go to build/ and are never committed.
 */
object BellBackgrounds {
    val AMBIENCE_SEEDS = listOf(101L, 102L, 103L, 104L, 105L, 106L)
    const val AMBIENCE_S = 120
    val DISTRACTOR_KINDS = listOf("whistle", "clap", "horn")
    const val DISTRACTORS_PER_KIND = 12
    const val DISTRACTOR_S = 3.0
    const val INDEX = "index.json"

    private const val RATE = BellAudioGenerator.DEFAULT_RATE
    private const val FLOOR_RMS = 0.02
    private const val EVENT_AT_S = 0.6
    private const val MIN_LEVEL_DB = 0.0
    private const val MAX_LEVEL_DB = 20.0
    private const val FADE_S = 0.02
    private const val CLAPS = 3
    private const val CLAP_GAP_S = 0.35
    private const val CLAP_TAU_S = 0.02
    private val PRETTY = Json { prettyPrint = true }

    fun write(out: File): List<BackgroundEntry> {
        val entries = ArrayList<BackgroundEntry>()
        File(out, "ambience").mkdirs()
        File(out, "distractors").mkdirs()
        for (seed in AMBIENCE_SEEDS) {
            val stream = AmbienceStream(seed)
            val samples = ShortArray(AMBIENCE_S * RATE)
            var at = 0
            while (at < samples.size) {
                val chunk = stream.next(minOf(RATE, samples.size - at)).samples
                chunk.copyInto(samples, at)
                at += chunk.size
            }
            val name = "ambience/seed_$seed.wav"
            WavIo.write(File(out, name), RATE, samples)
            entries += BackgroundEntry(name, "ambience", seed, AMBIENCE_S.toDouble())
        }
        for (kind in DISTRACTOR_KINDS) {
            for (i in 0 until DISTRACTORS_PER_KIND) {
                val seed = kind.hashCode().toLong() * 1000 + i
                val name = "distractors/${kind}_${i.toString().padStart(2, '0')}.wav"
                WavIo.write(File(out, name), RATE, distractor(kind, seed))
                entries += BackgroundEntry(name, kind, seed, DISTRACTOR_S)
            }
        }
        File(out, INDEX).writeText(PRETTY.encodeToString(entries))
        return entries
    }

    /** A pink floor at [FLOOR_RMS] with one event 0 to 20 dB above it. */
    fun distractor(kind: String, seed: Long): ShortArray {
        val rng = Random(seed)
        val n = (DISTRACTOR_S * RATE).toInt()
        val pink = Noise.pink(n, rng)
        val floorScale = FLOOR_RMS / Noise.rms(pink)
        val event = DoubleArray(n)
        val amp = FLOOR_RMS * 10.0.pow(rng.nextDouble(MIN_LEVEL_DB, MAX_LEVEL_DB) / 20)
        val start = (EVENT_AT_S * RATE).toInt()
        when (kind) {
            "whistle" -> tone(event, start, listOf(rng.nextDouble(2500.0, 3500.0)), rng.nextDouble(0.4, 1.2), amp, 5.0)
            "horn" -> {
                val f = rng.nextDouble(350.0, 500.0)
                tone(event, start, listOf(f, f * 1.25), rng.nextDouble(0.5, 1.5), amp, 0.0)
            }
            "clap" -> repeat(CLAPS) { k ->
                val at = start + (k * CLAP_GAP_S * RATE).toInt()
                for (i in 0 until minOf((0.15 * RATE).toInt(), n - at)) {
                    event[at + i] = 2 * amp * Noise.gaussian(rng) * exp(-i.toDouble() / RATE / CLAP_TAU_S) / 2
                }
            }
            else -> error("unknown distractor kind $kind")
        }
        val mix = DoubleArray(n) { pink[it] * floorScale + event[it] }
        return ShortArray(n) { (mix[it].coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort() }
    }

    private fun tone(out: DoubleArray, start: Int, hz: List<Double>, seconds: Double, amp: Double, vibratoHz: Double) {
        val len = minOf((seconds * RATE).toInt(), out.size - start)
        for (i in 0 until len) {
            val t = i.toDouble() / RATE
            val fade = minOf(1.0, t / FADE_S, (seconds - t) / FADE_S)
            val wobble = if (vibratoHz > 0) 20.0 * sin(2 * PI * vibratoHz * t) else 0.0
            out[start + i] = amp * fade * hz.sumOf { sin(2 * PI * it * t + wobble) } / hz.size
        }
    }
}

/** `./gradlew :testing:fixtures:bellBackgrounds`: writes ambience and distractor WAVs plus index.json to build/. */
fun main(args: Array<String>) {
    val out = File(args.firstOrNull() ?: "build/bell-backgrounds")
    val entries = BellBackgrounds.write(out)
    println("Wrote ${entries.size} background clips to ${out.absolutePath}")
}
