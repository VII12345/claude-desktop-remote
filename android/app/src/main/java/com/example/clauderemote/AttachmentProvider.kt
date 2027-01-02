package com.example.clauderemote

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * 极简 ContentProvider：只用来给系统相机 App 一个可写的 content:// 地址保存拍照结果（避免引入 AndroidX FileProvider）。
 * 文件只落在本 App 的 cacheDir/camera 下，按文件名访问，不暴露其它目录。
 */
class AttachmentProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.example.clauderemote.files"
        fun cameraDir(ctx: Context): File = File(ctx.cacheDir, "camera").apply { mkdirs() }
        fun uriFor(name: String): Uri = Uri.parse("content://$AUTHORITY/$name")
        private fun safeName(uri: Uri): String {
            val raw = uri.lastPathSegment?.replace("/", "_")?.replace("\\", "_")?.replace("..", "_")?.trim() ?: ""
            return if (raw.isEmpty() || raw == "." || raw == "..") "photo.jpg" else raw
        }
    }

    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File {
        val dir = cameraDir(context!!)
        val candidate = File(dir, safeName(uri))
        val baseCanon = dir.canonicalPath
        val targetCanon = candidate.canonicalPath
        val prefix = if (baseCanon.endsWith(File.separator)) baseCanon else baseCanon + File.separator
        if (!targetCanon.startsWith(prefix)) throw SecurityException("Invalid attachment path")
        return candidate
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode !in setOf("r", "w", "wt", "rw", "rwt")) throw SecurityException("Unsupported mode: $mode")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.parseMode(mode))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileFor(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        val row = cols.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } }.toTypedArray()
        c.addRow(row)
        return c
    }

    override fun getType(uri: Uri): String = "image/jpeg"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
