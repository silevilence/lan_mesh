package org.lanmesh.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun NetworkRecognition(service: MeshService) {
    val context = LocalContext.current
    fun allowed() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = allowed()
        service.refreshNetwork()
    }
    if (!granted) {
        Text("Android 需要位置权限才能读取 Wi-Fi 名称，用于记住各群的网络。也可以随时手动连接。")
        TextButton(onClick = { permission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION)) }) { Text("允许识别 Wi-Fi") }
    }
}
