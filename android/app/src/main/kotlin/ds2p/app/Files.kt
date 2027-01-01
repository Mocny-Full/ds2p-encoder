package ds2p.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContract
import ds2p.core.Ds2pException
import ds2p.core.Picture
import ds2p.core.Sounds
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale

/** A file the user has picked. */
class PickedFile(val name: String, val data: ByteArray) {
    val stem get() = name.substringBeforeLast('.')
}

fun Context.readFile(uri: Uri): PickedFile {
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    val data = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("no data")
    return PickedFile(name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file", data)
}

fun Context.writeFile(uri: Uri, data: ByteArray) {
    // "wt" also shortens a longer file that is being replaced.
    contentResolver.openOutputStream(uri, "wt")?.use { it.write(data) } ?: throw IOException("no access")
}

/** Asks where to save a file; the input is the suggested name. */
class SaveDocument : ActivityResultContract<String, Uri?>() {
    override fun createIntent(context: Context, input: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            // If the name is taken, Android adds a number. It only puts it before the extension, as in
            // "photo (1).dng", if the type is exactly the one it knows for this extension.
            .setType(mimeType(input))
            .putExtra(Intent.EXTRA_TITLE, input)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

const val UNKNOWN_TYPE = "application/octet-stream"

/** The type that Android knows for the extension of a file. */
fun mimeType(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: UNKNOWN_TYPE
}

/** Makes a small JPEG of a picture, or returns null if this is none or the JPEG would not be smaller. */
fun shrink(file: PickedFile): PickedFile? {
    if (Sounds.isSound(file.data)) return null
    val bitmap = try {
        decodeSmall(file.data, SMALL_SIDE)
    } catch (_: Ds2pException) {
        null
    } ?: return null
    val scale = SMALL_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height)
    val small = if (scale >= 1) bitmap else {
        Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
    }
    val out = ByteArrayOutputStream()
    small.compress(Bitmap.CompressFormat.JPEG, 70, out)
    return PickedFile("${file.stem}-small.jpg", out.toByteArray()).takeIf { it.data.size < file.data.size }
}

private const val SMALL_SIDE = 640

/** Decodes JPEG and other pictures. ImageDecoder turns them upright. */
fun decodePicture(file: ByteArray): Picture? {
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(file))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isUnpremultipliedRequired = true
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (_: IOException) {
        return null
    }
    if (bitmap.config != Bitmap.Config.ARGB_8888) return null
    val channels = if (bitmap.hasAlpha()) 4 else 3
    val width = bitmap.width
    val data = ByteArray(width * bitmap.height * channels)
    val row = IntArray(width)
    var at = 0
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, width, 0, y, width, 1)
        for (colour in row) {
            data[at++] = (colour shr 16).toByte()
            data[at++] = (colour shr 8).toByte()
            data[at++] = colour.toByte()
            if (channels == 4) data[at++] = (colour ushr 24).toByte()
        }
    }
    val height = bitmap.height
    bitmap.recycle()
    return Picture(width, height, channels, data)
}
