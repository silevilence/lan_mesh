package org.lanmesh.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
internal fun MeshApp(service: MeshService, batteryRestricted: Boolean, batterySettings: () -> Unit,
    notificationsEnabled: Boolean, notificationSettings: () -> Unit, requestNotifications: () -> Unit,
    initialChat: Conversation?, messageChannelEnabled: Boolean, messageSettings: () -> Unit) {
    val profile by service.profile.collectAsStateWithLifecycle()
    val groups by service.groups.collectAsStateWithLifecycle()
    val network by service.network.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(if (initialChat == null) "home" else "group") }
    var selected by rememberSaveable { mutableStateOf(initialChat?.group?.toString()) }
    var direct by rememberSaveable { mutableStateOf(initialChat?.peer?.toString()) }
    val group = selected?.let { groups[UUID.fromString(it)] }
    val back = { direct = null; page = "home" }
    BackHandler(enabled = page != "home", onBack = back)
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF75DBC9))
        else lightColorScheme(primary = Color(0xFF006B61), secondary = Color(0xFF42635D),
            primaryContainer = Color(0xFF9DF2E0), onPrimaryContainer = Color(0xFF003B34))
    MaterialTheme(colorScheme = scheme) {
        StartupUpdate(service.updates) { page = "settings" }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().fillMaxSize()
                .widthIn(max = 720.dp).padding(horizontal = 20.dp)) {
                when {
                    page == "settings" -> {
                        ScreenTitle("设置", back)
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("个人资料", style = MaterialTheme.typography.titleMedium)
                            var name by rememberSaveable(profile.name) { mutableStateOf(profile.name.orEmpty()) }
                            if (profile.choices.isNotEmpty()) {
                                Text("各群原来的昵称不同。请选择或输入以后使用的昵称。")
                                profile.choices.forEach { TextButton(onClick = { name = it }) { Text(it) } }
                            }
                            OutlinedTextField(name, { name = it }, label = { Text("我的昵称") }, singleLine = true)
                            Button(enabled = name.isNotBlank() && name.trim() != profile.name,
                                onClick = { service.setNickname(name) }) { Text("保存昵称") }
                            val avatar by service.personalAvatar.collectAsStateWithLifecycle()
                            AvatarSettings(name, avatar.image, service::setAvatar)
                            MessageSettings(service.messageNotifications, messageChannelEnabled, messageSettings)
                            NetworkRecognition(service)
                            UpdateSettings(service.updates)
                            ConnectionSettings(batteryRestricted, batterySettings, notificationsEnabled, notificationSettings)
                        }
                    }
                    page == "join" -> JoinScreen(service, groups, back, { id ->
                        selected = id.toString()
                        page = "group"
                    }) { relay ->
                        selected = service.join(relay).toString()
                        page = "group"
                        requestNotifications()
                    }
                    page == "group" && group != null -> key(group.config.groupId) { GroupScreen(service, group, back,
                        direct?.let(UUID::fromString), { direct = it?.toString() }) {
                        service.leave(group.config.groupId)
                        back()
                    } }
                    else -> {
                        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("我的群组", style = MaterialTheme.typography.headlineMedium)
                            Button(onClick = { page = if (profile.name == null) "settings" else "join" }) { Text("加入群组") }
                        }
                        if (groups.isEmpty()) {
                            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                Text("尚未加入群组", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(groups.values.toList(), key = { it.config.groupId.toString() }) { item ->
                                val sources = item.unread.keys.joinToString("、") { item.conversationName(it) }
                                val detail = listOfNotNull(item.config.address, sources.takeIf { it.isNotEmpty() }?.let { "未读：$it" },
                                    item.connectionIssue).joinToString("\n")
                                FilledTonalCard(item.config.name, detail, status(item), item.groupAvatar) {
                                    selected = item.config.groupId.toString()
                                    page = "group"
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(network, style = MaterialTheme.typography.labelLarge)
                            TextButton(onClick = { page = "settings" }) { Text("设置") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilledTonalCard(title: String, detail: String, state: String, image: String? = null, select: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(14.dp)) {
        ListItem(modifier = Modifier.clickable(onClick = select),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Initial(title, image) }, headlineContent = { Text(title, maxLines = 2) },
            supportingContent = { Text(detail, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            trailingContent = { Text(state, style = MaterialTheme.typography.labelMedium) })
    }
}

@Composable
internal fun Initial(name: String, image: String? = null) {
    val bitmap = remember(image) { avatarBitmap(image)?.asImageBitmap() }
    if (bitmap != null) {
        androidx.compose.foundation.Image(bitmap, contentDescription = null,
            modifier = Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)))
        return
    }
    Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center) {
        Text(avatarInitial(name), color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.SemiBold)
    }
}

internal fun status(group: GroupView) = when {
    group.online -> "已连接"
    group.waitingForNetwork -> "等待已知网络"
    group.connectionIssue != null -> "连接遇到问题"
    group.previouslyConnected -> "正在重连"
    else -> "正在连接"
}

internal fun GroupView.conversationName(peer: UUID?): String = if (peer == null) "群聊" else
    members.find { it.id == peer }?.name ?: messages.lastOrNull { it.peer == peer && !it.own }?.sender ?: peer.toString().take(8)

@Composable
internal fun ScreenTitle(text: String, back: () -> Unit, leading: (@Composable () -> Unit)? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = back) { Text("返回") }
        leading?.invoke()
        Text(text, Modifier.weight(1f).padding(horizontal = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleLarge)
        action()
    }
}

@Composable
private fun JoinScreen(service: MeshService, groups: Map<UUID, GroupView>, back: () -> Unit,
    open: (UUID) -> Unit, join: (FoundRelay) -> Unit) {
    var manual by rememberSaveable { mutableStateOf(false) }
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("") }
    var alias by rememberSaveable { mutableStateOf("") }
    var addressError by remember { mutableStateOf<String?>(null) }
    var relays by remember { mutableStateOf(emptyList<FoundRelay>()) }
    var scanning by remember { mutableStateOf(false) }
    var joining by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var scan by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(manual, scan) {
        error = null
        if (!manual) {
            scanning = true
            try { relays = service.discover() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = "发现失败：${e.localizedMessage}" }
            finally { scanning = false }
        }
    }
    ScreenTitle("加入群组", back)
    TabRow(selectedTabIndex = if (manual) 1 else 0) {
        Tab(selected = !manual, enabled = !joining, onClick = { manual = false }, text = { Text("附近群组") })
        Tab(selected = manual, enabled = !joining, onClick = { manual = true }, text = { Text("手动加入") })
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NetworkRecognition(service)
        if (manual) {
            val needsPort = !host.contains("lanmesh:", true) && !host.contains("]:") && host.count { it == ':' } != 1
            val portError = needsPort && addressError?.contains("端口范围") == true
            OutlinedTextField(host, { host = it; addressError = null; error = null }, Modifier.fillMaxWidth(),
                label = { Text("群组地址或分享码") }, placeholder = { Text("192.168.1.8:7000") },
                supportingText = { Text(addressError?.takeUnless { portError } ?: "可粘贴 Windows 的完整邀请、分享码或 IP:端口") },
                isError = addressError != null && !portError, maxLines = 3)
            if (needsPort) OutlinedTextField(port, { port = it; addressError = null }, Modifier.fillMaxWidth(), singleLine = true,
                isError = portError, supportingText = if (portError) ({ Text(addressError.orEmpty()) }) else null,
                label = { Text("TCP 端口") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(alias, { alias = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("本机群名（可选）") })
            Button(enabled = !joining && host.isNotBlank(), onClick = {
                val invite = try { joinAddress(host, port) } catch (e: IllegalArgumentException) {
                    addressError = e.message
                    return@Button
                }
                joining = true
                error = null
                scope.launch {
                    try {
                        var lastError: Exception? = null
                        val relay = invite.addresses.firstNotNullOfOrNull { address ->
                            try {
                                val group = MeshSession.probe(address)
                                require(invite.group == null || group == invite.group) { "此地址对应其他群组，请索取新邀请。" }
                                val name = alias.trim().ifBlank { groups[group]?.config?.name ?: invite.name
                                    ?: relays.find { it.group == group }?.name ?: "群组 ${group.toString().take(8)}" }
                                FoundRelay(group, name, address)
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { lastError = e; null }
                        } ?: throw lastError ?: IllegalArgumentException("邀请中没有可用地址")
                        join(relay)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = "加入失败：${e.localizedMessage}" }
                    finally { joining = false }
                }
            }) { Text(if (joining) "正在连接…" else "连接群组") }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("局域网中的群组", style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = !scanning, onClick = { scan++ }) { Text("刷新") }
            }
            if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (relays.isEmpty() && error == null) Text("未发现群组。请连接同一局域网，或请建群人在 Windows 的“邀请成员”中复制邀请或群组地址，再点“手动加入”。")
            for (relay in relays) {
                val saved = groups[relay.group]
                FilledTonalCard(saved?.config?.name ?: relay.name, relay.address, if (saved == null) "加入" else "已加入") {
                    if (saved != null && saved.config.address == relay.address) open(relay.group)
                    else if (saved != null) join(relay.copy(name = saved.config.name))
                    else join(relay)
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun GroupScreen(service: MeshService, group: GroupView, back: () -> Unit,
    peer: UUID?, selectPeer: (UUID?) -> Unit, leave: () -> Unit) {
    val network by service.network.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    var members by rememberSaveable { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var unreadMenu by remember { mutableStateOf(false) }
    BackHandler(enabled = peer != null) { selectPeer(null) }
    if (peer != null) {
        ScreenTitle(group.conversationName(peer), { selectPeer(null) })
        val peerOnline = group.members.any { it.id == peer && it.online }
        Text("私聊 · ${group.config.name} · ${if (!group.online) "群组已断开" else if (peerOnline) "对方在线" else "对方离线，可先写草稿"}",
            style = MaterialTheme.typography.labelLarge)
        ConnectionFeedback(group, service)
        key(peer) { ChatPane(service, group, peer) }
        return
    }
    ScreenTitle(group.config.name, back, leading = { Initial(group.config.name, group.groupAvatar) }) {
        TextButton(onClick = { edit = true }) { Text("群设置") }
        TextButton(onClick = { confirm = true }) { Text("退出群组") }
    }
    Text("${status(group)} · $network · ${group.config.address}", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    ConnectionFeedback(group, service)
    if (group.unread.isNotEmpty()) Box {
        TextButton(onClick = { unreadMenu = true }) { Text("查看未读消息（${group.unread.values.sum()}）") }
        DropdownMenu(expanded = unreadMenu, onDismissRequest = { unreadMenu = false }) {
            group.unread.forEach { (id, count) ->
                DropdownMenuItem(text = { Text("${group.conversationName(id)} · $count 条未读") }, onClick = {
                    unreadMenu = false
                    members = false
                    selectPeer(id)
                })
            }
        }
    }
    TabRow(selectedTabIndex = if (members) 1 else 0) {
        Tab(!members, onClick = { members = false }, text = { Text("群聊") })
        Tab(members, onClick = { members = true }, text = { Text("成员") })
    }
    if (members) MemberList(group) { selectPeer(it.id) }
    else ChatPane(service, group, null)
    if (edit) {
        var name by rememberSaveable { mutableStateOf(group.config.name) }
        AlertDialog(onDismissRequest = { edit = false }, title = { Text("群组设置") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                group.maxRelays?.let { Text("消息最多经过 ${it} 台中继") }
                OutlinedTextField(name, { name = it }, label = { Text("本机群名") }, singleLine = true)
            } }, confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
                service.updateGroup(group.config.groupId, name)
                edit = false
            }) { Text("保存") } }, dismissButton = { TextButton(onClick = { edit = false }) { Text("取消") } })
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("退出“${group.config.name}”？") },
        text = { Text("退出后会移除本机的群组身份、聊天记录和未另存的文件。请先另存需要保留的文件。") },
        confirmButton = { TextButton(onClick = leave) { Text("退出") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
}

@Composable
private fun ConnectionFeedback(group: GroupView, service: MeshService) {
    if (!group.online) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(group.connectionIssue ?: if (group.waitingForNetwork) "等待已知网络" else if (group.previouslyConnected) "连接已断开，正在自动重连。" else "正在连接中继…",
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { service.retry(group.config.groupId) }) { Text("在当前网络连接") }
    }
    group.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
internal fun MemberList(group: GroupView, select: ((Member) -> Unit)? = null) {
    LazyColumn {
        items(group.members.sortedWith(compareByDescending<Member> { it.online }.thenBy { it.name }),
            key = { it.id.toString() }) { member ->
            val me = member.id == group.config.deviceId
            ListItem(modifier = if (select != null && !me) Modifier.clickable { select(member) } else Modifier,
                leadingContent = { Initial(member.name, member.avatar) },
                headlineContent = { Text(if (me) "${member.name}（我）" else member.name) },
                supportingContent = { Text(member.id.toString(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingContent = { Column(horizontalAlignment = Alignment.End) {
                    Text(if (group.online && member.online) "在线" else "离线")
                    group.unread[member.id]?.let { Text("$it 条未读", color = MaterialTheme.colorScheme.primary) }
                } })
        }
    }
}
