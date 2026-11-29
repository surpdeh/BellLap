package net.belllap.core.model

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A rectangle of a picture as fractions 0..1 of its width and height (F21). */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** Pixel box `[x, y, width, height]` in a [width] x [height] picture, at least 1 px and inside the picture. */
    fun toPixels(width: Int, height: Int): IntArray {
        val x0 = floor(left * width).toInt().coerceIn(0, width - 1)
        val y0 = floor(top * height).toInt().coerceIn(0, height - 1)
        val x1 = ceil(right * width).toInt().coerceIn(x0 + 1, width)
        val y1 = ceil(bottom * height).toInt().coerceIn(y0 + 1, height)
        return intArrayOf(x0, y0, x1 - x0, y1 - y0)
    }

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

/**
 * The part of a [contentSize] picture that [this] zoom shows in a [viewport]. The picture is fitted and centred in
 * the viewport (letterboxed), then scaled about the viewport centre and translated, as the review player draws it.
 * Unzoomed, that is [NormRect.FULL].
 */
fun ZoomPan.visibleRegion(viewport: Vec2, contentSize: Vec2): NormRect {
    val fit = min(viewport.x / contentSize.x, viewport.y / contentSize.y)
    val fitW = contentSize.x * fit
    val fitH = contentSize.y * fit
    val fitLeft = (viewport.x - fitW) / 2
    val fitTop = (viewport.y - fitH) / 2

    // The viewport edges in untransformed layout coordinates: screen = centre + (p - centre) * scale + pan.
    fun edge(screen: Float, centre: Float, pan: Float) = centre + (screen - centre - pan) / scale
    val left = max(edge(0f, viewport.x / 2, panX), fitLeft)
    val right = min(edge(viewport.x, viewport.x / 2, panX), fitLeft + fitW)
    val top = max(edge(0f, viewport.y / 2, panY), fitTop)
    val bottom = min(edge(viewport.y, viewport.y / 2, panY), fitTop + fitH)
    if (right <= left || bottom <= top) return NormRect.FULL
    return NormRect(
        (left - fitLeft) / fitW,
        (top - fitTop) / fitH,
        (right - fitLeft) / fitW,
        (bottom - fitTop) / fitH,
    )
}

/** File names for shared frames (F21): the acquisition, the finisher if the frame is a mark, and the frame. */
object ShareNaming {
    /**
     * `<acquisition>_finisher<N>_frame<F>[_crop].png`; `finisher` is 1-based, null when the frame is not on a mark.
     * [frame] is the 1-based number the review screen shows. Anything but letters, digits, `.`, `_`, `-` becomes `_`.
     */
    fun fileName(acquisitionName: String, finisher: Int?, frame: Int, cropped: Boolean): String {
        val base = acquisitionName.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').ifEmpty { "acquisition" }
        val who = finisher?.let { "_finisher$it" }.orEmpty()
        return "$base${who}_frame$frame${if (cropped) "_crop" else ""}.png"
    }
}
