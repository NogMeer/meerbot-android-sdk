package ru.meerbot.sdk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import ru.meerbot.sdk.state.Attachment
import java.io.InputStream

// Платформенная часть экрана чата. Сам экран один, в общем коде; здесь — то, что у Android и
// desktop делается своими средствами: выбор файла, короткое уведомление, открытие файла
// системным просмотрщиком, декодирование картинки и системная настройка анимаций.

/**
 * Выбранный, но ещё не загруженный файл: метаданные для чипа и способ прочитать байты. Байты
 * читаются только на Send (Android — `ContentResolver` по Uri из пикера, desktop — файл с диска).
 */
internal class PendingAttachment(
    val fileName: String,
    val size: Long,
    val mime: String,
    private val open: () -> InputStream?,
) {
    val isImage: Boolean get() = mime.startsWith("image/")

    /** `null` — доступ отозван или файла уже нет. */
    fun openStream(): InputStream? = open()
}

/** Запуск выбора файлов: «Фото и видео» и «Файл» — ТОЛЬКО по нажатию скрепки. */
internal class AttachmentPickers(
    val pickMedia: () -> Unit,
    val pickFile: () -> Unit,
)

/**
 * Android — системный Photo Picker и выбор документа (ActivityResult API, без разрешений).
 * Desktop — `java.awt.FileDialog`: это диалог выбора, а не запрос разрешения; у «Фото и видео»
 * фильтр по расширениям изображений и видео.
 *
 * @param maxItems потолок числа файлов за один выбор (сколько ещё влезает — решает экран).
 */
@Composable
internal expect fun rememberAttachmentPickers(
    maxItems: Int,
    onPicked: (List<PendingAttachment>) -> Unit,
): AttachmentPickers

/** Короткое уведомление о результате действия («файл не прочитался» и т.п.). */
internal data class Notice(val text: String, val long: Boolean)

/** Показать [Notice]: экран кладёт его сюда, платформа показывает и зовёт `onShown`. */
internal val LocalNotify = staticCompositionLocalOf<(Notice) -> Unit> { {} }

/**
 * Android — системный `Toast` (ничего не рисует в дереве). Desktop — всплывающая плашка внизу
 * экрана чата: тостов у JVM нет.
 */
@Composable
internal expect fun PlatformNotice(notice: Notice?, onShown: () -> Unit, modifier: Modifier)

internal enum class OpenResult { Ok, DownloadFailed, NoViewer }

/** Сохранить скачанные байты во временный приватный файл и открыть системным просмотрщиком. */
internal fun interface FileOpener {
    suspend fun open(bytes: ByteArray, attachment: Attachment): OpenResult
}

/**
 * Android — `cacheDir/meerbot_media` + `FileProvider` + `ACTION_VIEW`. Desktop — временный
 * каталог процесса + `java.awt.Desktop.open`.
 */
@Composable
internal expect fun rememberFileOpener(): FileOpener

/** Превью картинки не крупнее [maxPx] по длинной стороне. `null` — байты не картинка. */
internal expect fun decodeImagePreview(bytes: ByteArray, maxPx: Int): ImageBitmap?

/**
 * Отправка сообщения сочетанием Shift+Enter с физической клавиатуры. Desktop — да (там поле
 * ввода — основной способ писать, а Enter остаётся переносом строки). Android — нет: на
 * телефоне отправляют кнопкой, а Enter экранной клавиатуры — перенос.
 */
internal expect val sendOnShiftEnter: Boolean

/** Системная «убрать анимации» (Android — Специальные возможности). На desktop её нет. */
@Composable
internal expect fun animationsDisabled(): Boolean

/**
 * Формат времени у сообщений. Android берёт системную настройку 12/24 ч, desktop — короткий
 * формат локали. `DateFormat` не потокобезопасен: только из композиции, на главном потоке.
 */
@Composable
internal expect fun rememberTimeFormat(): java.text.DateFormat

/**
 * Безопасное имя временного файла из имени вложения: без каталогов (`/` и `\`), без символов,
 * запрещённых в именах Windows, и без `.`/`..`. Имя приходит с сервера — собрать из него путь
 * за пределы временного каталога нельзя.
 */
internal fun safeFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.map { c -> if (c < ' ' || c in "<>:\"|?*") '_' else c }.joinToString("").trim()
    return if (cleaned.isEmpty() || cleaned.all { it == '.' }) "file" else cleaned
}

@Composable
internal expect fun ChatImage(bytes: ByteArray, bitmap: ImageBitmap, contentDescription: String?, modifier: Modifier)
