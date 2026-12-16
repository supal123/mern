package com.example.rawcam

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class Item(val name: String, val uri: Uri, val size: Long)

private fun find(context: Context, collection: Uri, column: String, value: String): List<Item> {
    val found = mutableListOf<Item>()
    val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
    context.contentResolver.query(collection, columns, "$column = ?", arrayOf(value), MediaStore.MediaColumns.DISPLAY_NAME)?.use {
        while (it.moveToNext()) {
            found.add(Item(it.getString(1), ContentUris.withAppendedId(collection, it.getLong(0)), it.getLong(2)))
        }
    }
    return found
}

/** Packs one clip into Download/RawCam/<clip>.zip. The original files are kept. */
fun zipClip(context: Context, clip: String, progress: (String) -> Unit) {
    val frames = find(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam/$clip/")
    check(frames.isNotEmpty()) { "no frames found for $clip" }
    val items = frames +
        find(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, MediaStore.MediaColumns.DISPLAY_NAME, "$clip.wav") +
        find(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, MediaStore.MediaColumns.DISPLAY_NAME, "${clip}_frames.csv")
    val needed = items.sumOf { it.size }
    val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    check(free > needed + 500_000_000L) { "not enough free space, need ${needed / 1_000_000 + 500} MB" }

    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "$clip.zip")
        put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RawCam")
    }
    val resolver = context.contentResolver
    val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("cannot create zip")
    try {
        ZipOutputStream(resolver.openOutputStream(target)!!.buffered(1 shl 20)).use { zip ->
            // RAW data barely compresses, so store it for speed.
            zip.setLevel(Deflater.NO_COMPRESSION)
            items.forEachIndexed { index, item ->
                progress("Zipping ${index + 1} of ${items.size}. Keep the app open.")
                zip.putNextEntry(ZipEntry(item.name))
                resolver.openInputStream(item.uri)!!.use { it.copyTo(zip, 1 shl 20) }
                zip.closeEntry()
            }
        }
    } catch (e: Exception) {
        resolver.delete(target, null, null)
        throw e
    }
    progress("Saved Download/RawCam/$clip.zip (${needed / 1_000_000} MB)")
}
