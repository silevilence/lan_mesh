package org.lanmesh.android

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
        fun picture(color: Int): String {
            val bitmap = Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG,100,bytes)
            bitmap.recycle()
            return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
        }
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
            assertArrayEquals(attachment.readBytes(), File(received.getString("path")).readBytes())
            receiver.close()
            sender.avatar(PersonalAvatar(2,null))
            sender.text(owner,"mesh-test-avatar-clear")
            events.clear()
            receiver = observer()
            receiver.connectOnce(y.address)
            until {events.any {it.optJSONObject("settings")?.optInt("max_relays") == 1}}
            until {receiver.members().any {it.id == x.deviceId && it.avatar == null}}
            assertTrue(receiver.members().any {it.id == y.deviceId && it.avatar == blue})
            sender.text(y.deviceId,"beyond limit")
            delay(500)
            assertFalse(events.any {it.optString("content") == "beyond limit"})
        } finally { receiver.close(); sender.close() }
    }
}
