package org.lanmesh.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

internal suspend fun Context.documentName(uri: Uri): String = withContext(Dispatchers.IO) {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }?.takeIf { it.isNotBlank() } ?: "文件"
}

internal suspend fun Context.withPickedFile(uri: Uri, send: suspend (File, String) -> Unit) {
    withContext(Dispatchers.IO) {
        val name = documentName(uri)
        val file = File.createTempFile("outgoing-", ".bin", attachmentCache())
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("无法打开所选文件")
            input.use { src -> file.outputStream().use { dst ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = src.read(buffer)
                    if (count < 0) break
                    dst.write(buffer, 0, count)
                }
            } }
            send(file, name)
        } finally { file.delete() }
    }
}
