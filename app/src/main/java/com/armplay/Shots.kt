package com.armplay

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Screenshots (Select + R1 in a game): saved to Pictures/ArmPlay/<game>/, so they show in your phone's Gallery too. */
object Shots {
    fun folder(name: String) = name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().take(80).ifEmpty { "Screenshots" }
    private fun dir(name: String) = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ArmPlay/" + folder(name))

    /** newest first */
    fun list(name: String): List<File> = (dir(name).listFiles { f -> f.isFile && f.extension.lowercase() in setOf("png", "jpg", "jpeg") }
        ?.sortedByDescending { it.lastModified() }) ?: emptyList()

    /** every screenshot ArmPlay took (any game or app), newest first. Only ArmPlay's own folder: never your other photos */
    fun listAll(): List<File> {
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ArmPlay")
        return (root.listFiles { f -> f.isDirectory }?.flatMap { d ->
            d.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("png", "jpg", "jpeg") }?.toList() ?: emptyList()
        } ?: emptyList()).sortedByDescending { it.lastModified() }
    }

    /** saves it (off the main thread); true when it worked */
    fun save(ctx: Context, bm: Bitmap, gameName: String): Boolean {
        val file = "ArmPlay_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ArmPlay/" + folder(gameName))
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = (try { cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null }) ?: return false
        return try {
            cr.openOutputStream(uri)?.use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) } ?: return false
            values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0); cr.update(uri, values, null, null)
            true
        } catch (_: Exception) { try { cr.delete(uri, null, null) } catch (_: Exception) {}; false }
    }
}
