package org.lanmesh.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class OfficialUpdatesTest {
    @Test fun checksOnceAndDownloadsOnlyOnRequest() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("test-$name", mode)
        }
        context.getSharedPreferences("official_updates", Context.MODE_PRIVATE).edit().clear().commit()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val feeds = AtomicInteger()
        val downloads = AtomicInteger()
        val url = "https://example.invalid/update.apk"
        val own = File(app.applicationInfo.sourceDir)
        val ownInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        @Suppress("DEPRECATION") val current = ownInfo.versionCode.toLong()
        var file = own
        fun feed(code: Long, version: String, checksum: String) = JSONObject().put("version", version)
            .put("versionCode", code).put("sha256", checksum).put("size", file.length()).put("url", url)
            .put("notes", "升级说明").toString()
        fun digest() = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        var manifest = feed(current + 1, "test", "0".repeat(64))
        fun controller() = OfficialUpdates(context, scope) { target ->
            if (target == url) { downloads.incrementAndGet(); file.inputStream() }
            else { feeds.incrementAndGet(); manifest.byteInputStream() }
        }
        val updater = controller()
        suspend fun act(op: () -> Unit): UpdateView {
            withContext(Dispatchers.Main) { op() }
            return withTimeout(20_000) { updater.view.first { !it.busy } }
        }
        try {
            assertTrue(act { updater.check(true) }.prompt)
            withContext(Dispatchers.Main) { controller().check(true) }
            assertEquals(1, feeds.get())
            assertEquals(0, downloads.get())
            assertTrue(act { updater.download() }.message.contains("SHA256"))
            manifest = feed(current, ownInfo.versionName!!, digest())
            assertEquals("已是最新版本", act { updater.check(false) }.message)

            // Optional locally signed upgrade fixtures use the same package and a higher version.
            for ((name, trusted) in listOf("wrong.apk" to false, "upgrade.apk" to true)) {
                val fixture = File(app.cacheDir, name)
                if (!fixture.exists()) continue
                file = fixture
                val info = app.packageManager.getPackageArchiveInfo(file.path, 0)!!
                @Suppress("DEPRECATION")
                manifest = feed(info.versionCode.toLong(), info.versionName!!, digest())
                act { updater.check(false) }
                val view = act { updater.download() }
                if (trusted) {
                    assertNotNull(view.ready)
                    if (app.packageManager.canRequestPackageInstalls()) {
                        val device = androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                        val activity = object : ContextWrapper(app) {
                            override fun startActivity(intent: android.content.Intent) =
                                super.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        activity.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName)!!)
                        assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(
                            androidx.test.uiautomator.By.pkg(app.packageName)), 8_000))
                        withContext(Dispatchers.Main) { updater.install(activity) }
                        val cancel = device.wait(androidx.test.uiautomator.Until.findObject(
                            androidx.test.uiautomator.By.text(java.util.regex.Pattern.compile("(?i)cancel|取消"))), 8_000)
                        assertNotNull("System installer must offer cancellation", cancel)
                        cancel.click()
                        assertNotNull(updater.view.value.ready)
                    }
                } else {
                    assertNull(view.ready)
                    assertTrue(view.message, view.message.contains("签名"))
                }
            }
        } finally { scope.cancel() }
    }
}
