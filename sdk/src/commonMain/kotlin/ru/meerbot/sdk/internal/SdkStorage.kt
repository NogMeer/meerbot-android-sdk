package ru.meerbot.sdk.internal

import ru.meerbot.sdk.network.IdentitySeqStore
import ru.meerbot.sdk.network.LogoutFlagStore
import ru.meerbot.sdk.network.SubjectHashStore

/**
 * Хранилище состояния SDK на устройстве: идентификаторы визитора и установки, флаг выхода,
 * счётчик смен identity и хеш последнего `sub`.
 *
 * Android — зашифрованные `SharedPreferences` (Keystore) с откатом на обычные; desktop —
 * `MeerBotSecureStore`, который даёт хост. Всё, что знает о конкретном хранилище, — за этим
 * интерфейсом; решения (что хранить и когда) — в [MeerBotCore].
 */
internal interface SdkStorage {
    fun getString(key: String): String?

    /** Запись без ожидания диска (Android — `apply()`). */
    fun putString(key: String, value: String)

    /** Удалить ключ (без ожидания диска). */
    fun remove(key: String)

    /** Стереть всё состояние SDK (`reset()`). */
    fun clear()

    val logoutFlag: LogoutFlagStore
    val identitySeq: IdentitySeqStore
    val subjectHash: SubjectHashStore

    companion object {
        const val KEY_VISITOR_UUID = "visitor_uuid"
        const val KEY_INSTALLATION_ID = "installation_id"
        /** Отметки прочитанного (см. `StorageReadMarkers`); на desktop — `meerbot_last_read_id` и т.д. */
        const val KEY_RECEIPTS = "pending_receipts"
        const val KEY_LAST_READ_ID = "last_read_id"
        const val KEY_LAST_SEEN_ID = "last_seen_id"
        const val KEY_HAS_CONVERSATION = "has_conversation"
    }
}
