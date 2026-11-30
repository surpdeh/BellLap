package net.belllap.review

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import net.belllap.core.model.NormRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** F21 without a decoder: the crop, the PNG and the share intent. The decode itself runs in ReviewShareTest (CI). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FrameSharerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val frame = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.BLUE)
        for (x in 160 until 320) for (y in 0 until 120) setPixel(x, y, Color.RED)
    }

    @Test
    fun fullFrameKeepsTheVideoSize() {
        val out = FrameSharer.save(frame, NormRect.FULL, tmp.newFile("full.png"))
        val png = BitmapFactory.decodeFile(out.path)
        assertEquals(320, png.width)
        assertEquals(240, png.height)
    }

    @Test
    fun cropIsTheZoomedRegion() {
        val out = FrameSharer.save(frame, NormRect(0.5f, 0f, 1f, 0.5f), tmp.newFile("crop.png"))
        val png = BitmapFactory.decodeFile(out.path)
        assertEquals(160, png.width)
        assertEquals(120, png.height)
        assertEquals(Color.RED, png.getPixel(80, 60))
    }

    @Test
    fun intentSharesThePngThroughFileProvider() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val target = java.io.File(context.cacheDir, "shared_frames/x_frame1.png").also { it.parentFile!!.mkdirs() }
        val file = FrameSharer.save(frame, NormRect.FULL, target)
        val chooser = FrameSharer.shareIntent(context, file)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)!!
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertEquals("x_frame1.png", uri.lastPathSegment)
    }
}
