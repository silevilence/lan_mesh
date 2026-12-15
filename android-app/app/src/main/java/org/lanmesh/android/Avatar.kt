package org.lanmesh.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class PersonalAvatar(val revision: Long, val image: String?) {
    fun json() = JSONObject().put("revision", revision).put("image", image ?: JSONObject.NULL)
}

internal fun avatarBitmap(image: String?): Bitmap? = image?.let {
    runCatching {
        val bytes = Base64.decode(it, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

internal fun avatarInitial(name: String): String =
    if (name.isBlank()) "#" else String(Character.toChars(name.codePointAt(0))).uppercase()

internal fun notificationAvatar(name: String, image: String?): Bitmap {
    avatarBitmap(image)?.let { return it }
    val icon = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 48f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        color = 0xFF003B34.toInt()
    }
    val canvas = Canvas(icon)
    canvas.drawColor(0xFF9DF2E0.toInt())
    canvas.drawText(avatarInitial(name), 48f, 48f - (paint.ascent() + paint.descent()) / 2, paint)
    return icon
}

internal suspend fun Context.avatarThumbnail(uri: Uri): String = withContext(Dispatchers.IO) {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0) { "无法读取图片" }
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024) options.inSampleSize *= 2
    val source = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: error("无法读取图片")
    val out = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
    try {
        val side = minOf(source.width, source.height)
        val x = (source.width - side) / 2
        val y = (source.height - side) / 2
        Canvas(out).drawBitmap(source, Rect(x, y, x + side, y + side), Rect(0, 0, 96, 96), Paint(Paint.FILTER_BITMAP_FLAG))
        val bytes = ByteArrayOutputStream()
        check(out.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    } finally { source.recycle(); out.recycle() }
}

@Composable
internal fun AvatarSettings(name: String, current: String?, save: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember(current) { mutableStateOf(current) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            loading = true
            try { draft = context.avatarThumbnail(uri); error = null }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.localizedMessage }
            finally { loading = false }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Initial(name, draft)
        TextButton(enabled = !loading, onClick = { picker.launch(arrayOf("image/*")) }) { Text("选择头像") }
        TextButton(enabled = !loading && draft != null, onClick = { draft = null }) { Text("清空") }
        TextButton(enabled = !loading && draft != current, onClick = { save(draft) }) { Text("保存头像") }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
