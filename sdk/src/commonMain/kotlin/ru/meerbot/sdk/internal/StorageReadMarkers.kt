package ru.meerbot.sdk.internal

import ru.meerbot.sdk.state.ReadMarkerStore

/**
 * Отметки прочитанного в хранилище установки. Читаются один раз (хранилище хоста на desktop может
 * ходить на диск и в DPAPI на каждый `get`), дальше живут в памяти; запись — только при изменении.
 * Вызовы сериализует `ReadTracker` своим замком.
 */
internal class StorageReadMarkers(private val storage: SdkStorage) : ReadMarkerStore {

    private var readCache: Long? = storage.getString(SdkStorage.KEY_LAST_READ_ID)?.toLongOrNull()
    private var seenCache: Long? = storage.getString(SdkStorage.KEY_LAST_SEEN_ID)?.toLongOrNull()
    private var conversationCache: Boolean = storage.getString(SdkStorage.KEY_HAS_CONVERSATION) == "true"

    override var lastReadId: Long?
        get() = readCache
        set(value) {
            if (value == readCache) return
            readCache = value
            write(SdkStorage.KEY_LAST_READ_ID, value?.toString())
        }

    override var lastSeenId: Long?
        get() = seenCache
        set(value) {
            if (value == seenCache) return
            seenCache = value
            write(SdkStorage.KEY_LAST_SEEN_ID, value?.toString())
        }

    override var hasConversation: Boolean
        get() = conversationCache
        set(value) {
            if (value == conversationCache) return
            conversationCache = value
            write(SdkStorage.KEY_HAS_CONVERSATION, if (value) "true" else null)
        }

    private fun write(key: String, value: String?) {
        if (value == null) storage.remove(key) else storage.putString(key, value)
    }
}
