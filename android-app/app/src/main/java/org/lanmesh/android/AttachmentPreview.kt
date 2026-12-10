package org.lanmesh.android

import android.graphics.BitmapFactory
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PushbackInputStream

internal enum class AttachmentKind(val label: String, val action: String?) {
    File("文件", null), Text("文本文件", "查看文本"), Image("图片", "查看图片"), Video("视频", "播放视频")
}

internal fun attachmentKind(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg", "png", "gif", "webp", "bmp" -> AttachmentKind.Image
    "mp4", "m4v", "webm", "mov", "3gp" -> AttachmentKind.Video
    "txt", "md", "log", "csv", "json", "xml", "yaml", "yml", "ini", "toml", "html", "css", "js" -> AttachmentKind.Text
    else -> AttachmentKind.File
}

private fun sampledImage(path: String, limit: Int): android.graphics.Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > limit) sample *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable
private fun FileImage(path: String, limit: Int, alt: String, modifier: Modifier, thumbnail: Boolean) {
    var bitmap by remember(path, limit) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var loaded by remember(path, limit) { mutableStateOf(false) }
    LaunchedEffect(path, limit) {
        bitmap = withContext(Dispatchers.IO) { sampledImage(path, limit) }
        loaded = true
    }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), alt, modifier)
    else if (!thumbnail) Text(if (loaded) "图片无法读取，缓存可能已清理或格式不受支持。" else "正在读取图片…")
}

@Composable
internal fun AttachmentThumbnail(path: String, open: () -> Unit) {
    FileImage(path, 320, "查看图片", Modifier.size(144.dp, 90.dp).clickable(onClick = open), true)
}

@Composable
internal fun AttachmentPreview(entry: ChatEntry, onBack: () -> Unit, save: () -> Unit) {
    val path = entry.path ?: return
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("返回聊天") }
            Text(entry.text, Modifier.weight(1f), maxLines = 2, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = save) { Text("另存为") }
        }
        if (entry.state == "已保存" || entry.state.startsWith("保存失败")) Text(entry.state)
        when (attachmentKind(entry.text)) {
            AttachmentKind.Text -> TextPreview(path)
            AttachmentKind.Image -> FileImage(path, 2048, entry.text, Modifier.fillMaxSize(), false)
            AttachmentKind.Video -> VideoPreview(path)
            AttachmentKind.File -> Unit
        }
    }
}

@Composable
private fun TextPreview(path: String) {
    var page by remember(path) { mutableStateOf("正在读取文本…") }
    var more by remember(path) { mutableStateOf(false) }
    val next = remember(path) { Channel<Unit>(Channel.CONFLATED) }
    val scroll = rememberScrollState()
    LaunchedEffect(path) {
        try {
            withContext(Dispatchers.IO) {
                PushbackInputStream(File(path).inputStream().buffered(), 3).use { input ->
                    val prefix = ByteArray(3)
                    val count = input.read(prefix).coerceAtLeast(0)
                    val charset = when {
                        count >= 2 && prefix[0] == (-1).toByte() && prefix[1] == (-2).toByte() -> Charsets.UTF_16LE
                        count >= 2 && prefix[0] == (-2).toByte() && prefix[1] == (-1).toByte() -> Charsets.UTF_16BE
                        else -> Charsets.UTF_8
                    }
                    input.unread(prefix, 0, count)
                    val reader = input.reader(charset).buffered()
                    val buffer = CharArray(32 * 1024)
                    var first = true
                    while (true) {
                        val read = reader.read(buffer)
                        var text = if (read < 0) "" else String(buffer, 0, read)
                        if (first) text = text.removePrefix("\uFEFF")
                        if (text.lastOrNull()?.isHighSurrogate() == true) {
                            val tail = reader.read()
                            if (tail >= 0) text += tail.toChar()
                        }
                        reader.mark(1)
                        val remaining = reader.read() >= 0
                        reader.reset()
                        withContext(Dispatchers.Main) {
                            page = if (first && text.isEmpty() && !remaining) "空文本文件" else text
                            more = remaining
                            scroll.scrollTo(0)
                        }
                        if (!remaining) break
                        first = false
                        next.receive()
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { page = "文本无法读取，缓存可能已清理。"; more = false }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) { SelectionContainer { Text(page) } }
        if (more) TextButton(onClick = { more = false; next.trySend(Unit) }) { Text("继续读取") }
    }
}

@Composable
private fun VideoPreview(path: String) {
    var error by remember(path) { mutableStateOf(false) }
    if (error) { Text("视频无法播放，缓存可能已清理或设备不支持此编码。"); return }
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
        VideoView(context).apply {
            val controls = MediaController(context)
            controls.setAnchorView(this)
            setMediaController(controls)
            setOnErrorListener { _, _, _ -> error = true; true }
            setVideoPath(path)
            start()
        }
    }, onRelease = { it.stopPlayback() }, update = {})
}
