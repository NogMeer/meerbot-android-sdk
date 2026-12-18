package ru.meerbot.sdk.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal actual fun rememberAttachmentPickers(
    maxItems: Int,
    onPicked: (List<PendingAttachment>) -> Unit,
): AttachmentPickers {
    val context = LocalContext.current
    // Photo Picker: картинки и видео без разрешений (Android 13+ и системный бэкпорт).
    val pickMedia = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems),
    ) { uris -> onPicked(uris.map { readAttachmentMeta(context, it) }) }
    // Прочие файлы: system picker, тоже без разрешений на чтение хранилища.
    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> uri?.let { onPicked(listOf(readAttachmentMeta(context, it))) } }
    return remember(pickMedia, pickFile) {
        AttachmentPickers(
            pickMedia = {
                pickMedia.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                )
            },
            pickFile = { pickFile.launch("*/*") },
        )
    }
}

/** Метаданные файла из `ContentResolver` для чипа (имя, размер, mime). Быстро, на главном потоке. */
private fun readAttachmentMeta(context: Context, uri: Uri): PendingAttachment {
    val resolver = context.contentResolver
    val mime = resolver.getType(uri) ?: "application/octet-stream"
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    var size = 0L
    runCatching {
        resolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
            }
        }
    }
    val appContext = context.applicationContext
    return PendingAttachment(fileName = name, size = size, mime = mime) {
        appContext.contentResolver.openInputStream(uri)
    }
}

@Composable
internal actual fun PlatformNotice(notice: Notice?, onShown: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        Toast.makeText(context, notice.text, if (notice.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        onShown()
    }
}

@Composable
internal actual fun rememberFileOpener(): FileOpener {
    val context = LocalContext.current
    return remember(context) { FileOpener { bytes, attachment -> openWithViewer(context, bytes, attachment.fileName, attachment.mime) } }
}

/** Файл — в `cacheDir/meerbot_media`, наружу — по content://-Uri через FileProvider SDK. */
private suspend fun openWithViewer(context: Context, bytes: ByteArray, fileName: String, mime: String): OpenResult {
    val uri = try {
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "meerbot_media").apply { mkdirs() }
            val file = File(dir, safeFileName(fileName))
            file.writeBytes(bytes)
            FileProvider.getUriForFile(context, "${context.packageName}.meerbot.fileprovider", file)
        }
    } catch (e: Throwable) {
        return OpenResult.DownloadFailed
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        OpenResult.Ok
    } catch (e: Throwable) {
        OpenResult.NoViewer
    }
}

/** Декодирование с прореживанием: превью в ленте не должно тянуть в память полноразмерный кадр. */
internal actual fun decodeImagePreview(bytes: ByteArray, maxPx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / sample > maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}

/** Системная настройка «убрать анимации» (Специальные возможности → Удалить анимацию). */
@Composable
internal actual fun animationsDisabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
}

internal actual val sendOnShiftEnter: Boolean = false

@Composable
internal actual fun rememberTimeFormat(): java.text.DateFormat {
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    return remember(context, configuration) { android.text.format.DateFormat.getTimeFormat(context) }
}
