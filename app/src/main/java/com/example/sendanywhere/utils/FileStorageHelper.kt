package com.example.sendanywhere.utils

import android.content.Intent
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.example.sendanywhere.model.SelectedFileItem
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.UUID

object FileStorageHelper {

    fun createTextNoteItem(context: Context, text: String, title: String? = null): SelectedFileItem? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        return runCatching {
            val dir = File(context.cacheDir, "shared_notes").apply { mkdirs() }
            val safeTitle = title?.trim()
                ?.replace(Regex("[^A-Za-z0-9_\\- ]"), "")
                ?.trim()
                ?.replace(' ', '_')
                ?.take(28)
                ?.takeIf { it.isNotBlank() }
                ?: "AeroDrop_Note_${System.currentTimeMillis() % 100000}"
            val fileName = if (safeTitle.endsWith(".txt", ignoreCase = true)) safeTitle else "$safeTitle.txt"
            val file = File(dir, fileName)
            file.writeText(clean, Charsets.UTF_8)
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrElse {
                Uri.fromFile(file)
            }
            SelectedFileItem(
                id = UUID.randomUUID().toString(),
                uri = uri,
                name = fileName,
                sizeBytes = file.length(),
                mimeType = "text/plain"
            )
        }.getOrNull()
    }

    fun resolveSelectedFiles(context: Context, uris: List<Uri>): List<SelectedFileItem> {
        val resolver = context.contentResolver
        return uris.mapNotNull { uri ->
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            var name = "shared_file"
            var size = 0L
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx != -1) {
                                name = cursor.getString(nameIdx) ?: name
                            }
                            if (sizeIdx != -1 && !cursor.isNull(sizeIdx)) {
                                size = cursor.getLong(sizeIdx)
                            }
                        }
                    }
            } catch (_: Exception) {
                return@mapNotNull null
            }

            if (size <= 0L) {
                try {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length > 0) size = afd.length
                    }
                } catch (_: Exception) {
                }
            }

            val mime = resolver.getType(uri)
                ?: guessMimeType(name)
                ?: "application/octet-stream"

            SelectedFileItem(
                id = UUID.randomUUID().toString(),
                uri = uri,
                name = name,
                sizeBytes = size,
                mimeType = mime
            )
        }
    }

    data class DownloadTarget(
        val uri: Uri,
        val outputStream: OutputStream,
        val finalize: () -> Unit,
        val abort: () -> Unit
    )

    fun openDownloadTarget(context: Context, fileName: String, mimeType: String): DownloadTarget {
        val sanitizedName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "received_file" }
        val resolvedMime = mimeType.ifBlank { guessMimeType(sanitizedName) ?: "application/octet-stream" }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sanitizedName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AeroDrop")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore entry for $sanitizedName")
            val stream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open OutputStream for $uri")
            DownloadTarget(
                uri = uri,
                outputStream = stream,
                finalize = {
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                },
                abort = {
                    try {
                        resolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            )
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SendAnywhere"
            )
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            var targetFile = File(downloadsDir, sanitizedName)
            if (targetFile.exists()) {
                val base = sanitizedName.substringBeforeLast('.', sanitizedName)
                val ext = sanitizedName.substringAfterLast('.', "")
                val suffix = System.currentTimeMillis().toString().takeLast(4)
                val uniqueName = if (ext.isNotEmpty()) "${base}_$suffix.$ext" else "${base}_$suffix"
                targetFile = File(downloadsDir, uniqueName)
            }
            val stream = FileOutputStream(targetFile)
            val fileUri = Uri.fromFile(targetFile)
            DownloadTarget(
                uri = fileUri,
                outputStream = stream,
                finalize = {},
                abort = {
                    try {
                        targetFile.delete()
                    } catch (_: Exception) {
                    }
                }
            )
        }
    }

    data class ParallelDownloadTarget(
        val uri: Uri,
        val channel: FileChannel?,
        val fallbackStream: OutputStream?,
        val closeStreams: () -> Unit,
        val finalize: () -> Unit,
        val abort: () -> Unit
    )

    fun openParallelDownloadTarget(context: Context, fileName: String, mimeType: String): ParallelDownloadTarget {
        val sanitizedName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "received_file" }
        val resolvedMime = mimeType.ifBlank { guessMimeType(sanitizedName) ?: "application/octet-stream" }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sanitizedName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AeroDrop")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore entry for $sanitizedName")

            val pfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
            if (pfd != null) {
                val fos = FileOutputStream(pfd.fileDescriptor)
                val channel = fos.channel
                ParallelDownloadTarget(
                    uri = uri,
                    channel = channel,
                    fallbackStream = null,
                    closeStreams = {
                        runCatching { channel.close() }
                        runCatching { fos.close() }
                        runCatching { pfd.close() }
                    },
                    finalize = {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        resolver.update(uri, doneValues, null, null)
                    },
                    abort = {
                        runCatching { channel.close() }
                        runCatching { fos.close() }
                        runCatching { pfd.close() }
                        try {
                            resolver.delete(uri, null, null)
                        } catch (_: Exception) {
                        }
                    }
                )
            } else {
                val stream = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Could not open OutputStream for $uri")
                ParallelDownloadTarget(
                    uri = uri,
                    channel = null,
                    fallbackStream = stream,
                    closeStreams = { runCatching { stream.close() } },
                    finalize = {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        resolver.update(uri, doneValues, null, null)
                    },
                    abort = {
                        runCatching { stream.close() }
                        try {
                            resolver.delete(uri, null, null)
                        } catch (_: Exception) {
                        }
                    }
                )
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SendAnywhere"
            )
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            var targetFile = File(downloadsDir, sanitizedName)
            if (targetFile.exists()) {
                val base = sanitizedName.substringBeforeLast('.', sanitizedName)
                val ext = sanitizedName.substringAfterLast('.', "")
                val suffix = System.currentTimeMillis().toString().takeLast(4)
                val uniqueName = if (ext.isNotEmpty()) "${base}_$suffix.$ext" else "${base}_$suffix"
                targetFile = File(downloadsDir, uniqueName)
            }
            val raf = RandomAccessFile(targetFile, "rw")
            val channel = raf.channel
            val fileUri = Uri.fromFile(targetFile)
            ParallelDownloadTarget(
                uri = fileUri,
                channel = channel,
                fallbackStream = null,
                closeStreams = {
                    runCatching { channel.close() }
                    runCatching { raf.close() }
                },
                finalize = {},
                abort = {
                    runCatching { channel.close() }
                    runCatching { raf.close() }
                    try {
                        targetFile.delete()
                    } catch (_: Exception) {
                    }
                }
            )
        }
    }

    fun guessMimeType(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}
