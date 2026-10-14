package ru.meerbot.sdk.internal

import androidx.core.content.FileProvider

/**
 * Свой подкласс [FileProvider], а не сам `androidx.core.content.FileProvider` в манифесте SDK.
 *
 * Манифест библиотеки сливается с манифестом хоста по ИМЕНИ класса провайдера: если хост тоже
 * объявляет `androidx.core.content.FileProvider` (а это стандартная практика), слияние падает
 * на разных `authorities` и `FILE_PROVIDER_PATHS` (так сломалась сборка MeerGuard на 0.6.0).
 * Отдельный класс даёт отдельную запись `<provider>`, и оба провайдера живут рядом.
 */
class MeerBotFileProvider : FileProvider()
