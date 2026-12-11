package org.lanmesh.android

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvatarInteropTest {
    fun picture(color: Int): String {
        val bitmap = Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val bytes = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG,100,bytes)
        bitmap.recycle()
        return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
    }

    @Test fun rendersSameNameAvatarsOnOppositeSidesForEveryMessageKind() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val config = GroupConfig(UUID.randomUUID(), UUID.randomUUID(), "", "群", "同名")
        val peer = UUID.randomUUID()
        val red = picture(Color.RED)
        val blue = picture(Color.BLUE)
        val members = listOf(Member(config.deviceId, "同名", true, blue), Member(peer, "同名", true, red))
        val service = MeshService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (target in listOf(null, peer)) for (suffix in listOf("", ".png", ".bin")) {
                val tag = if (target == null) "群聊" else "私聊"
                val incoming = ChatEntry(UUID.randomUUID(), target, false, "同名", "${tag}接收$suffix",
                    file = suffix.isNotEmpty(), source = peer)
                val outgoing = incoming.copy(id = UUID.randomUUID(), own = true, text = "${tag}发送$suffix", source = config.deviceId)
                scenario.onActivity { activity ->
                    val view = GroupView(config, members = members, messages = listOf(incoming, outgoing))
                    activity.setContent { MaterialTheme { ChatPane(service, view, target) } }
                }
                assertTrue(device.wait(Until.hasObject(By.text(outgoing.text)), 8000))
                assertTrue(device.hasObject(By.text(incoming.text)))
                instrumentation.waitForIdleSync()
                val screen = instrumentation.uiAutomation.takeScreenshot()
                try {
                    fun count(color: Int, right: Boolean): Int {
                        var found = 0
                        val start = if (right) screen.width / 2 else 0
                        for (y in 0 until screen.height step 8) for (x in start until start + screen.width / 2 step 8) {
                            if (screen.getPixel(x,y) == color) found++
                        }
                        return found
                    }
                    assertTrue("接收头像应在左侧：$tag$suffix", count(Color.RED,false) > 12 && count(Color.RED,true) == 0)
                    assertTrue("发送头像应在右侧：$tag$suffix", count(Color.BLUE,true) > 12 && count(Color.BLUE,false) == 0)
                } finally {screen.recycle()}
            }
        }
    }

    @Test fun signedAvatarAndRelayBoundary() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeNotNull(args.getString("portPeerA"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val group = UUID.fromString(args.getString("groupA"))
        val owner = UUID.fromString(args.getString("peerA"))
        val x = GroupConfig(group, UUID.randomUUID(), "10.0.2.2:${args.getString("portA")}", "Alpha", "同名")
        val y = x.copy(deviceId = UUID.randomUUID(), address = "10.0.2.2:${args.getString("portPeerA")}")
        val events = CopyOnWriteArrayList<JSONObject>()
        val cache = context.attachmentCache()
        val red = picture(Color.RED)
        val blue = picture(Color.BLUE)
        suspend fun until(condition: suspend () -> Boolean) = withTimeout(15000) {
            while (!condition()) delay(50)
        }
        suspend fun observer() = MeshSession.open(y,cache,File(cache,y.deviceId.toString()),PersonalAvatar(1,blue)) {
            events.add(JSONObject(it))
        }
        val sender = MeshSession.open(x,cache,File(cache,x.deviceId.toString()),PersonalAvatar(1,red)) {}
        var receiver = observer()
        try {
            sender.connectOnce(x.address)
            receiver.connectOnce(y.address)
            until {receiver.members().any {it.id == x.deviceId && it.avatar == red}}
            sender.text(owner,"mesh-test-avatar-copy")
            until {events.any {it.optJSONObject("settings")?.optString("avatar") == red}}
            assertTrue(receiver.members().any {it.id == y.deviceId && it.avatar == blue})
            sender.text(y.deviceId,"two relay private")
            until {events.any {it.optString("content") == "two relay private"}}
            val attachment = File(cache,"two-relays.png").apply {writeBytes(Base64.decode(red,Base64.DEFAULT))}
            sender.file(y.deviceId,UUID.randomUUID(),attachment,attachment.name)
            until {events.any {it.optString("type") == "received" && it.nullableString("path") != null}}
            val received = events.first {it.optString("type") == "received" && it.nullableString("path") != null}
            assertArrayEquals(Base64.decode(red, Base64.DEFAULT), File(received.getString("path")).readBytes())
            receiver.close()
            sender.avatar(PersonalAvatar(2,null))
            sender.text(owner,"mesh-test-avatar-clear")
            events.clear()
            receiver = observer()
            receiver.connectOnce(y.address)
            until { events.any { event -> event.optJSONObject("settings")?.let { it.optInt("max_relays") == 1 && it.isNull("avatar") } == true } }
            until {receiver.members().any {it.id == x.deviceId && it.avatar == null}}
            assertTrue(receiver.members().any {it.id == y.deviceId && it.avatar == blue})
            sender.text(y.deviceId,"beyond limit")
            delay(500)
            assertFalse(events.any {it.optString("content") == "beyond limit"})
        } finally { receiver.close(); sender.close() }
    }
}
