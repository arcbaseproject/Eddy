package app.eddy.browser.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.AtomicFile
import java.io.File

/** The start-page wallpaper: one re-encoded image in app storage. The file itself is the setting. */
object Wallpaper {
    private const val MAX_SIDE = 2400

    fun file(context: Context) = File(context.filesDir, "home_wallpaper.jpg")

    /** Blocking. Re-encodes the picked image so EXIF data (location included) is not kept and the size stays bounded. */
    fun save(context: Context, uri: Uri): Boolean = runCatching {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = MAX_SIDE.toFloat() / maxOf(info.size.width, info.size.height)
            if (scale < 1f) decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
        }
        val out = AtomicFile(file(context))
        val stream = out.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream))
            out.finishWrite(stream)
        } catch (e: Exception) {
            out.failWrite(stream)
            throw e
        } finally {
            bitmap.recycle()
        }
    }.isSuccess

    /** Blocking. */
    fun load(context: Context): Bitmap? = file(context).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
}
