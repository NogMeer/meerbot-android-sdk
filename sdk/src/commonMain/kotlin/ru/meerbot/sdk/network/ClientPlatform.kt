package ru.meerbot.sdk.network

/**
 * Платформа клиента в рукопожатии `/api/v1/mobile/register`: значение поля `platform` и сборщик
 * device-контекста (вложенный объект `device`).
 *
 * `platform` у каждой платформы СВОЙ — `android` и `windows`: desktop не маскируется под Android,
 * иначе владелец видел бы в кабинете Android-устройства, которых нет, а серверные правила
 * платформы (`platform_mismatch`) срабатывали бы не на ту сборку.
 *
 * Device-контекст собирается ЛЕНИВО на каждое рукопожатие (не кэшируется в [ApiClient]): локаль
 * и часовой пояс пользователь может сменить, не перезапуская процесс. Сборщик `null` — поле
 * `device` в тело не добавляется вовсе (тесты, клиент, собранный хостом напрямую).
 */
internal class ClientPlatform(
    val name: String,
    private val collectDevice: ((MeerBotConfiguration) -> Map<String, String?>)? = null,
) {
    /**
     * Непустые поля device-контекста, обрезанные до [MAX_FIELD_LENGTH]. Пустая карта — ничего
     * добавлять в тело не нужно: пустой `device` хуже отсутствующего. Сбой чтения не прерывает
     * рукопожатие — диагностика не повод оставить человека без чата.
     */
    fun device(configuration: MeerBotConfiguration): Map<String, String> {
        val collect = collectDevice ?: return emptyMap()
        return normalizeDeviceFields(runCatching { collect(configuration) }.getOrDefault(emptyMap()))
    }

    companion object {
        const val ANDROID = "android"
        const val WINDOWS = "windows"

        private const val MAX_FIELD_LENGTH = 64

        internal fun normalizeDeviceFields(fields: Map<String, String?>): Map<String, String> {
            val result = LinkedHashMap<String, String>(fields.size)
            for ((key, value) in fields) {
                val trimmed = value?.trim().orEmpty()
                if (trimmed.isNotEmpty()) result[key] = trimmed.take(MAX_FIELD_LENGTH)
            }
            return result
        }
    }
}

/**
 * Платформа по умолчанию — только имя, без device-контекста: им пользуется [ApiClient], собранный
 * хостом напрямую. Device-контекст подключает `MeerBot.configure` (ему известен контекст
 * приложения на Android и `MeerBotAppInfo` на desktop).
 */
internal expect fun defaultClientPlatform(): ClientPlatform
