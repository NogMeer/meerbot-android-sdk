package ru.meerbot.sdk.network

import ru.meerbot.sdk.internal.SdkLog

/**
 * Где лежит сигнал «пользователь вышел», пока сервер его не подтвердил.
 *
 * Регистрация ленивая (первое открытие чата), а между `identify(null)` и ней процесс могут
 * убить. Потерянный сигнал оставил бы устройство привязанным к прежнему пользователю, и
 * следующий человек на устройстве увидел бы чужую переписку, — поэтому SDK хранит флаг в
 * хранилище платформы (prefs на Android, `MeerBotSecureStore` хоста на desktop), а в тестах
 * хватает памяти.
 */
internal interface LogoutFlagStore {
    var pending: Boolean

    /** Поставить флаг и дождаться записи на диск (если хранилище дисковое). */
    fun persistPending() {
        pending = true
    }
}

/** Флаг в памяти процесса: для тестов и для [ApiClient], собранного хостом напрямую. */
internal class InMemoryLogoutFlagStore(pending: Boolean = false) : LogoutFlagStore {
    @Volatile
    override var pending: Boolean = pending
}

/**
 * Хеш последнего применённого `sub` на этой установке. По нему `identify` отличает свежий
 * токен того же человека (ленту не трогать) от входа другого (выход + вход) — в том числе
 * первым вызовом после перезапуска процесса.
 */
internal interface SubjectHashStore {
    var hash: String?
}

internal class InMemorySubjectHashStore(hash: String? = null) : SubjectHashStore {
    @Volatile
    override var hash: String? = hash
}

/**
 * Монотонный счётчик смен identity на этой установке (`identitySeq` рукопожатия).
 *
 * Сервер хранит максимум, пришедший с установки, и запрос с МЕНЬШИМ значением для identity
 * игнорирует целиком — включая флаг выхода. Так порядок «выход → вход» задаётся счётчиком, а не
 * часами бэкенда интегратора: задержанная регистрация со свежим токеном прежнего пользователя
 * больше не отменяет выход, случившийся после неё.
 *
 * Счётчик растёт в той же критической секции, что и флаг выхода (любой выход и любая смена
 * человека), и переживает перезапуск — иначе следующий запуск ушёл бы с меньшим значением, и
 * сервер перестал бы принимать его identity вовсе.
 */
internal interface IdentitySeqStore {
    val value: Long

    /**
     * Поднять счётчик на единицу и вернуть новое значение.
     *
     * @param durable дождаться записи на диск (выход: процесс могут убить сразу после вызова).
     */
    fun increment(durable: Boolean = false): Long

    /**
     * Поднять счётчик до [value], если он ниже: сервер сообщил в ответе `identity.seq` больше
     * отправленного (локальный счётчик потерян со сбросом хранилища). Без этого все дальнейшие
     * запросы установки были бы для сервера устаревшими, и identity не применилась бы никогда.
     */
    fun raiseTo(value: Long)
}

internal class InMemoryIdentitySeqStore(value: Long = 0L) : IdentitySeqStore {
    private val lock = Any()

    @Volatile
    override var value: Long = value
        private set

    override fun increment(durable: Boolean): Long = synchronized(lock) {
        value = nextSeq(value)
        value
    }

    override fun raiseTo(value: Long) = synchronized(lock) {
        if (value > this.value) this.value = clampSeq(value)
    }
}

/** Сервер принимает `identitySeq` в диапазоне `0..2147483647`: выше — 400. */
internal fun clampSeq(value: Long): Long = value.coerceIn(0L, Int.MAX_VALUE.toLong())

internal fun nextSeq(value: Long): Long = clampSeq(clampSeq(value) + 1)

/** Куда сообщать о сбое хранилища. Код — машинный, для поиска в логах хоста. */
internal fun interface StoreErrorReporter {
    fun report(code: String, error: Throwable)

    companion object {
        /** Лог платформы: logcat на Android, `java.util.logging` (логгер `MeerBot`) на desktop. */
        val Default = StoreErrorReporter { code, error -> SdkLog.error(code, error) }
    }
}
