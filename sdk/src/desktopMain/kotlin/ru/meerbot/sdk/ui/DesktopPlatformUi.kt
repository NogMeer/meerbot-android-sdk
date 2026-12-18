package ru.meerbot.sdk.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface as SkiaSurface
import ru.meerbot.sdk.resources.*
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URLConnection
import java.nio.file.Files

@Composable
internal actual fun rememberAttachmentPickers(
    maxItems: Int,
    onPicked: (List<PendingAttachment>) -> Unit,
): AttachmentPickers {
    val mediaTitle = stringResource(Res.string.meerbot_attach_media)
    val fileTitle = stringResource(Res.string.meerbot_attach_file)
    val callback = rememberUpdatedState(onPicked)
    return remember(maxItems, mediaTitle, fileTitle) {
        AttachmentPickers(
            pickMedia = { callback.value(DesktopFilePicker.pick(mediaTitle, mediaOnly = true).take(maxItems)) },
            pickFile = { callback.value(DesktopFilePicker.pick(fileTitle, mediaOnly = false).take(1)) },
        )
    }
}

/**
 * Выбор файла системным `java.awt.FileDialog` — нативный диалог ОС, ничего не спрашивающий
 * сверх самого выбора. Модальный: зовётся с потока событий по нажатию и возвращает выбор.
 */
internal object DesktopFilePicker {

    /** Расширения «Фото и видео» — тот же набор, что отдаёт Photo Picker Android. */
    internal val MEDIA_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif",
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp",
    )

    fun pick(title: String, mediaOnly: Boolean): List<PendingAttachment> {
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        dialog.isMultipleMode = mediaOnly
        if (mediaOnly) {
            // Windows фильтрует по маске в имени файла, macOS/Linux — по FilenameFilter.
            dialog.file = MEDIA_EXTENSIONS.joinToString(";") { "*.$it" }
            dialog.setFilenameFilter { _, name -> isMedia(name) }
        }
        dialog.isVisible = true
        val files = dialog.files.orEmpty().filter { it.isFile }
        dialog.dispose()
        return files.map(::pendingOf)
    }

    internal fun isMedia(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in MEDIA_EXTENSIONS

    internal fun pendingOf(file: File): PendingAttachment = PendingAttachment(
        fileName = file.name,
        size = file.length(),
        mime = mimeOf(file),
    ) {
        try {
            FileInputStream(file)
        } catch (e: IOException) {
            null
        }
    }

    /** MIME по системе, затем по таблице JDK, затем по своему списку медиа; иначе octet-stream. */
    internal fun mimeOf(file: File): String =
        runCatching { Files.probeContentType(file.toPath()) }.getOrNull()
            ?: URLConnection.guessContentTypeFromName(file.name)
            ?: MEDIA_MIME[file.name.substringAfterLast('.', "").lowercase()]
            ?: "application/octet-stream"

    private val MEDIA_MIME = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic", "heif" to "image/heif",
        "mp4" to "video/mp4", "mov" to "video/quicktime", "m4v" to "video/x-m4v", "webm" to "video/webm",
        "mkv" to "video/x-matroska", "avi" to "video/x-msvideo", "3gp" to "video/3gpp",
    )
}

/** Тостов у JVM нет: плашка поверх ленты, сама гаснет через 2,5 с (длинная — через 4 с). */
@Composable
internal actual fun PlatformNotice(notice: Notice?, onShown: () -> Unit, modifier: Modifier) {
    if (notice == null) return
    LaunchedEffect(notice) {
        delay(if (notice.long) 4_000L else 2_500L)
        onShown()
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shadowElevation = 2.dp,
    ) {
        Text(
            notice.text,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
internal actual fun rememberFileOpener(): FileOpener = remember {
    FileOpener { bytes, attachment -> DesktopFileOpener.open(bytes, attachment.fileName) }
}

/**
 * Открытие скачанного вложения программой ОС по умолчанию. Файл — во временном каталоге
 * процесса (создаётся один раз, удаляется при выходе JVM), имя — [safeFileName].
 */
internal object DesktopFileOpener {
    private val directory: File by lazy {
        Files.createTempDirectory("meerbot_media").toFile().apply { deleteOnExit() }
    }

    suspend fun open(bytes: ByteArray, fileName: String): OpenResult {
        val file = try {
            withContext(Dispatchers.IO) {
                File(directory, safeFileName(fileName)).apply {
                    writeBytes(bytes)
                    deleteOnExit()
                }
            }
        } catch (e: Exception) {
            return OpenResult.DownloadFailed
        }
        return withContext(Dispatchers.IO) {
            try {
                if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    OpenResult.NoViewer
                } else {
                    Desktop.getDesktop().open(file)
                    OpenResult.Ok
                }
            } catch (e: Exception) {
                // IOException — нет программы для этого типа; прочее — headless и т.п.
                OpenResult.NoViewer
            }
        }
    }
}

/** Skia: превью уменьшается до [maxPx] по длинной стороне, как прореживание на Android. */
internal actual fun decodeImagePreview(bytes: ByteArray, maxPx: Int): ImageBitmap? {
    val image = runCatching { Image.makeFromEncoded(bytes) }.getOrNull() ?: return null
    if (image.width <= 0 || image.height <= 0) return null
    val longest = maxOf(image.width, image.height)
    if (longest <= maxPx) return image.toComposeImageBitmap()
    val scale = maxPx.toFloat() / longest
    val width = (image.width * scale).toInt().coerceAtLeast(1)
    val height = (image.height * scale).toInt().coerceAtLeast(1)
    val surface = SkiaSurface.makeRasterN32Premul(width, height)
    surface.canvas.drawImageRect(image, Rect.makeWH(width.toFloat(), height.toFloat()))
    return surface.makeImageSnapshot().toComposeImageBitmap()
}

@Composable
internal actual fun animationsDisabled(): Boolean = false

internal actual val sendOnShiftEnter: Boolean = true

@Composable
internal actual fun rememberTimeFormat(): java.text.DateFormat =
    remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }

@Composable
internal actual fun ChatImage(bytes: ByteArray, bitmap: ImageBitmap, contentDescription: String?, modifier: Modifier) {
    androidx.compose.foundation.Image(bitmap, contentDescription, modifier)
}
