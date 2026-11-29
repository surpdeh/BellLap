package net.belllap.review

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.core.content.FileProvider
import net.belllap.core.model.NormRect
import java.io.File

/**
 * Share the frame on screen as a PNG (F21). The frame is decoded from the acquisition MP4 at the player position of
 * the review frame (`MediaMetadataRetriever.OPTION_CLOSEST`, the exact frame, not the previous sync frame), optionally
 * cropped to what the zoom shows, written under `cacheDir/shared_frames` and handed to the share sheet through
 * FileProvider (authority `<applicationId>.fileprovider`, declared by the app).
 */
object FrameSharer {
    private const val DIR = "shared_frames"
    private const val PNG_QUALITY = 100

    /** Test seam: when set, the review screen hands the share intent here instead of starting the chooser. */
    @Volatile
    var launcher: ((Context, Intent) -> Unit)? = null

    internal fun launch(context: Context, intent: Intent) {
        val override = launcher
        if (override != null) override(context, intent) else context.startActivity(intent)
    }

    /** The chooser intent for the frame at [positionUs] of [video], or null when it cannot be decoded. */
    fun prepare(
        context: Context,
        video: File,
        positionUs: Long,
        fileName: String,
        region: (width: Int, height: Int) -> NormRect,
    ): Intent? {
        val frame = extract(video, positionUs) ?: return null
        val dir = File(context.cacheDir, DIR).apply {
            deleteRecursively() // a share is read within seconds; do not keep old race frames around
            mkdirs()
        }
        val file = save(frame, region(frame.width, frame.height), File(dir, fileName))
        return shareIntent(context, file)
    }

    /** The decoded frame at [positionUs], at the video's own size and orientation. */
    fun extract(video: File, positionUs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            retriever.getFrameAtTime(positionUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (_: RuntimeException) {
            null
        } finally {
            retriever.release()
        }
    }

    /** Writes [frame] cropped to [region] as PNG to [target]. */
    fun save(frame: Bitmap, region: NormRect, target: File): File {
        val box = region.toPixels(frame.width, frame.height)
        val x = box[0]
        val y = box[1]
        val w = box[2]
        val h = box[3]
        val picture = if (w == frame.width && h == frame.height) frame else Bitmap.createBitmap(frame, x, y, w, h)
        target.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it) }
        return target
    }

    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share frame").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
