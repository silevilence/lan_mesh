package org.lanmesh.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Binder
import android.os.IBinder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class GroupView(
    val config: GroupConfig,
    val online: Boolean = false,
    val maxRelays: Int? = null,
    val groupAvatar: String? = null,
    val error: String? = null,
    val members: List<Member> = emptyList(),
    val messages: List<ChatEntry> = emptyList(),
    val previouslyConnected: Boolean = false,
    val connectionIssue: String? = null,
    val waitingForNetwork: Boolean = false,
    val unread: Map<UUID?, Int> = emptyMap(),
    val drafts: Map<UUID?, String> = emptyMap()
)

private class GroupRuntime(var config: GroupConfig) {
    var session: MeshSession? = null
    var membersJob: Job? = null
    var membersDirty = false
    var manualRoute: NetworkRoute? = null
    var retryJob: Job? = null
    var ticket = 0L
    var backoff = 1_000L
    val uploads = mutableMapOf<UUID, Job>()
}

class MeshService : Service() {
    inner class LocalBinder : Binder() { internal val service get() = this@MeshService }
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionLifetime = SupervisorJob()
    private val sessionScope = CoroutineScope(sessionLifetime + Dispatchers.Main.immediate)
    private val transitions = mutableMapOf<UUID, Job>()
    private val runtimes = mutableMapOf<UUID, GroupRuntime>()
    private val current = MutableStateFlow<Map<UUID, GroupView>>(emptyMap())
    internal val groups = current.asStateFlow()
    internal lateinit var messageNotifications: MessageNotifications
        private set
    private var foreground = false
    private var reading: Pair<UUID, UUID?>? = null
    private lateinit var monitor: MeshNetwork
    private var route = NetworkRoute(null, "网络已断开", null)
    internal fun refreshNetwork() {
        if (foreground) showForeground(fromActivity = true)
        monitor.refresh()
    }
    private val currentNetwork = MutableStateFlow("正在获取网络状态")
    internal val network = currentNetwork.asStateFlow()

    internal val updates by lazy { OfficialUpdates(applicationContext, scope) }
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private fun savedGroups(): List<GroupConfig> {
        val rows = JSONArray(prefs.getString("groups", "[]"))
        return List(rows.length()) { GroupConfig.from(rows.getJSONObject(it)) }
    }
    internal val personalAvatar by lazy { MutableStateFlow(PersonalAvatar(prefs.getLong("avatarRevision", 0L), prefs.getString("avatar", null))) }
    internal fun setAvatar(image: String?) {
        val value = PersonalAvatar(maxOf(System.currentTimeMillis(), personalAvatar.value.revision + 1), image)
        prefs.edit().putLong("avatarRevision", value.revision).putString("avatar", image).apply()
        personalAvatar.value = value
        for ((id, runtime) in runtimes) transition(id) {
            if (runtimes[id] !== runtime) return@transition
            try { runtime.session?.avatar(value); refreshMembers(runtime) }
            catch (e: Exception) { if (current.value[id]?.online == true) change(id) { it.copy(error = "头像同步失败：${e.localizedMessage}") } }
        }
    }
    internal lateinit var profile: MutableStateFlow<NicknameProfile>
        private set

    override fun onCreate() {
        super.onCreate()
        messageNotifications = MessageNotifications(this, scope, groups, ::updateNotification)
        val initial = nicknameProfile(prefs.getString("nickname", null), savedGroups().map { it.nickname }, android.os.Build.MODEL)
        profile = MutableStateFlow(initial)
        initial.name?.let { prefs.edit().putString("nickname", it).apply() }
        scope.launch {
            while (isActive) {
                val completed = current.value.values.flatMap { group ->
                    group.messages.mapNotNull { message -> message.path?.let { Triple(group.config.groupId, message.id, it) } }
                }
                val removed = withContext(Dispatchers.IO) {
                    cleanOldAttachmentSessions()
                    completed.filter { (_, _, path) ->
                        val file = java.io.File(path)
                        file.isFile && file.lastModified() < System.currentTimeMillis() - CACHE_WEEK && file.delete()
                    }
                }
                for ((group, id, path) in removed) editMessage(group, id) {
                    if (it.path == path) it.copy(path = null, state = "缓存已清理", percent = null) else it
                }
                delay(60 * 60 * 1000L)
            }
        }
        monitor = MeshNetwork(this, ::networkChanged)
        monitor.start()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "群组连接", NotificationManager.IMPORTANCE_LOW)
        )
    }

    internal fun networkChanged(next: NetworkRoute) {
        if (route == next) return
        route = next
        currentNetwork.value = next.transport
        for (runtime in runtimes.values) {
            runtime.backoff = 1_000
            schedule(runtime)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The launcher requests foreground startup only from a visible activity.
        showForeground(fromActivity = intent != null)
        foreground = true
        for (saved in savedGroups()) {
            val config = saved.copy(nickname = profile.value.name ?: saved.nickname)
            if (config.groupId !in runtimes) attach(config)
        }
        updateNotification()
        return if (runtimes.isEmpty()) START_NOT_STICKY else START_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    internal suspend fun discover(): List<FoundRelay> = monitor.discover()

    internal fun join(relay: FoundRelay): UUID {
        monitor.refresh()
        val nickname = checkNotNull(profile.value.name)
        val previous = runtimes[relay.group]
        if (previous == null) {
            val config = GroupConfig(relay.group, UUID.randomUUID(), relay.address, relay.name.ifBlank { relay.address }, nickname)
            attach(config, manual = true)
            persist()
        } else {
            updateGroup(relay.group, relay.name.ifBlank { previous.config.name }, relay.address)
        }
        if (!foreground) startForegroundService(Intent(this, MeshService::class.java))
        return relay.group
    }

    internal fun leave(id: UUID) {
        detach(id)
        persist()
        updateNotification()
    }

    private fun attach(config: GroupConfig, manual: Boolean = false) {
        val runtime = GroupRuntime(config)
        val id = config.groupId
        runtimes[id] = runtime
        current.value += id to GroupView(config, groupAvatar = prefs.getString("groupAvatar-$id", null),
            maxRelays = prefs.getInt("maxRelays-$id", -1).takeIf { it >= 0 })
        schedule(runtime, manual)
    }

    private fun schedule(runtime: GroupRuntime, manual: Boolean = false, delayMs: Long = 1_000, failure: String? = null) {
        val id = runtime.config.groupId
        if (manual) runtime.manualRoute = route
        if (runtime.manualRoute != route) runtime.manualRoute = null
        val requested = runtime.manualRoute != null
        val ticket = ++runtime.ticket
        runtime.retryJob?.cancel()
        if (current.value[id]?.online != false) return
        val network = route
        val allowed = network.allows(runtime.config.networks, requested)
        change(id) { it.copy(waitingForNetwork = !allowed, connectionIssue = failure) }
        if (!allowed) return
        runtime.retryJob = scope.launch {
            delay(if (requested) 0 else delayMs)
            transition(id) {
                monitor.refresh()
                if (runtimes[id] !== runtime || runtime.ticket != ticket || route != network || current.value[id]?.online != false)
                    return@transition
                runtime.manualRoute = null
                try {
                    val session = runtime.session ?: MeshSession.open(runtime.config, attachmentCache(), java.io.File(filesDir, "group-settings"), personalAvatar.value.takeIf { it.revision > 0 }) { raw ->
                        scope.launch { if (runtimes[id] === runtime) event(runtime, JSONObject(raw)) }
                    }.also { runtime.session = it }
                    if (runtime.ticket != ticket || runtimes[id] !== runtime) return@transition
                    session.connectOnce(runtime.config.address)
                    monitor.refresh()
                    val key = network.identity
                    if (requested && runtimes[id] === runtime && route == network && runtime.ticket == ticket &&
                        key != null && key !in runtime.config.networks) {
                        runtime.config = runtime.config.copy(networks = runtime.config.networks + key)
                        change(id) { it.copy(config = runtime.config) }
                        persist()
                    }
                } catch (e: Exception) {
                    if (runtimes[id] === runtime && runtime.ticket == ticket) {
                        val wait = runtime.backoff
                        runtime.backoff = (wait * 2).coerceAtMost(60_000L)
                        schedule(runtime, delayMs = wait, failure = e.localizedMessage ?: "中继暂不可用")
                    }
                }
            }
        }
    }

    internal fun retry(id: UUID) {
        monitor.refresh()
        runtimes[id]?.let { schedule(it, manual = true) }
    }

    internal fun setNickname(value: String) {
        val name = value.trim()
        require(name.isNotEmpty())
        prefs.edit().putString("nickname", name).apply()
        profile.value = NicknameProfile(name)
        for ((id, runtime) in runtimes) {
            runtime.config = runtime.config.copy(nickname = name)
            change(id) { it.copy(config = runtime.config) }
            transition(id) {
                if (runtimes[id] !== runtime) return@transition
                try {
                    runtime.session?.rename(runtime.config.nickname)
                    refreshMembers(runtime)
                } catch (e: Exception) {
                    change(id) { it.copy(error = "昵称同步失败：${e.localizedMessage}") }
                }
            }
        }
    }

    internal fun updateGroup(id: UUID, name: String, address: String? = null) {
        val runtime = runtimes[id] ?: return
        transition(id) {
            if (runtimes[id] !== runtime) return@transition
            try {
                val config = runtime.config
                val next = config.copy(name = name.trim().ifEmpty { config.name },
                    address = address ?: config.address)
                if (next.address != config.address) runtime.session?.disconnect()
                if (runtimes[id] !== runtime) return@transition
                runtime.config = next.copy(nickname = runtime.config.nickname)
                change(id) { it.copy(config = runtime.config, error = null) }
                refreshMembers(runtime)
                persist()
                if (address != null && (next.address != config.address || current.value[id]?.online == false)) retry(id)
            } catch (e: Exception) {
                if (runtimes[id] === runtime) change(id) { it.copy(error = "群组设置未保存：${e.localizedMessage}") }
            }
        }
    }

    // Native open/close may suspend. A replacement must finish retiring the old
    // socket before it announces the same device identity on a new connection.
    private fun transition(id: UUID, action: suspend () -> Unit) {
        val previous = transitions[id]
        val job = sessionScope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            action()
        }
        transitions[id] = job
        job.invokeOnCompletion { if (transitions[id] === job) transitions.remove(id) }
        job.start()
    }

    private fun event(runtime: GroupRuntime, event: JSONObject) {
        val id = runtime.config.groupId
        when (event.getString("type")) {
            "connection" -> {
                val online = event.getBoolean("online")
                change(id) { it.copy(online = online, previouslyConnected = online || it.previouslyConnected, connectionIssue = null, waitingForNetwork = false) }
                if (online) runtime.backoff = 1_000 else schedule(runtime)
                refreshMembers(runtime)
                updateNotification()
            }
            "sent" -> editMessage(id, UUID.fromString(event.getString("id"))) { it.copy(percent = event.getInt("percent"), path = event.nullableString("path") ?: it.path) }
            "received" -> {
                val source = event.getString("source")
                val row = ChatEntry(UUID.fromString(event.getString("id")), event.nullableString("peer")?.let(UUID::fromString),
                    false, event.nullableString("sender") ?: source.take(8), event.getString("name"), event.getLong("time"),
                    source = UUID.fromString(source), file = true, state = event.getString("state"), percent = event.getInt("percent"), path = event.nullableString("path"))
                receive(id, row)
            }
            "text" -> {
                val source = UUID.fromString(event.getString("source"))
                val sender = event.nullableString("name") ?: current.value[id]?.members?.find { it.id == source }?.name
                    ?: source.toString().take(8)
                val entry = ChatEntry(UUID.fromString(event.getString("id")), event.nullableString("peer")?.let(UUID::fromString),
                    false, sender, event.getString("content"), event.getLong("time"), source = source)
                receive(id, entry)
            }
            "group_settings" -> {
                val settings = event.getJSONObject("settings")
                val avatar = settings.nullableString("avatar")
                val limit = settings.getInt("max_relays")
                prefs.edit().putString("groupAvatar-$id", avatar).putInt("maxRelays-$id", limit).apply()
                change(id) { it.copy(groupAvatar = avatar, maxRelays = limit) }
            }
            "members" -> refreshMembers(runtime)
            "warning" -> change(id) { it.copy(error = event.getString("text")) }
        }
    }

    private fun receive(id: UUID, entry: ChatEntry) {
        val view = current.value[id] ?: return
        val index = if (entry.file) view.messages.indexOfFirst { it.id == entry.id } else -1
        if (index >= 0) {
            // Transfer progress edits the original message, even after the chat has been read.
            change(id) { it.copy(messages = it.messages.toMutableList().also { rows -> rows[index] = entry }) }
            return
        }
        val notify = reading != (id to entry.peer)
        val unread = if (!notify) view.unread else
            view.unread + (entry.peer to (view.unread.getOrDefault(entry.peer, 0) + 1))
        change(id) { it.copy(messages = it.messages + entry, unread = unread) }
        if (notify) messageNotifications.incoming(Conversation(id, entry.peer))
    }

    internal fun readConversation(id: UUID, peer: UUID?) {
        reading = id to peer
        if (current.value[id]?.unread?.containsKey(peer) != true) return
        messageNotifications.clear(Conversation(id, peer))
        change(id) { it.copy(unread = it.unread - peer) }
        updateNotification()
    }

    internal fun closeConversation(id: UUID, peer: UUID?) {
        if (reading == (id to peer)) reading = null
    }

    internal fun draft(id: UUID, peer: UUID?, text: String) {
        change(id) { it.copy(drafts = if (text.isEmpty()) it.drafts - peer else it.drafts + (peer to text)) }
    }

    private fun refreshMembers(runtime: GroupRuntime) {
        val session = runtime.session ?: return
        runtime.membersDirty = true
        if (runtime.membersJob?.isActive == true) return
        runtime.membersJob = scope.launch {
            do {
                runtime.membersDirty = false
                val members = try { session.members() } catch (e: Exception) { return@launch }
                if (runtimes[runtime.config.groupId] !== runtime) return@launch
                change(runtime.config.groupId) { it.copy(members = members) }
            } while (runtime.membersDirty)
        }
    }

    internal fun sendText(id: UUID, peer: UUID?, text: String) {
        val runtime = runtimes[id] ?: return
        val entry = ChatEntry(UUID.randomUUID(), peer, true, runtime.config.nickname, text, state = "发送中")
        send(runtime, entry) { session ->
            session.text(peer, text)
        }
    }

    internal fun sendFile(id: UUID, peer: UUID?, uri: android.net.Uri, displayName: String? = null) {
        val runtime = runtimes[id] ?: return
        val entry = ChatEntry(UUID.randomUUID(), peer, true, runtime.config.nickname, displayName ?: "所选文件", file = true, state = "准备发送")
        val job = send(runtime, entry) { session ->
            withPickedFile(uri) { file, name ->
                withContext(Dispatchers.Main) {
                    check(runtimes[id] === runtime) { "群组已关闭" }
                    editMessage(id, entry.id) { if (it.state == "正在停止") it else it.copy(text = name, state = "发送中") }
                }
                session.file(peer, entry.id, file, name)
            }
        }
        runtime.uploads[entry.id] = job
        job.invokeOnCompletion { runtime.uploads.remove(entry.id) }
    }

    internal fun stopFile(group: UUID, row: UUID) {
        val runtime = runtimes[group] ?: return
        val session = runtime.session ?: return
        val job = runtime.uploads[row] ?: return
        val entry = current.value[group]?.messages?.find { it.id == row } ?: return
        if (entry.state !in setOf("准备发送", "发送中")) return
        editMessage(group, row) { it.copy(state = "正在停止") }
        scope.launch {
            try {
                val stopped = session.stopFile(row)
                if (runtimes[group] !== runtime) return@launch
                if (stopped) {
                    job.cancel()
                    editMessage(group, row) { it.copy(state = "已停止发送", detail = "后续分片和续传已停止。已发出的内容无法撤回。") }
                }
                // If the write already finished, its job publishes the actual result.
            } catch (e: Exception) {
                if (runtimes[group] === runtime) editMessage(group, row) {
                    it.copy(state = if (it.state == "正在停止") entry.state else it.state, detail = "停止失败：${e.localizedMessage}")
                }
            }
        }
    }

    internal fun retryText(id: UUID, row: UUID) {
        val runtime = runtimes[id] ?: return
        val entry = current.value[id]?.messages?.find { it.id == row } ?: return
        if (entry.own && !entry.file && entry.state.startsWith("发送失败")) {
            send(runtime, entry.copy(state = "发送中")) { it.text(entry.peer, entry.text) }
        }
    }

    private fun send(runtime: GroupRuntime, entry: ChatEntry, operation: suspend (MeshSession) -> Unit): Job {
        val id = runtime.config.groupId
        change(id) { view ->
            val rows = if (view.messages.any { it.id == entry.id }) view.messages.map { if (it.id == entry.id) entry else it }
                else view.messages + entry
            view.copy(messages = rows)
        }
        return scope.launch {
            val state = try {
                operation(checkNotNull(runtime.session) { "群组尚未连接" })
                if (entry.file) "已发送" else ""
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { "发送失败：${e.localizedMessage}" }
            if (runtimes[id] === runtime) editMessage(id, entry.id) {
                if (it.state == "已停止发送") it else it.copy(state = state)
            }
        }
    }

    internal fun resumeFile(group: UUID, row: UUID) {
        val runtime = runtimes[group] ?: return
        val session = runtime.session ?: return
        scope.launch {
            try {
                session.resume(row)
                if (runtimes[group] === runtime) editMessage(group, row) { it.copy(detail = "已请求补传缺失分片") }
            }
            catch (e: Exception) {
                if (runtimes[group] === runtime) editMessage(group, row) { it.copy(detail = "请求续传失败：${e.localizedMessage}。请在连接恢复后重试。") }
            }
        }
    }

    internal fun exportFile(group: UUID, row: UUID, destination: android.net.Uri) {
        val runtime = runtimes[group] ?: return
        val path = current.value[group]?.messages?.find { it.id == row }?.path ?: return
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    java.io.File(path).inputStream().use { input ->
                        val output = contentResolver.openOutputStream(destination, "wt") ?: error("无法写入所选位置")
                        output.use { input.copyTo(it) }
                    }
                }
                "已保存"
            } catch (e: Exception) { "保存失败：" + e.localizedMessage }
            if (runtimes[group] === runtime) editMessage(group, row) { it.copy(state = result) }
        }
    }

    private fun editMessage(group: UUID, id: UUID, edit: (ChatEntry) -> ChatEntry) {
        change(group) { view -> view.copy(messages = view.messages.map { if (it.id == id) edit(it) else it }) }
    }

    private fun change(id: UUID, edit: (GroupView) -> GroupView) {
        val old = current.value[id] ?: return
        current.value += id to edit(old)
    }

    private fun persist() {
        val saved = JSONArray()
        runtimes.values.forEach { saved.put(it.config.json()) }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("groups", saved.toString()).apply()
    }

    private fun detach(id: UUID) {
        val runtime = runtimes.remove(id) ?: return
        current.value[id]?.unread?.keys?.forEach { messageNotifications.clear(Conversation(id, it)) }
        current.value -= id
        runtime.uploads.values.toList().forEach { it.cancel() }
        if (reading?.first == id) reading = null
        runtime.retryJob?.cancel()
        runtime.membersJob?.cancel()
        transition(id) { runtime.session?.close() }
    }

    private fun showForeground(fromActivity: Boolean) {
        val notice = notification()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTICE, notice)
            return
        }
        val connected = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val mayReadWifi = fromActivity &&
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            getSystemService(android.location.LocationManager::class.java).isLocationEnabled
        if (mayReadWifi) {
            try {
                startForeground(NOTICE, notice, connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                return
            } catch (_: SecurityException) {
                // The activity can leave the foreground between requesting and starting the service.
            }
        }
        startForeground(NOTICE, notice, connected)
    }

    private fun notification(): Notification {
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val online = current.value.values.count { it.online }
        val unread = if (messageNotifications.preferences.value.enabled)
            current.value.values.sumOf { it.unread.values.sum() } else 0
        val summary = "已连接 $online / ${runtimes.size} 个群组" + if (unread == 0) "" else " · $unread 条未读"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mesh_status)
            .setContentTitle("LAN Mesh")
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentText(summary)
            .setContentIntent(launch).setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun updateNotification() {
        if (!foreground) return
        if (runtimes.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTICE, notification())
        }
    }

    override fun onDestroy() {
        monitor.close()
        runtimes.keys.toList().forEach(::detach)
        scope.cancel()
        sessionLifetime.complete()
        super.onDestroy()
    }

    companion object {
        internal const val CHANNEL = "mesh_connections"
        private const val NOTICE = 1
        private const val PREFS = "mesh_sessions"
        internal fun restore(context: Context) {
            val saved = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString("groups", "[]")
            if (saved != "[]") context.startForegroundService(Intent(context, MeshService::class.java))
        }
    }
}
