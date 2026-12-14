package ru.meerbot.sdk.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import ru.meerbot.sdk.resources.*
import ru.meerbot.sdk.state.Attachment
import ru.meerbot.sdk.state.ChatController
import ru.meerbot.sdk.state.ChatMessage
import java.util.Locale

/**
 * Отрисовка вложений в пузыре сообщения. Картинки — превью в ленте, остальное — плашка
 * (иконка/расширение + имя + размер) со скачиванием по тапу.
 */
@Composable
fun MessageAttachments(
    controller: ChatController,
    message: ChatMessage,
    onSurface: Color,
    accent: Color,
    modifier: Modifier = Modifier,
    fileContent: (@Composable (Attachment, () -> Unit) -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        message.attachments.forEach { attachment ->
            if (attachment.isImage) {
                AttachmentImage(controller, message.serverId, attachment)
            } else {
                AttachmentFileTile(controller, message.serverId, attachment, onSurface, accent, fileContent)
            }
        }
    }
}

/** Три состояния загрузки картинки: пока грузим — спиннер, ошибка — заглушка, готово — bitmap. */
private sealed interface ImageLoad {
    object Loading : ImageLoad
    object Failed : ImageLoad
    class Ready(val bitmap: ImageBitmap, val bytes: ByteArray) : ImageLoad
}

/**
 * Превью картинки в ленте — ЦЕЛИКОМ, в своих пропорциях. Пропорции берутся у самой картинки,
 * как только она загружена: `width`/`height` вложения есть не всегда, и прежняя заглушка 4:3
 * с `ContentScale.Crop` резала фото сверху и снизу. По нажатию — полноэкранный просмотр.
 */
@Composable
private fun AttachmentImage(
    controller: ChatController,
    messageServerId: Long?,
    attachment: Attachment,
) {
    val imageDescription = stringResource(Res.string.meerbot_attachment_image)
    val open = linkHandler(controller)
    var viewerOpen by remember { mutableStateOf(false) }
    // Ключ включает serverId: локальная строка получает его после подтверждения, и тогда картинку
    // можно догрузить из сети, даже если байты из кэша уже вытеснены.
    val load by produceState<ImageLoad>(ImageLoad.Loading, attachment.mediaId, messageServerId) {
        value = try {
            val bytes = controller.mediaBytes(messageServerId, attachment)
            val bitmap = withContext(Dispatchers.Default) { decodeImagePreview(bytes, MAX_IMAGE_PX) }
            if (bitmap != null) ImageLoad.Ready(bitmap, bytes) else ImageLoad.Failed
        } catch (e: Throwable) {
            // 401/пропавшее медиа/битые байты — заглушка, а не краш. Байты в лог не пишем.
            ImageLoad.Failed
        }
    }

    val ready = load as? ImageLoad.Ready
    val aspect = ready?.bitmap?.let { it.width.toFloat() / it.height.toFloat() }
        ?: attachment.width?.takeIf { it > 0 }?.let { w ->
            attachment.height?.takeIf { it > 0 }?.let { h -> w.toFloat() / h.toFloat() }
        }
        ?: DEFAULT_IMAGE_ASPECT

    Box(
        modifier = Modifier
            .widthIn(max = 240.dp)
            .fillMaxWidth()
            // Очень вытянутые картинки (скриншот длинной страницы) не должны занимать всю ленту.
            .aspectRatio(aspect.coerceIn(MIN_PREVIEW_ASPECT, MAX_PREVIEW_ASPECT))
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (ready != null) Modifier.clickable {
                if (attachment.link != null) open(messageServerId, attachment.mediaId, attachment.link, true)
                else viewerOpen = true
            } else Modifier)
            .semantics { contentDescription = imageDescription },
        contentAlignment = Alignment.Center,
    ) {
        when (val state = load) {
            is ImageLoad.Ready -> ChatImage(
                bytes = state.bytes,
                bitmap = state.bitmap,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
            ImageLoad.Loading -> CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ImageLoad.Failed -> Icon(
                imageVector = remember { brokenImageIcon() },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp),
            )
        }
    }

    if (viewerOpen && ready != null) {
        ImageViewer(bytes = ready.bytes, attachment = attachment, onClose = { viewerOpen = false })
    }
}

/**
 * Полноэкранный просмотр картинки: целиком, в высоком разрешении, закрытие — тап по фону или
 * крестик. «Открыть в приложении» отдаёт файл системному просмотрщику (масштаб, сохранение).
 */
@Composable
private fun ImageViewer(bytes: ByteArray, attachment: Attachment, onClose: () -> Unit) {
    val opener = rememberFileOpener()
    val notify = LocalNotify.current
    val scope = rememberCoroutineScope()
    val noViewer = stringResource(Res.string.meerbot_attachment_no_viewer)
    val full by produceState<ImageBitmap?>(null, bytes) {
        value = withContext(Dispatchers.Default) { decodeImagePreview(bytes, MAX_VIEWER_PX) }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = full
            if (bitmap != null) {
                ChatImage(
                    bytes = bytes,
                    bitmap = bitmap,
                    contentDescription = stringResource(Res.string.meerbot_attachment_image),
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                )
            } else {
                CircularProgressIndicator(color = Color.White)
            }
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    scope.launch {
                        if (opener.open(bytes, attachment) == OpenResult.NoViewer) {
                            notify(Notice(noViewer, long = true))
                        }
                    }
                }) {
                    Text(stringResource(Res.string.meerbot_attachment_open_external), color = Color.White)
                }
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(Res.string.meerbot_attachment_viewer_close),
                        tint = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentFileTile(
    controller: ChatController,
    messageServerId: Long?,
    attachment: Attachment,
    onSurface: Color,
    accent: Color,
    fileContent: (@Composable (Attachment, () -> Unit) -> Unit)?,
) {
    val opener = rememberFileOpener()
    val notify = LocalNotify.current
    val scope = rememberCoroutineScope()
    val downloadFailed = stringResource(Res.string.meerbot_attachment_download_failed)
    val noViewer = stringResource(Res.string.meerbot_attachment_no_viewer)
    val open: () -> Unit = {
        scope.launch {
            when (openAttachment(opener, controller, messageServerId, attachment)) {
                OpenResult.DownloadFailed -> notify(Notice(downloadFailed, long = false))
                OpenResult.NoViewer -> notify(Notice(noViewer, long = true))
                else -> Unit
            }
        }
    }
    if (fileContent != null && attachment.kind == Attachment.KIND_DOCUMENT) {
        fileContent(attachment, open)
        return
    }
    val tileDescription = stringResource(Res.string.meerbot_attachment_file, attachment.fileName)

    Row(
        modifier = Modifier
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = open)
            .padding(10.dp)
            .semantics { contentDescription = tileDescription },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Иконка вида: у видео — «play», у остального — квадрат с расширением файла.
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(accent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            if (attachment.kind == Attachment.KIND_VIDEO) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, tint = accent, modifier = Modifier.size(24.dp))
            } else {
                Text(
                    text = fileExtension(attachment),
                    color = accent,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                attachment.fileName,
                color = onSurface,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                humanSize(attachment.size),
                color = onSurface.copy(alpha = 0.7f),
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = remember { downloadIcon() },
            contentDescription = null,
            tint = onSurface.copy(alpha = 0.7f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Скачать байты (если ещё не локальные) и открыть системным просмотрщиком платформы. */
private suspend fun openAttachment(
    opener: FileOpener,
    controller: ChatController,
    messageServerId: Long?,
    attachment: Attachment,
): OpenResult {
    val bytes = try {
        controller.mediaBytes(messageServerId, attachment)
    } catch (e: Throwable) {
        return OpenResult.DownloadFailed
    }
    return opener.open(bytes, attachment)
}

// ─── Утилиты ────────────────────────────────────────────────────────────────────────────────

private const val MAX_IMAGE_PX = 1280
private const val MAX_VIEWER_PX = 2560
private const val MIN_PREVIEW_ASPECT = 0.5f
private const val MAX_PREVIEW_ASPECT = 3f
private const val DEFAULT_IMAGE_ASPECT = 4f / 3f

internal fun humanSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

/** Короткое расширение для плашки: из имени файла, иначе из подтипа MIME, иначе «FILE». */
internal fun fileExtension(attachment: Attachment): String {
    val fromName = attachment.fileName.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 5 }
    val fromMime = attachment.mime.substringAfterLast('/', "").takeIf { it.isNotEmpty() && it.length <= 5 }
    return (fromName ?: fromMime ?: "FILE").uppercase(Locale.US).take(4)
}

// Векторные иконки строятся из path-данных Material (в material-icons-core их нет):
// скрепка для композера, скачивание для плашки и «битая картинка» для заглушки.
internal fun attachIcon(): ImageVector = materialVector(
    "meerbot_attach",
    "M16.5 6v11.5c0 2.21-1.79 4-4 4s-4-1.79-4-4V5c0-1.38 1.12-2.5 2.5-2.5s2.5 1.12 2.5 2.5v10.5" +
        "c0 .55-.45 1-1 1s-1-.45-1-1V6H10v9.5c0 1.38 1.12 2.5 2.5 2.5s2.5-1.12 2.5-2.5V5" +
        "c0-2.21-1.79-4-4-4S7 2.79 7 5v12.5c0 3.04 2.46 5.5 5.5 5.5s5.5-2.46 5.5-5.5V6h-1.5z",
)

private fun downloadIcon(): ImageVector = materialVector(
    "meerbot_download",
    "M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z",
)

private fun brokenImageIcon(): ImageVector = materialVector(
    "meerbot_broken_image",
    "M21 5v6.59l-3-3.01-4 4.01-4-4-4 4-3-3.01V5c0-1.1.9-2 2-2h14c1.1 0 2 .9 2 2zm-3 6.42l3 3.01V19" +
        "c0 1.1-.9 2-2 2H5c-1.1 0-2-.9-2-2v-6.58l3 2.99 4-4 4 4 4-3.99z",
)

private fun materialVector(name: String, pathData: String): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString(pathData).toNodes(),
        fill = SolidColor(Color.Black),
    ).build()
