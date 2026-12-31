package ds2p.app

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import java.io.File
import java.io.IOException
import java.util.UUID

/** Gives other apps access to single files that the user shares. */
class SharedFiles : FileProvider(R.xml.shared_files) {
    // Many apps compress what looks like a photo or a sound, which would destroy these files.
    override fun getType(uri: Uri): String? = if (uri.pathSegments.firstOrNull() == EXACT) UNKNOWN_TYPE else super.getType(uri)
}

/** The file another app has shared with this one. */
fun Intent.sharedFile(): Uri? =
    // Other kinds of addresses could point to the files of this app.
    if (action != Intent.ACTION_SEND) null
    else IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }

/** Writes a copy that other apps can read, and returns the intent that offers it to them. */
fun Context.shareIntent(file: Result): Intent {
    val folder = File(cacheDir, "$SHARED/${if (file.exact) EXACT else NORMAL}/${UUID.randomUUID()}")
    if (!folder.mkdirs()) throw IOException("no access")
    // The name can come from another app or from a hidden file.
    val name = file.name.replace(Regex("[/\\\\\\p{Cntrl}]"), "_").takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"
    val copy = File(folder, name)
    copy.writeBytes(file.data)
    val uri = FileProvider.getUriForFile(this, "$packageName.files", copy)
    val send = Intent(Intent.ACTION_SEND)
        .setType(if (file.exact) UNKNOWN_TYPE else mimeType(name))
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(null, uri) // needed for the permission
    return Intent.createChooser(send, null)
}

/** Deletes shared copies. Other apps may read a file some time after it was shared, so recent ones stay. */
fun Context.deleteOldShared(now: Long = System.currentTimeMillis()) {
    for (group in File(cacheDir, SHARED).listFiles().orEmpty()) {
        for (folder in group.listFiles().orEmpty()) if (now - folder.lastModified() > KEEP_MS) folder.deleteRecursively()
    }
}

private const val SHARED = "shared"
private const val EXACT = "exact"
private const val NORMAL = "normal"
private const val KEEP_MS = 60 * 60 * 1000L
