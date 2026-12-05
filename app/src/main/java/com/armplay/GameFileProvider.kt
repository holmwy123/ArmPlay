package com.armplay

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Lends one game file to an emulator for the launch (read only), like ES-DE's FileProvider.
 * Only files inside your ROMs folder can be handed out.
 */
class GameFileProvider : ContentProvider() {
    companion object { const val AUTHORITY = "com.armplay.files" }

    private fun fileFor(uri: Uri): File? {
        val p = uri.path ?: return null
        if (!p.startsWith("/f/")) return null
        val f = File(p.removePrefix("/f")).canonicalFile
        val root = File(Prefs.romDir).canonicalFile
        return if (f.path.startsWith(root.path) && f.isFile) f else null
    }

    override fun onCreate(): Boolean { Prefs.init(context!!); return true }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = fileFor(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, sel: String?, args: Array<out String>?, sort: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        // answer the columns emulators ask for (file name, size, document id, type...) so their "does it exist" checks pass
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        c.addRow(cols.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> f.name as Any?
                OpenableColumns.SIZE -> f.length()
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, "_id" -> f.path
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/octet-stream"
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED -> f.lastModified()
                android.provider.DocumentsContract.Document.COLUMN_FLAGS -> 0
                "_data" -> f.path
                else -> null
            }
        }.toTypedArray<Any?>())
        return c
    }

    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, sel: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, sel: String?, args: Array<out String>?) = 0
}
