// Корневой проект: только объявление версий плагинов, кода здесь нет.
//
// Связка версий — как у потребителя MeerGuard: Kotlin 2.1.0 + Compose Multiplatform 1.7.3.
// AGP 8.5.0 оставлен: Kotlin 2.1.0 поддерживает AGP 7.3.1–8.7.x, а Gradle 8.7 (wrapper) —
// в диапазоне и AGP 8.5, и Kotlin 2.1.0 (7.6.3–8.10).

plugins {
    id("com.android.library") version "8.5.0" apply false
    id("com.android.application") version "8.5.0" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
    id("org.jetbrains.compose") version "1.7.3" apply false
}
