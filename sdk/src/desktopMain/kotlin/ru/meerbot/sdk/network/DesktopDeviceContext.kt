package ru.meerbot.sdk.network

import java.util.Locale
import java.util.TimeZone

/**
 * Device-контекст desktop для тела `register`. Источник — системные свойства JVM, версия
 * приложения — от хоста (`MeerBotAppInfo` → [MeerBotConfiguration.appVersion]/`appBuild`).
 *
 * `model` — имя ОС (`Windows 11`), `osVersion` — её версия (`10.0`): модели «устройства» у ПК
 * нет, а кабинету нужна метка платформы вида «Windows <версия>».
 */
internal object DesktopDeviceContext {

    fun collect(
        configuration: MeerBotConfiguration,
        property: (String) -> String? = System::getProperty,
    ): Map<String, String?> = linkedMapOf(
        "appVersion" to configuration.appVersion,
        "appBuild" to configuration.appBuild,
        "model" to property("os.name"),
        "osVersion" to property("os.version"),
        "locale" to runCatching { Locale.getDefault().toLanguageTag() }.getOrNull(),
        "timezone" to runCatching { TimeZone.getDefault().id }.getOrNull(),
    )
}

internal actual fun defaultClientPlatform(): ClientPlatform = ClientPlatform(ClientPlatform.WINDOWS)

/** Платформа `windows` с device-контекстом desktop. */
internal fun desktopClientPlatform(): ClientPlatform =
    ClientPlatform(ClientPlatform.WINDOWS) { config -> DesktopDeviceContext.collect(config) }
