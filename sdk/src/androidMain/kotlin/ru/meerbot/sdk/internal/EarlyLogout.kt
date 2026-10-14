package ru.meerbot.sdk.internal

import android.annotation.SuppressLint
import android.content.Context
import androidx.startup.Initializer
import ru.meerbot.sdk.network.StoreErrorReporter

/**
 * Даёт SDK контекст приложения до `MeerBot.configure(...)` через `androidx.startup`.
 *
 * Нужен ровно для одного: выход, запрошенный до настройки, обязан пережить процесс. Хост,
 * настраивающий SDK лениво (на открытии чата), вызывает `identify(null)` на экране выхода,
 * когда `configure` ещё не было; без диска сигнал умер бы с процессом, и следующий человек на
 * телефоне открыл бы тред прежнего.
 *
 * Инициализатор, а не свой `ContentProvider`: провайдер `androidx.startup` у хоста уже есть
 * (его приносят Compose и lifecycle), и лишний компонент в манифесте с лишним `onCreate` на
 * старте процесса не нужен. В `create` только запоминается контекст — диск не трогается.
 *
 * Хост, отключивший инициализатор (`tools:node="remove"` на `InitializationProvider` или на
 * этой записи `meta-data`), теряет одно: выход до `configure` живёт только в памяти процесса,
 * а в лог уходит `logout_not_persisted`. После `configure` контекст у SDK есть в любом случае.
 *
 * Только основной процесс: провайдер без `android:process` создаётся лишь в нём. В другом
 * процессе приложения (`:remote`) инициализатор не запускается, и выход до первого `configure`
 * в этом процессе тоже живёт только в памяти (`logout_not_persisted`).
 */
internal class MeerBotInitializer : Initializer<Unit> {
    override fun create(context: Context) {
        EarlyLogout.attach(context)
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}

/**
 * Выход, запрошенный до `configure(...)`, на диске (см. [EarlyLogoutFile]).
 *
 * Держит только контекст ПРИЛОЖЕНИЯ (`attach` берёт `applicationContext`): он живёт столько же,
 * сколько процесс, утечки активити здесь нет — как и у `MeerBot`.
 */
@SuppressLint("StaticFieldLeak")
internal object EarlyLogout {
    @Volatile
    private var context: Context? = null

    val file = EarlyLogoutFile(
        // Каталог открывается лениво — в первой записи или чтении, не в инициализаторе.
        directory = { context?.noBackupFilesDir },
        onError = StoreErrorReporter.Default,
    )

    fun attach(context: Context) {
        if (this.context == null) this.context = context.applicationContext
    }
}

internal actual fun earlyLogoutFile(): EarlyLogoutFile = EarlyLogout.file
