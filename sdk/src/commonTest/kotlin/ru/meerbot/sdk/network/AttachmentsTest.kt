package ru.meerbot.sdk.network

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.meerbot.sdk.state.Attachment

/** Разбор массива `attachments` и ответа загрузки — общая форма истории и стрима. */
class AttachmentsTest {

    @Test
    fun `полный элемент разбирается`() {
        val list = parseAttachments(
            JSONArray(
                """[{"mediaId":"m1","kind":"image","mime":"image/png","fileName":"a.png",
                    "size":2048,"width":800,"height":600}]"""
            )
        )
        val att = list.single()
        assertEquals("m1", att.mediaId)
        assertEquals(Attachment.KIND_IMAGE, att.kind)
        assertEquals("a.png", att.fileName)
        assertEquals(2048L, att.size)
        assertEquals(800, att.width)
        assertEquals(600, att.height)
        assertNull(att.duration)
    }

    @Test
    fun `запись без mediaId пропускается`() {
        val list = parseAttachments(JSONArray("""[{"kind":"image","mime":"image/png"}]"""))
        assertTrue(list.isEmpty())
    }

    @Test
    fun `вид выводится из mime, если поля kind нет`() {
        val list = parseAttachments(JSONArray("""[{"mediaId":"m1","mime":"video/mp4"}]"""))
        assertEquals(Attachment.KIND_VIDEO, list.single().kind)
    }

    @Test
    fun `null и пустой массив дают пустой список`() {
        assertTrue(parseAttachments(null).isEmpty())
        assertTrue(parseAttachments(JSONArray("[]")).isEmpty())
    }

    @Test
    fun `UploadResult читает ответ загрузки`() {
        val result = UploadResult.from(
            JSONObject(
                """{"uploadId":"up_1","status":"ready","kind":"document",
                    "mime":"application/pdf","fileName":"doc.pdf","size":10}"""
            )
        )
        assertEquals("up_1", result.uploadId)
        assertEquals("ready", result.status)
        assertEquals(Attachment.KIND_DOCUMENT, result.kind)
        assertEquals("doc.pdf", result.fileName)
        assertEquals(10L, result.size)
    }

    @Test
    fun `UploadResult без uploadId — ошибка`() {
        val error = runCatching { UploadResult.from(JSONObject("""{"status":"ready"}""")) }.exceptionOrNull()
        assertTrue(error is MeerBotError.InvalidResponse)
    }

    @Test
    fun `kindFromMime классифицирует по типу верхнего уровня`() {
        assertEquals(Attachment.KIND_IMAGE, Attachment.kindFromMime("image/jpeg"))
        assertEquals(Attachment.KIND_VIDEO, Attachment.kindFromMime("video/mp4"))
        assertEquals(Attachment.KIND_AUDIO, Attachment.kindFromMime("audio/mpeg"))
        assertEquals(Attachment.KIND_DOCUMENT, Attachment.kindFromMime("application/pdf"))
    }

    @Test
    fun `кнопки без текста или без схемы пропускаются, лишние обрезаются`() {
        val buttons = parseButtons(
            JSONArray(
                """[
                  {"text":"","url":"https://a.example"},
                  {"text":"   ","url":"https://a.example"},
                  {"text":"Без схемы","url":"example.com"},
                  {"text":"Без ссылки"},
                  {"text":"1","url":"https://a.example/1"},
                  {"text":"2","url":"https://a.example/2"},
                  {"text":"3","url":"myapp://3"},
                  {"text":"4","url":"https://a.example/4"},
                  {"text":"5","url":"https://a.example/5"},
                  {"text":"6","url":"https://a.example/6"},
                  {"text":"7","url":"https://a.example/7"}
                ]"""
            )
        )
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), buttons.map { it.text })
        assertEquals("myapp://3", buttons[2].url)
    }

    @Test
    fun `кнопок нет — пустой список`() {
        assertTrue(parseButtons(null).isEmpty())
        assertTrue(parseButtons(JSONArray()).isEmpty())
    }

    @Test
    fun `формат 08 фильтрует небезопасные ссылки и не теряет оценки без подписи`() {
        val buttons = parseButtons(JSONArray("""[
            {"type":"link","id":"0","url":"intent://evil","text":"опасно"},
            {"type":"link","id":"1","url":"https://example.org","text":"Сайт"},
            {"type":"reply","id":"2","text":"Помощь"},
            {"type":"rating","id":"3","scale":"thumbs","value":5},
            {"type":"reply","id":"!","text":"плохо"},
            {"type":"unknown","text":"нет","url":"myapp://plan"}
        ]"""))
        assertEquals(listOf("link","reply","rating"), buttons.map { it.type })
        assertEquals(listOf(1,5), buttons.last().scores)
        assertEquals(5, buttons.last().value)
        val attachments = parseAttachments(JSONArray("""[
            {"mediaId":"b","mime":"image/gif","link":"myapp://plan"},
            {"mediaId":"x","mime":"image/webp","link":"file:///secret"}
        ]"""))
        assertEquals(listOf("myapp://plan", null), attachments.map { it.link })
    }
}
