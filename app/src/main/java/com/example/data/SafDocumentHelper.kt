package com.example.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

data class SafPickedEntry(
    val name: String,
    val uri: Uri,
    val relativePath: String
)

object SafDocumentHelper {

    fun queryDisplayName(context: Context, uri: Uri): String {
        val resolver = context.contentResolver
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "file"
    }

    fun querySize(context: Context, uri: Uri): Long {
        val resolver = context.contentResolver
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        return cursor.getLong(idx)
                    }
                }
            }
        }
        return -1L
    }

    fun listTreeFiles(context: Context, treeUri: Uri, maxDepth: Int = 3): List<SafPickedEntry> {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val out = ArrayList<SafPickedEntry>()
        walkTree(context.contentResolver, treeUri, rootDocId, "", 0, maxDepth, out)
        return out
    }

    private fun walkTree(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        prefix: String,
        depth: Int,
        maxDepth: Int,
        out: MutableList<SafPickedEntry>
    ) {
        if (depth > maxDepth) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

            while (cursor.moveToNext()) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walkTree(resolver, treeUri, docId, rel, depth + 1, maxDepth, out)
                } else {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    out.add(SafPickedEntry(name = name, uri = docUri, relativePath = rel))
                }
            }
        }
    }

    fun copyUriToFile(
        context: Context,
        uri: Uri,
        destFile: File,
        onProgress: ((bytesCopied: Long, totalBytes: Long) -> Unit)? = null
    ) {
        destFile.parentFile?.mkdirs()
        val total = querySize(context, uri)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(destFile).use { output ->
                val buf = ByteArray(64 * 1024)
                var totalRead = 0L
                var lastReportMs = 0L
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    output.write(buf, 0, read)
                    totalRead += read
                    if (onProgress != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 180L) {
                            lastReportMs = now
                            onProgress(totalRead, total)
                        }
                    }
                }
                onProgress?.invoke(totalRead, total)
            }
        } ?: throw IllegalStateException("دسترسی به خواندن فایل انتخاب‌شده ممکن نشد")
    }
}
