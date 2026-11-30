package net.belllap.core.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameShareTest {
    private val viewport = Vec2(1000f, 500f)
    private val centre = Vec2(500f, 250f)
    private val none = Vec2(0f, 0f)

    private fun assertRect(l: Float, t: Float, r: Float, b: Float, actual: NormRect) {
        assertEquals(l, actual.left, EPS)
        assertEquals(t, actual.top, EPS)
        assertEquals(r, actual.right, EPS)
        assertEquals(b, actual.bottom, EPS)
    }

    @Test
    fun unzoomedShowsTheWholePicture() {
        assertRect(0f, 0f, 1f, 1f, ZoomPan().visibleRegion(viewport, Vec2(1920f, 1080f)))
        assertRect(0f, 0f, 1f, 1f, ZoomPan().visibleRegion(viewport, Vec2(400f, 400f))) // letterboxed sides
    }

    @Test
    fun zoomAboutTheCentreKeepsTheMiddle() {
        val zoom = ZoomPan().applyGesture(centre, none, 2f, viewport)
        assertRect(0.25f, 0.25f, 0.75f, 0.75f, zoom.visibleRegion(viewport, Vec2(1000f, 500f)))
    }

    @Test
    fun zoomAtACornerShowsThatCorner() {
        val zoom = ZoomPan().applyGesture(Vec2(0f, 0f), none, 4f, viewport)
        assertRect(0f, 0f, 0.25f, 0.25f, zoom.visibleRegion(viewport, Vec2(1000f, 500f)))
    }

    @Test
    fun letterboxIsNotPartOfTheCrop() {
        // A square picture fills 500 of the 1000 px width. At 2x about the centre the viewport shows 500 px of layout
        // width (all picture) and 250 px of height (half of it).
        val zoom = ZoomPan().applyGesture(centre, none, 2f, viewport)
        assertRect(0f, 0.25f, 1f, 0.75f, zoom.visibleRegion(viewport, Vec2(400f, 400f)))
    }

    @Test
    fun pixelBoxRoundsOutwardAndStaysInside() {
        assertArrayEquals(intArrayOf(0, 0, 1920, 1080), NormRect.FULL.toPixels(1920, 1080))
        assertArrayEquals(intArrayOf(480, 270, 960, 540), NormRect(0.25f, 0.25f, 0.75f, 0.75f).toPixels(1920, 1080))
        assertArrayEquals(intArrayOf(1, 0, 2, 1), NormRect(0.1f, 0f, 0.3f, 0.01f).toPixels(10, 10))
        assertArrayEquals(intArrayOf(9, 9, 1, 1), NormRect(1f, 1f, 1f, 1f).toPixels(10, 10))
    }

    @Test
    fun fileNameHasAcquisitionFinisherAndFrame() {
        assertEquals(
            "2026-11-28_Finish_2_finisher3_frame91.png",
            ShareNaming.fileName("2026-11-28 Finish 2", 3, 91, cropped = false),
        )
        assertEquals("A_grade_frame7_crop.png", ShareNaming.fileName("A grade", null, 7, cropped = true))
    }

    @Test
    fun fileNameIsSafe() {
        assertEquals("a_b_frame1.png", ShareNaming.fileName("../a/b?", null, 1, false))
        assertEquals("acquisition_frame1.png", ShareNaming.fileName("///", null, 1, false))
    }

    private companion object {
        const val EPS = 1e-4f
    }
}
