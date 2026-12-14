package ru.meerbot.sdk.internal

import ru.meerbot.sdk.MeerBotSecureStore
import ru.meerbot.sdk.network.IdentitySeqStore
import ru.meerbot.sdk.network.LogoutFlagStore
import ru.meerbot.sdk.network.StoreErrorReporter
import ru.meerbot.sdk.network.SubjectHashStore
import ru.meerbot.sdk.network.clampSeq
import ru.meerbot.sdk.network.nextSeq

/**
 * Хранилище SDK поверх [MeerBotSecureStore] хоста (desktop).
 *
 * Ключи хоста — с префиксом `meerbot_`: хранилище общее с его собственными секретами, и
 * `reset()` обязан стирать ровно своё, а не всё подряд (поэтому [clear] удаляет известные ключи,
 * а не «очищает хранилище»).
 */
internal class SecureStoreSdkStorage(
    private val store: MeerBotSecureStore,
    private val onError: StoreErrorReporter = StoreErrorReporter.Default,
) : SdkStorage {

    override fun getString(key: String): String? = read(hostKey(key), "storage")

    override fun putString(key: String, value: String) {
        write("storage") { store.put(hostKey(key), value) }
    }

    override fun remove(key: String) {
        write("storage") { store.remove(hostKey(key)) }
    }

    override fun clear() {
        for (key in ALL_KEYS) write("storage") { store.remove(hostKey(key)) }
    }

    override val logoutFlag: LogoutFlagStore = object : LogoutFlagStore {
        private val value = StoredValue(
            key = KEY_PENDING_LOGOUT,
            errorPrefix = "logout_flag",
            default = false,
            decode = { it == "true" },
            encode = { if (it) "true" else null },
        )

        override var pending: Boolean
            get() = value.get()
            set(pending) = value.set(pending)
    }

    override val identitySeq: IdentitySeqStore = object : IdentitySeqStore {
        private val lock = Any()
        private val stored = StoredValue(
            key = KEY_IDENTITY_SEQ,
            errorPrefix = "identity_seq",
            default = 0L,
            decode = { it.toLongOrNull() ?: 0L },
            encode = { it.toString() },
        )

        override val value: Long get() = clampSeq(stored.get())

        override fun increment(durable: Boolean): Long = synchronized(lock) {
            val next = nextSeq(stored.get())
            stored.set(next)
            next
        }

        override fun raiseTo(value: Long) {
            synchronized(lock) {
                if (value > stored.get()) stored.set(clampSeq(value))
            }
        }
    }

    override val subjectHash: SubjectHashStore = object : SubjectHashStore {
        private val value = StoredValue<String?>(
            key = KEY_IDENTITY_SUBJECT,
            errorPrefix = "identity_subject",
            default = null,
            decode = { it },
            encode = { it },
        )

        override var hash: String?
            get() = value.get()
            set(hash) = value.set(hash)
    }

    private fun read(key: String, errorPrefix: String): String? = try {
        store.get(key)
    } catch (e: Exception) {
        onError.report("${errorPrefix}_read_failed", e)
        null
    }

    private fun write(errorPrefix: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            onError.report("${errorPrefix}_write_failed", e)
        }
    }

    /**
     * Значение в хранилище хоста, которое не роняет хост. Тот же приём, что у prefs на Android:
     * сбой пишется в лог машинным кодом, а значение берётся из памяти — записанное в этом
     * процессе главнее хранилища (при исправном хранилище они совпадают), не записанное —
     * умолчание. Запись всегда синхронная: надёжность к возврату — контракт [MeerBotSecureStore].
     */
    private inner class StoredValue<T>(
        key: String,
        private val errorPrefix: String,
        private val default: T,
        private val decode: (String) -> T,
        /** `null` — удалить ключ. */
        private val encode: (T) -> String?,
    ) {
        private val hostKey = hostKey(key)
        private val lock = Any()
        private var written = false
        private var memory: T = default

        fun get(): T {
            synchronized(lock) {
                if (written) return memory
            }
            return read(hostKey, errorPrefix)?.let(decode) ?: default
        }

        fun set(value: T) {
            synchronized(lock) {
                memory = value
                written = true
            }
            val encoded = encode(value)
            write(errorPrefix) {
                if (encoded == null) store.remove(hostKey) else store.put(hostKey, encoded)
            }
        }
    }

    internal companion object {
        const val HOST_KEY_PREFIX = "meerbot_"
        const val KEY_PENDING_LOGOUT = "pending_logout"
        const val KEY_IDENTITY_SEQ = "identity_seq"
        const val KEY_IDENTITY_SUBJECT = "identity_subject_hash"

        val ALL_KEYS = listOf(
            SdkStorage.KEY_VISITOR_UUID,
            SdkStorage.KEY_INSTALLATION_ID,
            KEY_PENDING_LOGOUT,
            KEY_IDENTITY_SEQ,
            KEY_IDENTITY_SUBJECT,
            SdkStorage.KEY_RECEIPTS,
            SdkStorage.KEY_LAST_READ_ID,
            SdkStorage.KEY_LAST_SEEN_ID,
            SdkStorage.KEY_HAS_CONVERSATION,
        )

        fun hostKey(key: String): String = HOST_KEY_PREFIX + key
    }
}
