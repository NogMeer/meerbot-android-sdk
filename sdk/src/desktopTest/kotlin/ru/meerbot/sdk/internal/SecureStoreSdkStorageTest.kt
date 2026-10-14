package ru.meerbot.sdk.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.meerbot.sdk.MeerBotSecureStore
import ru.meerbot.sdk.network.StoreErrorReporter

/**
 * Хранилище desktop поверх [MeerBotSecureStore] хоста: ключи с префиксом, переживание
 * «перезапуска» (новый экземпляр поверх того же хранилища), сбой хоста не роняет SDK, `reset`
 * стирает только своё.
 */
class SecureStoreSdkStorageTest {

    private class MapStore : MeerBotSecureStore {
        val values = HashMap<String, String>()
        var failing = false

        override fun get(key: String): String? {
            if (failing) throw IllegalStateException("store locked")
            return values[key]
        }

        override fun put(key: String, value: String) {
            if (failing) throw IllegalStateException("store locked")
            values[key] = value
        }

        override fun remove(key: String) {
            if (failing) throw IllegalStateException("store locked")
            values.remove(key)
        }
    }

    private val host = MapStore()
    private val errors = mutableListOf<String>()
    private val reporter = StoreErrorReporter { code, _ -> errors += code }

    private fun storage() = SecureStoreSdkStorage(host, reporter)

    @Test
    fun `ключи SDK пишутся в хранилище хоста с префиксом meerbot_`() {
        storage().putString(SdkStorage.KEY_INSTALLATION_ID, "win-1")

        assertEquals("win-1", host.values["meerbot_installation_id"])
        assertEquals("win-1", storage().getString(SdkStorage.KEY_INSTALLATION_ID))
    }

    @Test
    fun `флаг выхода, счётчик и хеш переживают перезапуск`() {
        val first = storage()
        first.logoutFlag.persistPending()
        assertEquals(1L, first.identitySeq.increment(durable = true))
        first.subjectHash.hash = "abc"

        val second = storage()
        assertTrue(second.logoutFlag.pending)
        assertEquals(1L, second.identitySeq.value)
        assertEquals("abc", second.subjectHash.hash)
        assertEquals("true", host.values["meerbot_pending_logout"])
        assertEquals("1", host.values["meerbot_identity_seq"])
    }

    @Test
    fun `снятый флаг и пустой хеш удаляют ключ, а не пишут пустоту`() {
        val store = storage()
        store.logoutFlag.pending = true
        store.subjectHash.hash = "abc"

        store.logoutFlag.pending = false
        store.subjectHash.hash = null

        assertFalse(host.values.containsKey("meerbot_pending_logout"))
        assertFalse(host.values.containsKey("meerbot_identity_subject_hash"))
        assertFalse(storage().logoutFlag.pending)
        assertNull(storage().subjectHash.hash)
    }

    @Test
    fun `счётчик не уходит за предел сервера`() {
        host.values["meerbot_identity_seq"] = Long.MAX_VALUE.toString()
        assertEquals(Int.MAX_VALUE.toLong(), storage().identitySeq.value)

        host.values["meerbot_identity_seq"] = "мусор"
        assertEquals(0L, storage().identitySeq.value)
    }

    @Test
    fun `сбой хранилища хоста не роняет SDK и виден в логе, значение держится в памяти`() {
        val store = storage()
        host.failing = true

        store.logoutFlag.persistPending()
        assertTrue(store.logoutFlag.pending)
        assertNull(store.getString(SdkStorage.KEY_VISITOR_UUID))
        store.putString(SdkStorage.KEY_VISITOR_UUID, "v")

        assertEquals(listOf("logout_flag_write_failed", "storage_read_failed", "storage_write_failed"), errors)
    }

    @Test
    fun `сброс стирает только ключи SDK`() {
        host.values["host_access_token"] = "secret"
        val store = storage()
        store.putString(SdkStorage.KEY_VISITOR_UUID, "v")
        store.putString(SdkStorage.KEY_INSTALLATION_ID, "win-1")
        store.logoutFlag.pending = true
        store.identitySeq.increment()
        store.subjectHash.hash = "h"

        store.clear()

        assertEquals(mapOf("host_access_token" to "secret"), host.values)
    }
}
