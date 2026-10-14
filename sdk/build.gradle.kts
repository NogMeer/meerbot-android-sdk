// MeerBot SDK — Kotlin Multiplatform: Android (`androidTarget`) и Windows/JVM (`jvm("desktop")`).
//
// Публичный контракт совпадает с iOS Swift SDK (docs/mobile-sdk/api-reference.md).
//
// Оба таргета — JVM, поэтому `commonMain` здесь фактически «общий JVM»: в нём живут OkHttp,
// java.io/java.util и org.json (у Android он в самой платформе, у desktop — зависимостью
// desktopMain). Платформенное — expect/actual и интерфейсы: хранилище секретов, контекст
// устройства, главный поток, выбор и открытие файлов.
//
// Чего здесь СОЗНАТЕЛЬНО нет:
//   • firebase-messaging — SDK принимает уже готовую полезную нагрузку пуша (`handlePush`),
//     а не тянет Firebase в каждое приложение-потребителя вместе с google-services.
//   • play:integrity — серверная аттестация (`/api/v1/mobile/attestation`) сегодня заглушка,
//     класть клиентскую половину «на веру» нельзя.
//   • JNA и прочие нативные зависимости на desktop — хранилище секретов даёт хост
//     (`MeerBotSecureStore`), SDK не лезет в DPAPI/Keychain сам.

import org.jetbrains.compose.ExperimentalComposeLibrary
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}

val sdkVersion: String = providers.gradleProperty("SDK_VERSION").get()

// Координаты переопределяемы СБОРЩИКОМ: JitPack собирает зеркало сам и передаёт
// `-Pgroup=…` и `-Pversion=<тег>`. Зашей мы `ru.meerbot` намертво — артефакты легли бы в
// mavenLocal под чужой группой, JitPack не нашёл бы их и отдал интегратору «artifact not
// found» вместо библиотеки. artifactId задаёт KMP-плагин по имени модуля: `sdk` (корневая
// публикация с Gradle module metadata), `sdk-android`, `sdk-desktop`.
group = providers.gradleProperty("group").getOrElse("ru.meerbot")
version = providers.gradleProperty("version").getOrElse(sdkVersion)

// Версия SDK для кода: единственный источник — SDK_VERSION в gradle.properties. Раньше её
// разносил Android BuildConfig, которого у общего кода нет, — теперь генерируемый файл
// commonMain (оттуда MeerBot.VERSION и заголовок X-SDK-Version на обеих платформах).
val generateSdkVersion by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/meerbotVersion/commonMain/kotlin")
    val version = sdkVersion
    inputs.property("version", version)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("ru/meerbot/sdk/internal/SdkBuildInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |// Сгенерировано задачей generateSdkVersion из SDK_VERSION (gradle.properties). Не править.
            |package ru.meerbot.sdk.internal
            |
            |internal const val SDK_VERSION: String = "$version"
            |""".trimMargin(),
        )
    }
}

kotlin {
    androidTarget {
        publishLibraryVariants("release")
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateSdkVersion)
            dependencies {
                // Типы Compose — в публичном API (`ChatScreen`, `Modifier`, `Color`), текст ошибки —
                // `StringResource`, поэтому api, а не implementation.
                api(compose.runtime)
                api(compose.ui)
                api(compose.components.resources)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation("org.jetbrains.compose.material:material-icons-core:1.7.3")

                // Жизненный цикл экрана: догон ленты останавливается в фоне и возобновляется при
                // возврате (на desktop — свёрнутое/показанное окно).
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.8.4")

                // @MainThread / @VisibleForTesting в общем коде.
                implementation("androidx.annotation:annotation:1.8.0")

                // Корутины объявлены явно: StateFlow контроллера — в публичном API.
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

                // Networking. OkHttpClient — параметр публичного `configure`, поэтому api.
                api("com.squareup.okhttp3:okhttp:4.12.0")
                implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
            }
        }

        commonTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation("junit:junit:4.13.2")
            implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
        }

        androidMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

            // Системный Photo Picker и выбор файла — ActivityResult API, без разрешений.
            implementation("androidx.activity:activity-compose:1.8.2")

            // Контекст приложения до configure (выход до настройки переживает процесс). Новой
            // ноши для хоста нет: ровно эта версия уже приезжает транзитивом (compose → emoji2 /
            // lifecycle-process), объявлена явно, потому что SDK на неё опирается сам.
            implementation("androidx.startup:startup-runtime:1.1.1")

            // FileProvider для открытия скачанного вложения системным просмотрщиком.
            implementation("androidx.core:core:1.12.0")

            // visitorUuid хранится в зашифрованных prefs. Версия стабильная: тащить alpha-крипту
            // в чужое приложение нельзя.
            implementation("androidx.security:security-crypto:1.1.0")
        }

        val androidUnitTest by getting {
            dependencies {
                // В unit-тестах android.jar отдаёт org.json заглушками (все методы null/0), поэтому
                // разбор ответов проверялся бы вхолостую. Настоящая реализация — отсюда.
                implementation("org.json:json:20240303")
            }
        }

        val androidInstrumentedTest by getting {
            dependencies {
                implementation("androidx.compose.ui:ui-test-junit4:1.7.5")
                implementation("androidx.compose.ui:ui-test-manifest:1.7.5")
                implementation("androidx.test.ext:junit:1.1.5")
                implementation("androidx.test:runner:1.5.2")
                implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
            }
        }

        val desktopMain by getting {
            dependencies {
                // Библиотеке — только общий desktop-артефакт Compose (без нативного skiko под
                // конкретную ОС): ОС выбирает приложение, подключая compose.desktop.currentOs.
                implementation(compose.desktop.common)
                // `Dispatchers.Main` на desktop — поток событий Swing (на нём же живёт Compose).
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
                // У Android org.json — часть платформы, у JVM его нет.
                implementation("org.json:json:20240303")
            }
        }

        val desktopTest by getting {
            dependencies {
                @OptIn(ExperimentalComposeLibrary::class)
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

compose.resources {
    // Res — деталь SDK: наружу текст уходит только типом StringResource.
    publicResClass = false
    packageOfResClass = "ru.meerbot.sdk.resources"
    generateResClass = always
}

android {
    namespace = "ru.meerbot.sdk"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // Тесты сетевого слоя гоняют реальный OkHttp против MockWebServer, но трогают
            // android.util.Log — без этого он бросает "not mocked".
            isReturnDefaultValues = true
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("MeerBot SDK")
            description.set("Чат поддержки MeerBot для Android и Windows: Compose Multiplatform-экран и клиент платформы")
            url.set("https://meerbot.ru")
            licenses {
                license {
                    name.set("Proprietary")
                    url.set("https://meerbot.ru")
                }
            }
        }
    }
    repositories {
        // Публикация по умолчанию — в локальный каталог сборки: артефакт можно проверить
        // и подписать до заливки. Внешний Maven подключается переменными окружения
        // (см. scripts/release-android-sdk.sh).
        maven {
            name = "buildDir"
            url = uri(layout.buildDirectory.dir("repo"))
        }
    }
}
