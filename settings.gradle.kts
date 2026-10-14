// Корень Gradle-проекта MeerBot SDK (Kotlin Multiplatform: Android + Windows/JVM desktop).
//
// Проект намеренно автономен от монорепо: `mobile-sdk-android` уезжает потребителю как
// Maven-артефакты `ru.meerbot:sdk` (+ `sdk-android`, `sdk-desktop`), а не как папка внутри
// agentbot-platform. Имя каталога и зеркала историческое — desktop живёт здесь же.

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "meerbot-android-sdk"

include(":sdk")
include(":demo")
