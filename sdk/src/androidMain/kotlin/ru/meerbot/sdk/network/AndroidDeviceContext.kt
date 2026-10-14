package ru.meerbot.sdk.network

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.TimeZone

/**
 * Device-контекст Android, уходящий в тело `register` вложенным объектом `device`.
 *
 * `appVersion`/`appBuild` хост может переопределить через [MeerBotConfiguration]; иначе они
 * читаются из `PackageInfo`. Обрезка и отбрасывание пустых полей — общие
 * ([ClientPlatform.normalizeDeviceFields]).
 */
internal object DeviceContext {

    /**
     * Сырые поля device-контекста. Сбой чтения `PackageInfo` (пакет не найден и т.п.) не
     * прерывает сборку — соответствующие поля просто отсутствуют, рукопожатие не должно падать
     * из-за диагностики.
     */
    fun collect(context: Context, configuration: MeerBotConfiguration): Map<String, String?> {
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()

        return linkedMapOf(
            "appVersion" to (configuration.appVersion ?: packageInfo?.versionName),
            "appBuild" to (configuration.appBuild ?: packageInfo?.let(::versionCode)),
            "model" to deviceModel(),
            "osVersion" to Build.VERSION.RELEASE,
            "locale" to runCatching { Locale.getDefault().toLanguageTag() }.getOrNull(),
            "timezone" to runCatching { TimeZone.getDefault().id }.getOrNull(),
        )
    }

    private fun versionCode(info: PackageInfo): String =
        PackageInfoCompat.getLongVersionCode(info).toString()

    /** `"Manufacturer Model"`, без дублирования, если модель уже несёт имя производителя. */
    private fun deviceModel(): String? {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val combined = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return combined.ifEmpty { null }
    }
}

internal actual fun defaultClientPlatform(): ClientPlatform = ClientPlatform(ClientPlatform.ANDROID)

/** Платформа Android с device-контекстом из контекста приложения. */
internal fun androidClientPlatform(appContext: Context?): ClientPlatform =
    if (appContext == null) {
        defaultClientPlatform()
    } else {
        ClientPlatform(ClientPlatform.ANDROID) { config -> DeviceContext.collect(appContext, config) }
    }

/**
 * Клиент с device-контекстом из [appContext] — форма публичного конструктора 0.3.0–0.5.0
 * (`ApiClient(config, visitorUuid, installationId, httpClient, appContext)`). С 0.6.0 класс
 * живёт в общем коде, где типа `Context` нет, поэтому это функция с тем же именем: импорт
 * `ru.meerbot.sdk.network.ApiClient` подтягивает её вместе с классом, и Kotlin-код вызова не
 * меняется. Вызовы без `appContext` идут в конструктор класса.
 */
fun ApiClient(
    config: MeerBotConfiguration,
    visitorUuid: String,
    installationId: String,
    httpClient: OkHttpClient = ApiClient.defaultHttpClient(),
    appContext: Context?,
): ApiClient = ApiClient(
    config,
    visitorUuid,
    installationId,
    httpClient,
    InMemoryLogoutFlagStore(),
    InMemoryIdentitySeqStore(),
    androidClientPlatform(appContext),
)
