package org.lanmesh.android

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun UpdateSettings(updates: OfficialUpdates) {
    val view by updates.view.collectAsStateWithLifecycle()
    val activity = LocalContext.current
    Text("应用更新", style = MaterialTheme.typography.titleMedium)
    Text("当前版本 ${updates.version}")
    if (view.message.isNotEmpty()) Text(view.message)
    view.release?.let { Text("版本 ${it.version}\n${it.notes}") }
    Row {
        TextButton(enabled = !view.busy, onClick = { updates.check(false) }) { Text("检查更新") }
        when {
            view.downloading ->
                TextButton(onClick = updates::cancelDownload) { Text("取消下载") }
            !view.busy && view.ready != null -> Button(onClick = { updates.install(activity) }) { Text("安装更新") }
            !view.busy && view.release != null -> Button(onClick = updates::download) { Text("下载更新") }
        }
    }
}

@Composable
internal fun StartupUpdate(updates: OfficialUpdates, open: () -> Unit) {
    val view by updates.view.collectAsStateWithLifecycle()
    val release = view.release
    LaunchedEffect(updates) { updates.check(true) }
    if (view.prompt && release != null) AlertDialog(onDismissRequest = updates::dismissPrompt,
        title = { Text("发现新版本 ${release.version}") },
        text = { Text(release.notes, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { updates.dismissPrompt(); open() }) { Text("查看更新") } },
        dismissButton = { TextButton(onClick = updates::dismissPrompt) { Text("稍后") } })
}
