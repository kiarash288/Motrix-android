package app.motrix.android

import android.app.DownloadManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/** Opens downloaded files in other apps. */
object Files {
    fun type(file: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

    /** Null when the file is missing or is a folder. */
    fun viewIntent(context: Context, path: String): Intent? {
        val file = File(path)
        if (!file.isFile) return null
        val uri = Uri.Builder().scheme("content").authority(context.packageName + ".files").path(file.path).build()
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun open(context: Context, path: String): String {
        val file = File(path)
        if (path.isEmpty() || !file.exists()) return "missing"
        if (file.isDirectory) return openFolder(context, path)
        return if (runCatching { context.startActivity(viewIntent(context, path)) }.isSuccess) "ok" else "noapp"
    }

    /** Shows the folder of a download in the file manager of the phone. */
    @Suppress("DEPRECATION")
    fun openFolder(context: Context, path: String): String {
        val file = File(path)
        val folder = if (file.isDirectory) file else file.parentFile
        val storage = Environment.getExternalStorageDirectory().path + "/"
        val attempts = mutableListOf<Intent>()
        if (folder != null && "${folder.path}/".startsWith(storage)) {
            val document = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:" + folder.path.removePrefix(storage),
            )
            attempts += Intent(Intent.ACTION_VIEW).setDataAndType(document, DocumentsContract.Document.MIME_TYPE_DIR)
        }
        attempts += Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
        for (intent in attempts) {
            if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) {
                return if (file.exists()) "ok" else "missing"
            }
        }
        return "noapp"
    }
}

/** Lends one downloaded file to the app that opens it. */
class DownloadProvider : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File {
        val file = File(uri.path.orEmpty()).canonicalFile
        val shared = Runtime.allowedRoots(context!!).any { file.path.startsWith(File(it).canonicalPath + File.separator) }
        if (!shared || !file.isFile) throw FileNotFoundException(uri.toString())
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun getType(uri: Uri) = Files.type(File(uri.path.orEmpty()))

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
        val file = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(
                columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> file.name
                        OpenableColumns.SIZE -> file.length()
                        else -> null
                    }
                },
            )
        }
    }

    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
}
