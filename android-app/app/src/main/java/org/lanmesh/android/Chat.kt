package org.lanmesh.android

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

internal data class ChatEntry(
    val id: UUID,
    val peer: UUID?,
    val own: Boolean,
    val sender: String,
    val text: String,
    val time: Long = System.currentTimeMillis(),
    val file: Boolean = false,
    val state: String = "",
    val percent: Int? = null,
    val path: String? = null,
    val detail: String = "",
    val source: UUID? = null
)

internal fun List<ChatEntry>.conversation(peer: UUID?) = filter { it.peer == peer }

@Composable
internal fun ChatPane(service: MeshService, group: GroupView, peer: UUID?) {
    val id = group.config.groupId
    val draft = group.drafts[peer].orEmpty()
    val canSend = group.online && (peer == null || group.members.any { it.id == peer && it.online })
    val context = LocalContext.current
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedName by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickedName = null
        picked = uri?.toString()
    }
    LaunchedEffect(picked) {
        picked?.let { raw ->
            pickedName = try { context.documentName(android.net.Uri.parse(raw)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { "所选文件" }
        }
    }
    picked?.let { raw ->
        AlertDialog(onDismissRequest = { picked = null }, title = { Text("确认发送文件") },
            text = { Text("${pickedName ?: "正在读取文件名…"}\n发送给：${if (peer == null) "${group.config.name}（全群）" else "${group.conversationName(peer)}（私聊）"}") },
            confirmButton = { TextButton(enabled = canSend && pickedName != null, onClick = {
                picked = null
                service.sendFile(id, peer, android.net.Uri.parse(raw), pickedName)
            }) { Text("确认发送") } }, dismissButton = { TextButton(onClick = { picked = null }) { Text("取消") } })
    }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val row = exporting?.let(UUID::fromString)
        if (row != null && uri != null) service.exportFile(group.config.groupId, row, uri)
        exporting = null
    }
    var previewId by rememberSaveable(id, peer) { mutableStateOf<String?>(null) }
    fun export(entry: ChatEntry) {
        exporting = entry.id.toString()
        destination.launch(entry.text.substringAfterLast('/').substringAfterLast('\\').ifBlank { "文件" })
    }
    val focus = LocalFocusManager.current
    val entries = remember(group.messages, peer) { group.messages.conversation(peer).asReversed() }
    val scroll = rememberLazyListState()
    val awayFromLatest by remember { derivedStateOf { scroll.firstVisibleItemIndex > 1 } }
    val scope = rememberCoroutineScope()
    LaunchedEffect(entries.firstOrNull()?.id) {
        if (scroll.firstVisibleItemIndex <= 1 || entries.firstOrNull()?.own == true) scroll.scrollToItem(0)
    }
    val preview = previewId?.let { row -> group.messages.find { it.id.toString() == row } }
    // Resolve notification navigation in the same composition as resume. The
    // previously visible conversation must not briefly be marked read first.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val reading = lifecycle == Lifecycle.State.RESUMED && preview?.path == null && picked == null
    DisposableEffect(service, id, peer, reading) {
        if (reading) service.readConversation(id, peer)
        onDispose { if (reading) service.closeConversation(id, peer) }
    }
    if (preview?.path != null) {
        BackHandler { previewId = null }
        AttachmentPreview(preview, onBack = { previewId = null }, save = { export(preview) })
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (entries.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Text("暂无消息。聊天记录保留到本次会话结束。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll, reverseLayout = true,
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(entries, key = { it.id.toString() }) { entry ->
                MessageBubble(entry, canSend, group, save = { export(entry) },
                    preview = { previewId = entry.id.toString() }, resume = { service.resumeFile(id, entry.id) }, retry = { service.retryText(id, entry.id) },
                    stop = { service.stopFile(id, entry.id) })
            }
        }
        if (awayFromLatest) TextButton(onClick = { scope.launch { scroll.scrollToItem(0) } },
            modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("回到最新消息") }
        HorizontalDivider()
        OutlinedTextField(draft, { service.draft(id, peer, it) }, Modifier.fillMaxWidth().padding(top = 8.dp),
            label = { Text(if (peer == null) "群消息" else "私聊消息") }, maxLines = 4)
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = canSend, onClick = { picker.launch(arrayOf("*/*")) }) { Text("发送文件") }
            Button(enabled = canSend && draft.isNotBlank(), onClick = {
                service.sendText(group.config.groupId, peer, draft.trim())
                service.draft(id, peer, "")
                focus.clearFocus()
            }) { Text("发送") }
        }
    }
}

@Composable
private fun MessageBubble(entry: ChatEntry, online: Boolean, group: GroupView, save: () -> Unit, resume: () -> Unit,
    retry: () -> Unit, stop: () -> Unit, preview: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val clock = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val clipboard = LocalClipboardManager.current
    var copied by remember(entry.state, entry.detail) { mutableStateOf(false) }
    val resumable = !entry.own && entry.state in listOf("接收中", "等待续传")
    val failedReceive = entry.file && !entry.own && entry.path == null && !resumable && entry.state != "缓存已清理"
    val failedSend = entry.state.startsWith("发送失败")
    val kind = remember(entry.text, entry.file) { if (entry.file) attachmentKind(entry.text) else null }
    val member = group.members.find { it.id == (if (entry.own) group.config.deviceId else entry.source) }
    val name = member?.name ?: if (entry.own) group.config.nickname else entry.sender
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp,
        if (entry.own) Alignment.End else Alignment.Start)) {
        if (!entry.own) Initial(name, member?.avatar)
        Column(Modifier.weight(1f, fill = false), horizontalAlignment = if (entry.own) Alignment.End else Alignment.Start) {
            Text("${entry.sender} · ${clock.format(Date(entry.time))}", style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant)
            Surface(Modifier.padding(top = 3.dp).widthIn(max = 320.dp),
                shape = RoundedCornerShape(14.dp),
                color = when (kind) {
                    AttachmentKind.Video -> colors.tertiaryContainer
                    AttachmentKind.Text -> colors.secondaryContainer
                    AttachmentKind.Image, AttachmentKind.File -> colors.surfaceContainerHigh
                    null -> if (entry.own) colors.primaryContainer else colors.surfaceContainerHigh
                }) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (kind != null) Text(kind.label, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                    if (kind == AttachmentKind.Image && entry.path != null) {
                        AttachmentThumbnail(entry.path, preview)
                    }
                    Text(entry.text, style = MaterialTheme.typography.bodyLarge)
                    if (entry.file && entry.path == null && entry.percent != null && !failedReceive && !failedSend) {
                        LinearProgressIndicator(progress = { entry.percent / 100f }, modifier = Modifier.width(160.dp).padding(vertical = 6.dp))
                    }
                    if (entry.state.isNotBlank()) Text(listOfNotNull(entry.state, entry.percent?.takeUnless { failedReceive || failedSend }?.let { "$it%" }).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall)
                    if (entry.detail.isNotBlank()) Text(entry.detail, style = MaterialTheme.typography.bodySmall)
                    if (entry.own && entry.file && entry.state in setOf("准备发送", "发送中"))
                        TextButton(onClick = stop) { Text("停止发送") }
                    if (entry.path != null) {
                        if (!entry.own && entry.state != "已保存") Text("请在会话结束前另存，缓存最多保留 7 天。", style = MaterialTheme.typography.bodySmall)
                        Row {
                            if (kind?.action != null) TextButton(onClick = preview) { Text(kind.action) }
                            TextButton(onClick = save) { Text("另存为") }
                        }
                    } else if (resumable) {
                        TextButton(enabled = online, onClick = resume) { Text("请求续传") }
                    } else if (failedReceive) {
                        Text("文件未保存，请让发送者重新发送。", style = MaterialTheme.typography.bodySmall)
                    } else if (failedSend && !entry.file) {
                        TextButton(enabled = online, onClick = retry) { Text("重试发送") }
                    } else if (failedSend) {
                        Text("请检查连接和文件，再选择文件发送。", style = MaterialTheme.typography.bodySmall)
                    }
                    if (failedReceive || failedSend || entry.state.startsWith("保存失败") || entry.detail.startsWith("请求续传失败")) {
                        TextButton(onClick = {
                            val description = listOf("群组：${group.config.name}", "会话：${group.conversationName(entry.peer)}",
                                "时间：${DateFormat.getDateTimeInstance().format(Date(entry.time))}", "消息编号：${entry.id}",
                                if (entry.file) "文件：${entry.text}" else "文本发送", entry.state, entry.detail).filter(String::isNotBlank)
                            clipboard.setText(AnnotatedString(description.joinToString("\n")))
                            copied = true
                        }) { Text(if (copied) "已复制" else "复制错误") }
                    }
                }
            }
        }
        if (entry.own) Initial(name, member?.avatar)
    }
}
