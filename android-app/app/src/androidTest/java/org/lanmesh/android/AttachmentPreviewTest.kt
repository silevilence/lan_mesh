package org.lanmesh.android

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.VideoView
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AttachmentPreviewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private fun find(text: String) = checkNotNull(device.wait(Until.findObject(By.text(text)), 8000)) { text }
    private fun player(view: View): VideoView? = when (view) {
        is VideoView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { player(view.getChildAt(it)) }
        else -> null
    }

    @Test fun opensCachedFilesFromChatAndPlaysVideoInsideActivity() {
        val dir = File(instrumentation.targetContext.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val text = File(dir, "会议.txt").apply { writeText("<b>只显示文字</b>") }
            val image = File(dir, "截图.PNG").apply {
                outputStream().use { Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            val video = File(dir, "录像.mp4").apply {
                instrumentation.context.assets.open("preview.mp4").use { input -> outputStream().use { input.copyTo(it) } }
            }
            val config = GroupConfig(UUID.randomUUID(), UUID.randomUUID(), "", "测试群", "我")
            val service = MeshService()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun show(file: File) = scenario.onActivity { activity ->
                    val row = ChatEntry(UUID.randomUUID(), null, false, "成员", file.name,
                        file = true, path = file.absolutePath, state = "已接收")
                    activity.setContent { MaterialTheme { ChatPane(service, GroupView(config, messages = listOf(row)), null) } }
                }
                show(text)
                find("查看文本").click()
                find("<b>只显示文字</b>")
                device.pressBack()
                find("查看文本")
                show(image)
                find("查看图片").click()
                assertTrue(device.wait(Until.hasObject(By.desc(image.name)), 8000))
                find("返回聊天").click()
                show(video)
                find("播放视频").click()
                var played = false
                val deadline = SystemClock.elapsedRealtime() + 8000
                while (!played && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { activity ->
                        played = (player(activity.window.decorView)?.currentPosition ?: 0) > 0
                    }
                    if (!played) SystemClock.sleep(100)
                }
                assertTrue("VideoView decoded and played the cached clip", played)
                find("返回聊天").click()
                find("播放视频")
            }
        } finally { dir.deleteRecursively() }
    }
}
