package org.lanmesh.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

internal data class Conversation(val group: UUID, val peer: UUID?) {
    val tag get() = "$group/${peer ?: "group"}"
}

internal data class MessagePreferences(val enabled: Boolean = true, val hideContent: Boolean = false)

internal data class MessagePreview(
    val title: String, val body: String, val avatar: String?, val count: Int
)

internal fun GroupView.messagePreview(peer: UUID?, hideContent: Boolean): MessagePreview? {
    val count = unread[peer] ?: return null
    val latest = messages.lastOrNull { !it.own && it.peer == peer } ?: return null
    val group = peer == null
    val member = members.find { it.id == peer }
    val title = if (group) config.name else latest.sender.ifBlank { conversationName(peer) }
    val body = if (hideContent) "$count 条未读消息" else {
        val summary = if (latest.file) "[文件] " + latest.text.substringAfterLast('/').substringAfterLast('\\')
            else latest.text
        val sender = if (group) latest.sender.take(40) + "：" else ""
        sender + summary.take(160).replace(Regex("\\s+"), " ").trim()
    }
    return MessagePreview(title.take(80), body, if (group) groupAvatar else member?.avatar, count)
}

// Owned by MeshService. All mutations, including the delayed burst flush, run on Main.
internal class MessageNotifications(
    private val context: Context,
    private val scope: CoroutineScope,
    private val groups: StateFlow<Map<UUID, GroupView>>,
    private val updateSummary: () -> Unit
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val prefs = context.getSharedPreferences("message_notifications", Context.MODE_PRIVATE)
    private val settings = MutableStateFlow(MessagePreferences(
        prefs.getBoolean("enabled", true), prefs.getBoolean("hideContent", false)))
    val preferences = settings.asStateFlow()
    private val links = mutableMapOf<Conversation, Uri>()
    private val pending = mutableSetOf<Conversation>()
    private var scheduled = false

    init {
        // Allow a visual banner on unlocked devices without sound or vibration.
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "新消息", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        })
        // Chat history only lives for the service lifetime. Discard stale links after process death.
        manager.activeNotifications.filter { it.notification.channelId == CHANNEL }.forEach {
            manager.cancel(it.tag, it.id)
        }
    }

    fun configure(next: MessagePreferences) {
        val old = settings.value
        if (old == next) return
        prefs.edit().putBoolean("enabled", next.enabled).putBoolean("hideContent", next.hideContent).apply()
        settings.value = next
        if (!next.enabled) {
            pending.clear()
            links.keys.toList().forEach(::clear)
        } else if (old.hideContent != next.hideContent) {
            // Refresh only visible notifications. Swiped-away ones stay dismissed.
            val visible = manager.activeNotifications.filter { it.notification.channelId == CHANNEL }.map { it.tag }.toSet()
            for (chat in links.keys.toList()) if (chat.tag in visible) post(chat)
        }
        updateSummary()
    }

    fun incoming(chat: Conversation) {
        if (!settings.value.enabled) return
        pending.add(chat)
        if (scheduled) return
        scheduled = true
        scope.launch {
            delay(250)
            scheduled = false
            if (pending.isEmpty()) return@launch
            pending.forEach(::post)
            pending.clear()
            updateSummary()
        }
    }

    fun clear(chat: Conversation) {
        pending.remove(chat)
        if (links.remove(chat) != null) manager.cancel(chat.tag, NOTICE)
    }

    // Only accept an opaque link issued by this running service, never a caller-supplied peer ID.
    fun resolve(uri: Uri?): Conversation? = if (uri == null) null else links.entries.find { it.value == uri }?.key

    private fun post(chat: Conversation) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val group = groups.value[chat.group] ?: return
        val preview = group.messagePreview(chat.peer, settings.value.hideContent) ?: return
        val link = links.getOrPut(chat) { Uri.fromParts("lanmesh", UUID.randomUUID().toString(), null) }
        val intent = Intent(context, MainActivity::class.java).setData(link)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val launch = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_mesh_status)
            // Keep Android's automatic app summary from intercepting a chat tap
            // and opening the launcher instead of this conversation.
            .setGroup("message:${chat.tag}")
            .setLargeIcon(notificationAvatar(preview.title, preview.avatar))
            .setContentTitle(preview.title)
            .setContentText(preview.body)
            .setStyle(Notification.BigTextStyle().bigText(preview.body))
            .setSubText(listOfNotNull(if (chat.peer != null) group.config.name.take(60) else null,
                if (preview.count > 1 && !settings.value.hideContent) "${preview.count} 条未读" else null)
                .joinToString(" · ").ifEmpty { null })
            .setNumber(preview.count)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(launch)
            .build()
        try { manager.notify(chat.tag, NOTICE, notification) }
        catch (_: SecurityException) { /* The user may have just revoked permission. */ }
    }

    companion object {
        const val CHANNEL = "mesh_messages"
        private const val NOTICE = 2
    }
}
