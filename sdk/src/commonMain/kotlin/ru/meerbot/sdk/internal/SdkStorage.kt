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

    /** Стереть всё состояние SDK (`reset()`). */
    fun clear()

    val logoutFlag: LogoutFlagStore
    val identitySeq: IdentitySeqStore
    val subjectHash: SubjectHashStore

    companion object {
        const val KEY_VISITOR_UUID = "visitor_uuid"
        const val KEY_INSTALLATION_ID = "installation_id"
    }
}
