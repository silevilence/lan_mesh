package org.lanmesh.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.time.LocalDate
import javax.net.ssl.HttpsURLConnection

private const val FEED = "https://github.com/silevilence/lan_mesh/releases/latest/download/android-latest.json"

internal data class AndroidRelease(val version: String, val code: Long, val notes: String, val url: String,
    val size: Long, val sha256: String) {
    companion object {
        fun parse(raw: String): AndroidRelease = JSONObject(raw).run {
            AndroidRelease(getString("version"), getLong("versionCode"), getString("notes"), getString("url"),
                getLong("size"), getString("sha256")).also {
                require(it.size > 0 && it.sha256.matches(Regex("[0-9a-f]{64}")) &&
                    URL(it.url).protocol == "https") { "更新清单格式错误" }
            }
        }
    }
}

internal data class UpdateView(val message: String = "", val busy: Boolean = false,
    val release: AndroidRelease? = null, val ready: File? = null, val prompt: Boolean = false, val downloading: Boolean = false)

@Suppress("DEPRECATION")
private val PackageInfo.code get() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
private fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
    .orEmpty().toSet()

@Suppress("DEPRECATION")
internal fun verifyUpdate(context: Context, file: File, release: AndroidRelease) {
    require(file.length() == release.size) { "安装包大小不符" }
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    require(digest.digest().joinToString("") { "%02x".format(it) } == release.sha256) { "安装包 SHA256 不符" }
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val manager = context.packageManager
    val installed = manager.getPackageInfo(context.packageName, flags)
    val apk = requireNotNull(manager.getPackageArchiveInfo(file.absolutePath, flags)) { "无法读取安装包" }
    validateUpdateIdentity(apk.packageName, apk.code, apk.versionName, installed.packageName, installed.code,
        release, apk.signers().isNotEmpty() && apk.signers() == installed.signers())
}

internal fun validateUpdateIdentity(packageName: String, code: Long, version: String?, installedName: String,
    installedCode: Long, release: AndroidRelease, matchingSigners: Boolean) {
    require(packageName == installedName) { "安装包应用名称不符" }
    require(code == release.code && version == release.version && code > installedCode) { "安装包版本不符" }
    require(matchingSigners) { "安装包签名不符" }
}

internal class OfficialUpdates(private val context: Context, private val scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("official_updates", Context.MODE_PRIVATE)
    @Suppress("DEPRECATION")
    private val installed = context.packageManager.getPackageInfo(context.packageName, 0)
    val version: String get() = installed.versionName.orEmpty()
    private val state = MutableStateFlow(UpdateView(release = prefs.getString("release", null)?.let {
        runCatching { AndroidRelease.parse(it) }.getOrNull()?.takeIf { r -> r.code > installed.code }
    }))
    val view = state.asStateFlow()
    private var transfer: Job? = null

    fun check(automatic: Boolean) {
        val today = LocalDate.now().toString()
        if (state.value.busy || (automatic && prefs.getString("checked", null) == today)) return
        prefs.edit().putString("checked", today).apply()
        state.value = state.value.copy(message = "正在检查版本…", busy = true, prompt = false)
        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) { fetch(FEED) { it.bufferedReader().readText() } }
                val release = AndroidRelease.parse(raw).takeIf { it.code > installed.code }
                prefs.edit().putString("release", raw.takeIf { release != null }).apply()
                state.value = UpdateView(if (release == null) "已是最新版本" else "发现新版本", release = release,
                    prompt = automatic && release != null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.value = state.value.copy(busy = false, message = "检查失败：${e.localizedMessage}") }
        }
    }

    fun dismissPrompt() { state.value = state.value.copy(prompt = false) }

    fun download() {
        val release = state.value.release ?: return
        if (state.value.busy) return
        state.value = UpdateView("正在下载并校验安装包…", busy = true, release = release, downloading = true)
        transfer = scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "official-updates").apply { mkdirs() }
                    val apk = File(dir, "${release.sha256}.apk")
                    if (apk.isFile && runCatching { verifyUpdate(context, apk, release) }.isSuccess) return@withContext apk
                    val part = File.createTempFile("download-", ".apk", dir)
                    try {
                        fetch(release.url) { input ->
                            part.outputStream().use { out ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= release.size) { "安装包超过清单大小" }
                                    out.write(buffer, 0, count)
                                }
                            }
                        }
                        verifyUpdate(context, part, release)
                        ensureActive()
                        check(part.renameTo(apk)) { "无法保存安装包" }
                        apk
                    } finally { part.delete() }
                }
                state.value = UpdateView("校验通过，可以安装", release = release, ready = file)
            } catch (e: CancellationException) {
                state.value = UpdateView("已取消下载", release = release)
                throw e
            } catch (e: Exception) { state.value = UpdateView("下载失败：${e.localizedMessage}", release = release) }
            finally { transfer = null }
        }
    }

    fun cancelDownload() { transfer?.cancel() }

    fun install(activity: Context) {
        val file = state.value.ready ?: return
        try {
            if (!file.isFile) {
                state.value = state.value.copy(ready = null, message = "安装包缓存已清理，请重新下载")
                return
            }
            if (!activity.packageManager.canRequestPackageInstalls()) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                state.value = state.value.copy(message = "允许此来源安装后，返回并点「安装更新」")
                return
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { state.value = state.value.copy(message = "无法打开系统安装程序：${e.localizedMessage}") }
    }

    private fun <T> fetch(url: String, read: (java.io.InputStream) -> T): T {
        val connection = URL(url).openConnection() as HttpsURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        return try { connection.inputStream.use(read) } finally { connection.disconnect() }
    }
}
