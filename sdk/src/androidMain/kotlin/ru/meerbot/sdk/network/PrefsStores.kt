package ru.meerbot.sdk.network

import android.content.SharedPreferences
import java.io.IOException
import java.security.GeneralSecurityException

// Хранилища identity поверх SharedPreferences (Android). Контракт — в IdentityStores.kt (commonMain).

internal class PrefsIdentitySeqStore(
    prefs: SharedPreferences,
    onError: StoreErrorReporter = StoreErrorReporter.Default,
) : IdentitySeqStore {
    private val lock = Any()
    private val stored = PrefsValue(
        prefs = prefs,
        key = KEY,
        errorPrefix = "identity_seq",
        default = 0L,
        read = { key, default -> getLong(key, default) },
        write = { key, value -> putLong(key, value) },
        onError = onError,
    )

    override val value: Long get() = clampSeq(stored.get())

    override fun increment(durable: Boolean): Long = synchronized(lock) {
        val next = nextSeq(stored.get())
        stored.set(next, durable = durable)
        next
    }

    override fun raiseTo(value: Long) {
        synchronized(lock) {
            if (value > stored.get()) stored.set(clampSeq(value))
        }
    }

    companion object {
        const val KEY = "identity_seq"
    }
}

internal class PrefsLogoutFlagStore(
    prefs: SharedPreferences,
    onError: StoreErrorReporter = StoreErrorReporter.Default,
) : LogoutFlagStore {
    private val value = PrefsValue(
        prefs = prefs,
        key = KEY,
        errorPrefix = "logout_flag",
        default = false,
        read = { key, default -> getBoolean(key, default) },
        write = { key, value -> putBoolean(key, value) },
        onError = onError,
    )

    override var pending: Boolean
        get() = value.get()
        set(pending) = value.set(pending)

    override fun persistPending() = value.set(true, durable = true)

    companion object {
        const val KEY = "pending_logout"
    }
}

internal class PrefsSubjectHashStore(
    prefs: SharedPreferences,
    onError: StoreErrorReporter = StoreErrorReporter.Default,
) : SubjectHashStore {
    private val value = PrefsValue<String?>(
        prefs = prefs,
        key = KEY,
        errorPrefix = "identity_subject",
        default = null,
        read = { key, default -> getString(key, default) },
        write = { key, value -> if (value == null) remove(key) else putString(key, value) },
        onError = onError,
    )

    override var hash: String?
        get() = value.get()
        set(hash) = value.set(hash)

    companion object {
        const val KEY = "identity_subject_hash"
    }
}

/**
 * Значение в prefs, которое не роняет хост.
 *
 * `EncryptedSharedPreferences` бросает `SecurityException` на чтении и записи, если keyset
 * повреждён (восстановление из бэкапа на другое устройство, сброс Keystore прошивкой). Упасть
 * здесь — значит уронить `identify(null)` у хоста или рукопожатие чата. Поэтому сбой пишется
 * в лог машинным кодом, а значение берётся из памяти: записанное в этом процессе — главнее
 * диска (при исправном хранилище они совпадают), не записанное — умолчание.
 *
 * Запись по умолчанию — `apply()`: in-memory карта prefs обновляется сразу, диск пишется в
 * фоне и досылается системой на `onPause`/остановке сервиса. `commit()` держал бы главный
 * поток на диске (StrictMode DiskWrite), и не просто так, а под замком сессии клиента.
 * `durable = true` — `commit()` на потоке вызывающего, вне замка сессии: для редкой записи,
 * которая обязана пережить убийство процесса сразу после вызова (выход пользователя).
 */
private class PrefsValue<T>(
    private val prefs: SharedPreferences,
    private val key: String,
    private val errorPrefix: String,
    private val default: T,
    private val read: SharedPreferences.(String, T) -> T,
    private val write: SharedPreferences.Editor.(String, T) -> SharedPreferences.Editor,
    private val onError: StoreErrorReporter,
) {
    private val lock = Any()
    private var written = false
    private var memory: T = default

    fun get(): T {
        synchronized(lock) {
            if (written) return memory
        }
        return try {
            prefs.read(key, default)
        } catch (e: SecurityException) {
            onError.report("${errorPrefix}_read_failed", e)
            default
        } catch (e: GeneralSecurityException) {
            onError.report("${errorPrefix}_read_failed", e)
            default
        }
    }

    fun set(value: T, durable: Boolean = false) {
        synchronized(lock) {
            memory = value
            written = true
        }
        try {
            val editor = prefs.edit().write(key, value)
            if (!durable) {
                editor.apply()
            } else if (!editor.commit()) {
                onError.report("${errorPrefix}_write_failed", IOException("commit() returned false"))
            }
        } catch (e: SecurityException) {
            onError.report("${errorPrefix}_write_failed", e)
        } catch (e: GeneralSecurityException) {
            onError.report("${errorPrefix}_write_failed", e)
        }
    }
}
