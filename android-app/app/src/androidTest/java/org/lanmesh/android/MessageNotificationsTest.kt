package org.lanmesh.android

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Exercises actual Android notifications with two Leaf sessions and the Windows test relay. */
@RunWith(AndroidJUnit4::class)
class MessageNotificationsTest {
    @Test fun silentUnreadAndNavigation() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("isolatedEmulator") == "yes" && Build.HARDWARE in setOf("goldfish", "ranchu"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val manager = context.getSystemService(NotificationManager::class.java)
        val group = UUID.fromString(args.getString("groupA"))
        val owner = UUID.fromString(args.getString("peerA"))
        val peer = UUID.randomUUID()
        val address = "10.0.2.2:${args.getString("portA")}"
        val serviceReady = CompletableFuture<MeshService>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceReady.complete((binder as MeshService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        if (Build.VERSION.SDK_INT >= 33)
            device.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("cmd statusbar collapse")
        device.pressHome()
        context.getSharedPreferences("official_updates", Context.MODE_PRIVATE)
            .edit().putString("checked", LocalDate.now().toString()).apply()
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        context.bindService(Intent(context, MeshService::class.java), binding, Context.BIND_AUTO_CREATE)
        val service = serviceReady.get(15, TimeUnit.SECONDS)
        val notices = service.messageNotifications
        val old = notices.preferences.value
        val red = AvatarInteropTest().picture(Color.RED)
        val blue = AvatarInteropTest().picture(Color.BLUE)
        val cache = context.attachmentCache()
        val remote = MeshSession.open(GroupConfig(group, peer, address, "Alpha", "Reporter"),
            cache, File(cache, peer.toString()), PersonalAvatar(1, red)) {}
        fun view() = service.groups.value.getValue(group)
        fun messages() = manager.activeNotifications.filter { it.notification.channelId == MessageNotifications.CHANNEL }
        fun notice(id: UUID?) = messages().firstOrNull { it.tag == Conversation(group, id).tag }?.notification
        fun Notification.body() = extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        fun Notification.color() = (getLargeIcon().loadDrawable(context) as BitmapDrawable).bitmap.getPixel(8, 8)
        fun openNotice(body: String) {
            device.waitForIdle()
            assertTrue(device.openNotification())
            device.waitForIdle()
            checkNotNull(device.wait(Until.findObject(By.text(body)), 12000)) { "Missing notification $body" }.click()
        }
        fun tap(label: String) {
            checkNotNull(device.wait(Until.findObject(By.text(label)), 8000)) { "Missing control $label" }.click()
        }
        suspend fun until(label: String, check: () -> Boolean) {
            withTimeoutOrNull(15_000) { while (!check()) delay(80); true }
                ?: error("Timed out: $label, unread=${view().unread}, notices=${messages().map { it.notification.body() }}")
        }
        suspend fun set(settings: MessagePreferences) = withContext(Dispatchers.Main) { notices.configure(settings) }
        try {
            set(MessagePreferences())
            withContext(Dispatchers.Main) { service.join(FoundRelay(group, "Alpha", address)) }
            until("connection") { view().online }
            val me = view().config.deviceId
            remote.connectOnce(address)
            until("initial avatar") { view().members.any { it.id == peer && it.avatar == red } }
            remote.text(owner, "mesh-test-avatar-copy")
            until("group avatar") { view().groupAvatar == red }
            remote.avatar(PersonalAvatar(2, blue))
            until("sender avatar") { view().members.any { it.id == peer && it.avatar == blue } }
            assertTrue(device.wait(Until.hasObject(By.text("我的群组")), 15000))
            device.pressHome()
            device.waitForIdle()
            remote.text(null, "first")
            remote.text(null, "second")
            remote.text(me, "private")
            until("two conversations") { messages().size == 2 && notice(null)?.number == 2 }
            val broadcast = requireNotNull(notice(null))
            val direct = requireNotNull(notice(peer))
            assertEquals("Alpha", broadcast.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("Reporter：second", broadcast.body())
            assertEquals("private", direct.body())
            assertEquals(Color.RED, broadcast.color())
            assertEquals(Color.BLUE, direct.color())
            assertNotEquals(broadcast.contentIntent, direct.contentIntent)
            assertNotEquals(broadcast.group, direct.group)
            assertEquals(Notification.VISIBILITY_SECRET, broadcast.visibility)
            val channel = manager.getNotificationChannel(MessageNotifications.CHANNEL)
            assertNull(channel.sound)
            assertFalse(channel.shouldVibrate())
            openNotice("private")
            until("direct read only") { peer !in view().unread && notice(peer) == null }
            assertTrue(device.wait(Until.hasObject(By.text("私聊消息")), 8000))
            assertEquals(2, view().unread[null])
            assertNotNull(notice(null))
            remote.text(me, "reading")
            until("visible chat") { view().messages.any { it.text == "reading" } }
            assertFalse(view().unread.containsKey(peer))
            device.pressHome()
            device.waitForIdle()
            remote.text(me, "still unread")
            until("background") { notice(peer)?.body() == "still unread" }
            set(MessagePreferences(hideContent = true))
            until("redacted") { notice(null)?.body() == "2 条未读消息" && notice(peer)?.body() == "1 条未读消息" }
            openNotice("2 条未读消息")
            assertTrue(device.wait(Until.hasObject(By.text("群消息")), 8000))
            until("group read only") { null !in view().unread && notice(null) == null }
            assertEquals(1, view().unread[peer])
            assertNotNull(notice(peer))
            tap("返回")
            tap("设置")
            tap("新消息提醒")
            until("switch off") { !notices.preferences.value.enabled }
            remote.text(me, "muted")
            until("muted chat still increments") { view().unread[peer] == 2 }
            delay(500)
            assertTrue(messages().isEmpty())
            assertTrue(manager.activeNotifications.any { it.notification.channelId == MeshService.CHANNEL })
            tap("新消息提醒")
            tap("隐藏消息内容")
            until("switch on with preview") { notices.preferences.value == MessagePreferences() }
            val file = File(cache, "details.txt").apply { writeBytes(ByteArray(180000)) }
            remote.file(me, UUID.randomUUID(), file, file.name)
            until("one multi-chunk file") { notice(peer)?.body() == "[文件] details.txt" &&
                view().messages.any { it.file && it.path != null } }
            assertEquals(3, view().unread[peer])
            withContext(Dispatchers.Main) { service.leave(group) }
            until("leave") { messages().isEmpty() }
        } finally {
            remote.close()
            withContext(Dispatchers.Main) {
                if (group in service.groups.value) service.leave(group)
                notices.configure(old)
            }
            context.unbindService(binding)
        }
    }
}
