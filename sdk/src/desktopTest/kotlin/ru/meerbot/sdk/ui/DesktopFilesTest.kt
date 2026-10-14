package ru.meerbot.sdk.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Файлы на desktop: метаданные выбранного файла, фильтр «Фото и видео», имя временного файла. */
class DesktopFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `выбранный файл даёт имя, размер, MIME и читается`() {
        val file = tmp.newFile("photo.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val pending = DesktopFilePicker.pendingOf(file)

        assertEquals("photo.png", pending.fileName)
        assertEquals(3L, pending.size)
        assertEquals("image/png", pending.mime)
        assertTrue(pending.isImage)
        assertEquals(listOf<Byte>(1, 2, 3), pending.openStream()!!.use { it.readBytes() }.toList())
    }

    @Test
    fun `удалённый после выбора файл не читается, а не роняет отправку`() {
        val file = tmp.newFile("gone.txt")
        val pending = DesktopFilePicker.pendingOf(file)
        file.delete()

        assertEquals(null, pending.openStream())
    }

    @Test
    fun `неизвестное расширение — octet-stream`() {
        val file = tmp.newFile("data.meerbotunknown")
        assertEquals("application/octet-stream", DesktopFilePicker.mimeOf(file))
    }

    @Test
    fun `фильтр медиа пропускает картинки и видео без учёта регистра`() {
        assertTrue(DesktopFilePicker.isMedia("IMG_0001.JPG"))
        assertTrue(DesktopFilePicker.isMedia("clip.mp4"))
        assertFalse(DesktopFilePicker.isMedia("report.pdf"))
        assertFalse(DesktopFilePicker.isMedia("noextension"))
    }

    @Test
    fun `имя временного файла не выводит за пределы каталога`() {
        assertEquals("evil.exe", safeFileName("..\\..\\Windows\\evil.exe"))
        assertEquals("passwd", safeFileName("../../etc/passwd"))
        assertEquals("file", safeFileName(".."))
        assertEquals("file", safeFileName(""))
        assertEquals("a_b_.txt", safeFileName("a:b?.txt"))
    }
}
