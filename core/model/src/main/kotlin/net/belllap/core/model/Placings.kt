package net.belllap.core.model

/** Finish list and notes (F20). The placing of a mark is its position in the PTS-sorted crossings, 1-based. */

/** Sets the free-text note of mark [index]; the note is trimmed. An index out of range leaves the sidecar as it is. */
fun Sidecar.withCrossingNote(index: Int, note: String): Sidecar {
    if (index !in crossings.indices) return this
    return copy(crossings = crossings.mapIndexed { i, c -> if (i == index) c.copy(note = note.trim()) else c })
}

/** One line of the finish list. [timeUs] is the time since the first recorded frame. */
data class Placing(val place: Int, val markIndex: Int, val note: String, val frameIndex: Int, val timeUs: Long)

fun Sidecar.placings(): List<Placing> = crossings.mapIndexed { i, c ->
    Placing(i + 1, i, c.note, c.frameIndex, (c.ptsUs - firstFramePtsUs).coerceAtLeast(0))
}

/** The finish list as plain text for the share sheet: the acquisition name, then "1. note (12.345 s)" per finisher. */
fun Sidecar.placingsText(): String = buildString {
    append(name)
    placings().forEach { p ->
        val who = p.note.ifBlank { "Unknown" }
        append("\n${p.place}. $who (${formatSeconds(p.timeUs)} s)")
    }
    if (crossings.isEmpty()) append("\nNo finishers marked")
}

private const val US_PER_SECOND = 1_000_000L
private const val US_PER_MS = 1_000L

private fun formatSeconds(us: Long): String = "%d.%03d".format(us / US_PER_SECOND, us % US_PER_SECOND / US_PER_MS)
