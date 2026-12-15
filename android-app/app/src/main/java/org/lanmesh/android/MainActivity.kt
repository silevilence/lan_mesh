package org.lanmesh.android

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private var service by mutableStateOf<MeshService?>(null)
    private var batteryRestricted by mutableStateOf(false)
    private var notificationsEnabled by mutableStateOf(true)
    private var messageChannelEnabled by mutableStateOf(true)
    private var messageLink by mutableStateOf<Uri?>(null)
    private var explainNotification by mutableStateOf(false)
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshNotifications()
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as MeshService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        messageLink = intent.data
        bindService(Intent(this, MeshService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent {
            val connected = service
            if (connected == null) Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                CircularProgressIndicator()
            } else key(messageLink?.toString()) {
                val target = remember(connected) { connected.messageNotifications.resolve(messageLink) }
                MeshApp(connected, batteryRestricted, ::openBatterySettings, notificationsEnabled,
                    { openNotificationSettings(MeshService.CHANNEL) }, ::requestNotifications,
                    target, messageChannelEnabled, { openNotificationSettings(MessageNotifications.CHANNEL) })
            }
            if (explainNotification) AlertDialog(onDismissRequest = { explainNotification = false },
                title = { Text("允许显示通知？") },
                text = { Text("通知栏会显示群组连接状态和静默的新消息提醒。可在设置中关闭消息提醒或隐藏消息内容。拒绝后仍能收发消息。") },
                confirmButton = { TextButton(onClick = {
                    explainNotification = false
                    if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text("继续") } },
                dismissButton = { TextButton(onClick = { explainNotification = false }) { Text("暂不开启") } })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.data == null) return
        if (service != null && service?.messageNotifications?.resolve(intent.data) == null) return
        setIntent(intent)
        messageLink = intent.data
    }

    override fun onStart() {
        super.onStart()
        MeshService.restore(this)
    }

    override fun onDestroy() {
        unbindService(connection)
        service = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        service?.refreshNetwork()
        batteryRestricted = !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        refreshNotifications()
    }

    private fun requestNotifications() {
        val prefs = getSharedPreferences("connection_ui", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("explained", false)) {
            prefs.edit().putBoolean("explained", true).apply()
            explainNotification = true
        }
    }

    private fun refreshNotifications() {
        val manager = getSystemService(NotificationManager::class.java)
        notificationsEnabled = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(MeshService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        messageChannelEnabled = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(MessageNotifications.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun openNotificationSettings(channel: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val intent = if (manager.areNotificationsEnabled() && manager.getNotificationChannel(channel) != null)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun openBatterySettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        try { startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", packageName, null)))
        }
    }
}

@Composable
internal fun MessageSettings(notices: MessageNotifications, channelEnabled: Boolean, openSettings: () -> Unit) {
    val preferences by notices.preferences.collectAsStateWithLifecycle()
    Text("消息通知", style = MaterialTheme.typography.titleMedium)
    NotificationSwitch("新消息提醒", preferences.enabled) { notices.configure(preferences.copy(enabled = it)) }
    if (preferences.enabled) {
        NotificationSwitch("隐藏消息内容", preferences.hideContent) { notices.configure(preferences.copy(hideContent = it)) }
        if (!channelEnabled) {
            Text("系统已关闭新消息通知。", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = openSettings) { Text("打开系统通知设置") }
        } else Text(if (preferences.hideContent) "仅显示会话名称、头像和未读数。" else "静默显示最新消息摘要，不在锁屏上显示。",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NotificationSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
internal fun ConnectionSettings(batteryRestricted: Boolean, open: () -> Unit, notifications: Boolean, openNotifications: () -> Unit) {
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text("后台连接设置") }
    if (show) AlertDialog(onDismissRequest = { show = false }, title = { Text("后台连接设置") },
        text = { Column {
            Text("连接通知${if (notifications) "已开启" else "已关闭"}，用于显示已连接的群组数。")
            TextButton(onClick = openNotifications) { Text("系统通知设置") }
            Text(if (batteryRestricted) "锁屏后经常掉线？可在系统电池优化列表中找到 LAN Mesh，允许它在后台运行。" else "系统已允许 LAN Mesh 忽略电池优化。")
            TextButton(onClick = open) { Text("系统电池设置") }
        } },
        confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } })
}
