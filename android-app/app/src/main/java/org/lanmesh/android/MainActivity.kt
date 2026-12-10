package org.lanmesh.android

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var service by mutableStateOf<MeshService?>(null)
    private var batteryRestricted by mutableStateOf(false)
    private var notificationsEnabled by mutableStateOf(true)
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
        bindService(Intent(this, MeshService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent {
            val connected = service
            if (connected == null) Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                CircularProgressIndicator()
            } else MeshApp(connected, batteryRestricted, ::openBatterySettings, notificationsEnabled, ::openNotificationSettings,
                ::requestConnectionNotification)
            if (explainNotification) AlertDialog(onDismissRequest = { explainNotification = false },
                title = { Text("显示群组连接通知？") },
                text = { Text("通知会显示已连接的群组数。关闭通知也可以收发消息，稍后可在后台连接设置中开启。") },
                confirmButton = { TextButton(onClick = {
                    explainNotification = false
                    if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text("继续") } },
                dismissButton = { TextButton(onClick = { explainNotification = false }) { Text("暂不开启") } })
        }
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

    internal fun requestConnectionNotification() {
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
    }

    private fun openNotificationSettings() {
        val manager = getSystemService(NotificationManager::class.java)
        val intent = if (manager.areNotificationsEnabled() && manager.getNotificationChannel(MeshService.CHANNEL) != null)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, MeshService.CHANNEL)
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
