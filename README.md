# MeerBot SDK для Android и Windows (Kotlin Multiplatform)

Экран чата с ИИ-ассистентом MeerBot внутри вашего приложения: один Compose-экран для Android
и для desktop (Windows, Compose Multiplatform), потоковые ответы (SSE), подключение менеджера,
вложения, догон истории после обрыва связи.

История и SSE передают цитаты менеджера и две независимые реакции (`reaction` и `managerReaction`). При каждом догоне SDK сверяет до 50 загруженных сообщений, включая предыдущие страницы по кругу. Старый сервер без этих полей не сбрасывает реакции. `MessageAttachments(fileContent = …)` позволяет хосту оформить карточку документа и пользоваться штатным открытием вложения.

Уведомления о смене собеседника доступны как `ChatMessage.routingEvent`; штатный экран показывает их плашкой из строк SDK, а не текстом сервера. В собственном интерфейсе используйте `RoutingEvent.ManagerJoined` и `RoutingEvent.AiResumed` для локализации. SDK объединяет историю и SSE по серверному ID. У таких строк нет действий, они не увеличивают счётчик непрочитанного.

**Статус:** `0.14.0` — Kotlin Multiplatform: таргеты `android` и `desktop` (JVM, Windows).
Работает на собственном канале платформы (`mobile_app`): один ключ, свои эндпоинты, свой
диалог на устройство; выход и смена пользователя отвязывают устройство. Не сделано: Play
Integrity, cert pinning. См. [Границы](#границы-текущей-версии).

Полная документация: [meerbot.ru/docs/mobile-sdk](https://meerbot.ru/docs/mobile-sdk).

> ### ⚠️ Правки — в `agentbot-platform`, не в репозитории `meerbot-android-sdk`
>
> `github.com/NogMeer/meerbot-android-sdk` — **зеркало**. Его содержимое целиком
> перезаписывается срезом каталога `mobile-sdk-android/` из приватного
> `agentbot-platform`, откуда его публикует CI по тегу `android-X.Y.Z` (ручной аналог —
> `scripts/release-android-sdk-mirror.sh`).
>
> Коммит, сделанный прямо в зеркале, обратно не возвращается: следующий выпуск версии
> соберёт срез **без него**, а до того момента релиз будет падать на `non-fast-forward`.
> Уже поправили в зеркале? Верните правки в исходник — из чекаута `agentbot-platform`:
> `scripts/sync-sdk-mirror-back.sh android`.

---

## Требования

- **Kotlin 2.1+** (метаданные SDK собраны Kotlin 2.1.0), JDK 17 для сборки
- Android: 7.0 (API 24) и выше; Jetpack Compose 1.7+ (BOM 2024.10+) или Compose
  Multiplatform 1.7+
- Desktop: Compose Multiplatform 1.7+ (`compose.desktop.currentOs` в приложении), JVM 17;
  поддерживаемая ОС — Windows (на macOS/Linux собирается и работает, но сервер видит её как
  `windows`)
- Аккаунт в кабинете MeerBot с настроенным ассистентом

---

## Установка

С 0.6.0 SDK публикуется тремя артефактами Kotlin Multiplatform (groupId `ru.meerbot` при
локальной сборке):

| artifactId | Что это |
|---|---|
| `sdk` | корневой модуль с Gradle module metadata: Gradle потребителя сам выбирает вариант (Android-AAR или desktop-JAR) |
| `sdk-android` | AAR для Android |
| `sdk-desktop` | JAR для JVM/desktop |

Артефакты собирает **JitPack** — из зеркала `NogMeer/meerbot-android-sdk` по тегу версии,
поэтому в `settings.gradle.kts` нужен репозиторий `https://jitpack.io`. У многомодульной
публикации JitPack группа — `com.github.NogMeer.meerbot-android-sdk`, artifactId — как выше:

```kotlin
// Android-приложение
dependencies {
    implementation("com.github.NogMeer.meerbot-android-sdk:sdk-android:0.14.0")
}

// Desktop (Compose Multiplatform, jvm)
dependencies {
    implementation("com.github.NogMeer.meerbot-android-sdk:sdk-desktop:0.14.0")
}

// KMP-проект с обоими таргетами — корневой модуль в commonMain, вариант выберет Gradle
commonMain.dependencies {
    implementation("com.github.NogMeer.meerbot-android-sdk:sdk:0.14.0")
}
```

> ⚠️ **Координаты JitPack для 0.6.0 предстоит подтвердить пробной публикацией.** До 0.5.0
> публикация была одна, и JitPack отдавал её как `com.github.NogMeer:meerbot-android-sdk:X.Y.Z`.
> Для нескольких публикаций документация JitPack обещает схему
> `com.github.<User>.<Repo>:<artifactId>:<tag>` (и агрегат `com.github.<User>:<Repo>:<tag>`),
> но поддержку Gradle module metadata у KMP-публикаций описывает лишь частично. Прямые
> `sdk-android` / `sdk-desktop` от metadata не зависят и надёжнее корневого `sdk`. Проверить
> после первого тега: открыть `https://jitpack.io/#NogMeer/meerbot-android-sdk/0.6.0` и лог
> сборки — какие артефакты JitPack нашёл в `~/.m2`. Если `content { includeGroup(...) }` у
> потребителя сужен до `com.github.NogMeer`, расширьте его на `com.github.NogMeer.meerbot-android-sdk`.
>
> Локальная сборка артефактов (`./gradlew :sdk:publishToMavenLocal` или
> `:sdk:publishAllPublicationsToBuildDirRepository` → `sdk/build/repo`) — для отладки, см.
> [Публикация](#публикация).

---

## Настройка в кабинете

**Кабинет → Бот → Каналы → Мобильные приложения → Создать**, платформа — Android.
Скопировать показанный один раз ключ `pk_live_…`. Для verified identity — сохранить и
«Секрет для identity-токена» (тоже один раз; потерян — «Перевыпустить секрет identity») и
передать разработчику бэкенда.

Ключ ровно один, «разрешённые домены» заполнять не нужно: это настройка веб-виджета,
а мобильное приложение — отдельный канал со своими эндпоинтами.

---

## Быстрый старт

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        MeerBot.configure(this, apiKey = "pk_live_…")
    }
}

class SupportActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MeerBot.ChatScreen(onClose = { finish() })
            }
        }
    }
}
```

Рукопожатие происходит при первом показе экрана, а не в `configure(...)`: оно заводит запись
устройства, и вызов на старте приложения записал бы «устройство» каждому, кто чат ни разу не
открыл, — это перекосило бы аналитику владельца и его лимиты. Нужен прогрев —
`MeerBot.preconnect()`. Если `configure` не вызвали, `ChatScreen()` покажет явное сообщение
об ошибке, а не пустоту.

Экран берёт цвета из `MaterialTheme.colorScheme` хост-приложения — светлая и тёмная темы и
Material You работают сами. Акцент переопределяется: `MeerBot.ChatScreen(primaryColor = …)`.

### Desktop (Windows)

```kotlin
fun main() {
    MeerBot.configure(
        apiKey = "pk_live_…",
        secureStore = AppSecretsStore,                 // ваше хранилище секретов, см. ниже
        appInfo = MeerBotAppInfo(version = "1.4.2", build = "142"),
    )
    application {
        Window(onCloseRequest = ::exitApplication, title = "Поддержка") {
            MaterialTheme { MeerBot.ChatScreen(showHeader = false) }
        }
    }
}
```

Экран тот же, что на Android. Отличия desktop-варианта:

- **Хранилище секретов даёт хост** — `MeerBotSecureStore { get(key); put(key, value); remove(key) }`.
  SDK не реализует DPAPI/Credential Manager сам и не тянет JNA: передайте тот же механизм,
  которым приложение хранит свои токены. Контракт: `put`/`remove` надёжны к возврату (выход
  пользователя обязан пережить убийство процесса), реализация потокобезопасна, сбой — исключением
  (SDK его не пробрасывает, пишет код в лог и держит значение в памяти), хранилище приватно для
  пользователя ОС. SDK пишет только ключи `meerbot_*` (`meerbot_visitor_uuid`,
  `meerbot_installation_id`, `meerbot_pending_logout`, `meerbot_identity_seq`,
  `meerbot_identity_subject_hash`, `meerbot_last_read_id`, `meerbot_last_seen_id`,
  `meerbot_has_conversation`), и `reset()` стирает только их.
- **Версию приложения даёт хост** — `MeerBotAppInfo(version, build)`: манифеста у JVM-приложения нет.
- Рукопожатие идёт с `platform = "windows"`, `deviceToken` — стабильный идентификатор установки
  `win-<uuid>` (пуш-токена на desktop нет). Device-контекст: `appVersion`/`appBuild` от хоста,
  `model` = `os.name` (`Windows 11`), `osVersion` = `os.version`, `locale`, `timezone`.
- Скрепка открывает системный `java.awt.FileDialog` — только по нажатию; «Фото и видео» фильтрует
  по расширениям изображений и видео, «Файл» — любой. Вложение открывается программой ОС по
  умолчанию (`java.awt.Desktop`) из временного каталога процесса.
- Пушей нет: `handlePush` в desktop-варианте отсутствует. Вместо него — фоновый опрос:

  ```kotlin
  MeerBot.startBackgroundRefresh()                    // раз в 120 с (не чаще 30 с)
  scope.launch {
      MeerBot.incomingMessages.collect { msg ->       // ответ пришёл, пока чат закрыт
          tray.displayMessage("Поддержка", msg.preview, TrayIcon.MessageType.INFO)
      }
  }
  val unread by MeerBot.unreadCount.collectAsState() // бейдж на кнопке «Поддержка»
  ```

  Опрос не делает ни одного запроса, пока у установки нет переписки, и пропускает тики, пока
  экран чата открыт (он догоняет ленту сам). Сбой сети — код в лог, следующая попытка по
  расписанию. Разовый догон — `refresh()`.
- Выход до `configure` живёт только в памяти процесса (хранилище появляется в `configure`).
- Главный поток — поток событий Swing (`Dispatchers.Main` из `kotlinx-coroutines-swing`, его SDK
  приносит сам); методы `ChatController` — только с него.
- Логи — `java.util.logging`, логгер `MeerBot`.

### Вход пользователя (verified identity)

```kotlin
// Токен выпускает ВАШ бэкенд «Секретом для identity-токена» этого приложения
MeerBot.identify(identityToken)   // перед открытием чата, токен только что получен
MeerBot.identify(null)            // только при выходе из аккаунта
MeerBot.identityStatus()          // verified / stale / rejected / not_configured / not_provided
```

Пока токен не передан, посетитель анонимен: инструменты ассистента с доступом к данным
клиента ему недоступны. Провал проверки **не роняет** чат — сессия останется анонимной, а
причина видна в `identityStatus()`, а не только в наших логах.

Токен: HS256, `sub` — строка до 255 символов из авторизации запроса к вашей ручке, обязательные
`iat` и `exp` (не дальше 7 суток), без `vid`. Свежесть (не старше 5 минут) проверяется при
рукопожатии — показ экрана, `preconnect()`, первый запрос после `identify`, обновление сессии, —
а не при `identify`, поэтому токен запрашивается прямо перед открытием чата. 15-минутную сессию
SDK обновляет, когда делает запрос меньше чем за 60 секунд до её истечения, и отправляет
последний токен из `identify`. Пока чат открыт, вызывайте `identify` со свежим токеном не реже
раза в 5 минут и при возврате из фона: сессия, обновлённая со старым токеном, теряет инструменты
с доступом к вашим данным (связь и вебхук остаются). Токен того же `sub` ленту не очищает.

**Выход и смена пользователя (с 0.2.9).** `identify(null)` отвязывает устройство на сервере при
следующем рукопожатии: прежний тред остаётся за прежним пользователем, новый начинается
пустым, лента и черновик очищаются сразу. Любой токен, кроме токена уже применённого
пользователя (другой или нечитаемый `sub`, первый `identify` на установке), отвязывает прежнего и
без выхода; токен того же пользователя ленту не трогает; повторный вход со свежим токеном,
выпущенным после выхода, возвращает прежний тред. Выход пишется на диск синхронно, ещё на потоке
вызывающего, и переживает перезапуск — в том числе запрошенный до `configure`: тогда это файл в
`noBackupFilesDir`, а контекст приложения SDK получает через `androidx.startup`
(`ru.meerbot.sdk.internal.MeerBotInitializer`). Отключили инициализатор — выход до `configure`
живёт только в памяти процесса (`logout_not_persisted` в логе). Сервер, не знающий выхода, сигнал
игнорирует — там устройство остаётся за последним вошедшим, как в 0.2.8. Зовите `null`
**только на настоящем выходе**.

**Потоки (с 0.2.9).** `configure`, `identify`, `reset` и `preconnect` можно звать с любого
потока: действие применяется на главном строго в порядке вызова, с фонового — асинхронно
(`chatController()` сразу после `configure` с фонового потока может вернуть `null`). Методы
`ChatController` — только с главного потока.

### Свой UI поверх нашего состояния

```kotlin
val controller = MeerBot.chatController() ?: return
val state by controller.state.collectAsState()   // messages / mode / sending / connectionError / retryable / draft
controller.setDraft("…")                         // черновик — в state.draft: смена пользователя стирает его с лентой
controller.start()
controller.send("текст")
controller.retry()                               // общий повтор последней ошибки
// На кнопке конкретной строки вызывайте controller.retryMessage(message.id) с локальным id.
controller.refresh()
controller.conversationId                        // непрозрачен, только в паре с каналом
```

В собственном интерфейсе чата вызовите `controller.sendReply(text, attachments, replyToMessageId)`
с серверным номером доступного сообщения. Результат `false` означает, что отправка не началась,
сохраните черновик. Цитата доступна как `ChatMessage.replyTo`. Для реакции вызовите на главном
потоке suspend-метод `controller.setReaction(messageId, emoji)`. Значения из `MessageReactions.allowed`,
снятие через `null`. При ошибке обработайте `MeerBotError`, текущее значение останется в `ChatMessage.reaction`.
Устанавливайте сервер с поддержкой этих полей до обновления приложения. Пересоберите хост и модули,
вызывающие конструктор или `copy` класса `ChatMessage`.

### Строки и локализация

Все тексты экрана — ресурсы Compose Multiplatform с префиксом `meerbot_` (`values` — русский,
`values-en` — английский), едут внутри артефактов SDK. ⚠️ С 0.6.0 переопределить строку
Android-ресурсом с тем же именем **нельзя**: CMP-ресурсы механизма перекрытия не имеют.

Текст ошибки для своего UI — `ChatError.messageRes` / `MeerBotError.messageRes` типа
`org.jetbrains.compose.resources.StringResource` (до 0.6.0 — `@StringRes Int`): в Compose —
`stringResource(error.messageRes)` из `org.jetbrains.compose.resources`, вне Compose —
`getString(error.messageRes)` (suspend).

---

## Уведомления о новых ответах

Своей отправки пушей у платформы нет. Когда менеджер отвечает, MeerBot шлёт **вебхук на ваш
бэкенд** (`manager_reply`, подпись HMAC «Секретом подписи вебхука», поле `external_user_id`) —
и вы адресуете пуш своему пользователю сами, своими средствами. Приложение, получив пуш,
вызывает:

```kotlin
MeerBot.handlePush(remoteMessage.data)   // ключ conversationId — из conversation_id вебхука
```

Открытый экран чата догоняет ленту сам (в том числе при возврате приложения на передний
план), звать `refresh()` на `ON_RESUME` не нужно. Чтобы не будить пользователя уведомлением о
диалоге, который открыт у него на экране, сравните `conversation_id` из вебхука с
`MeerBot.chatController()?.conversationId`.

### Доставлено и прочитано поддержкой (0.14.0)

Для своих сообщений (`role == "user"`): `serverId != null` — ✓ «Доставлено», `message.readBySupport` —
✓✓ «Прочитано». Флаг ставит лента по `ChatState.supportReadThroughId` из `GET messages`: знак только
растёт, сбрасывается при смене пользователя или устройства, применяется и к подгруженным старым
страницам. Старый сервер без поля оставляет только «Доставлено». Новый параметр `ChatMessage` —
хост нужно пересобрать.

Штатный `ChatScreen` рисует это сам: время и отметка внизу своего пузыря (часы → ✓ → ✓✓, у
недоставленного — без отметки), у ответов поддержки — только время, без подписи автора. Смена
собеседника — плашки «Менеджер подключён» / «Снова на связи бот»: по серверным маркерам
`routingEvent`, а без них — по авторам ответов.

### Непрочитанные и новые ответы в приложении (с 0.6.0)

- `MeerBot.unreadCount: StateFlow<Int>` показывает серверный счётчик всего диалога. Старый сервер без
  `unreadCount` сохраняет локальный подсчёт 0.6. Для первого обновления без открытия экрана после
  подтверждения identity вызовите `chatController()?.refreshReceipts()` на главном потоке.
- Свой интерфейс на Compose подключает `VisibleChatReceipts(controller, listState)` после стартового
  позиционирования списка с ключами `ChatMessage.id`. Для другого UI передавайте `markVisibleRead`
  только завершённые ответы, видимые непрерывно 500 мс не менее чем на половину меньшей высоты
  строки и экрана, в активном окне. Снимок `readState` включает границы непрочитанных и подтверждённые ID.

Для ответов и рассылок нужен сервер с поддержкой `receipts=2` в истории и подтверждениях.
Рассылка требует `role=system`, автора `system`, признака `isBroadcast=true` и отсутствия `routingEvent`.
Стандартный экран подтверждает видимые строки через 500 мс. Загрузка истории не считается просмотром.

- `GET messages?receipts=2 -> readState -> видимость -> очередь ID -> POST messages/read?receipts=2 -> readState`.
  Отправка порциями до 50 ID. При сбое очередь повторяется со следующей историей того же диалога.
  Смена пользователя очищает очередь. Первое включение не начисляет старые ответы в счётчик.
- `MeerBot.incomingMessages: SharedFlow<MeerBotIncoming>` — новый ответ, пришедший при
  закрытом экране, ровно один раз (`id`, `preview` ≤ 200 символов, `author` `Operator`/`Assistant`,
  `authorName`, `timestampMs`, `attachmentCount`). На Android его приносят `handlePush`/`refresh()`,
  на desktop — `startBackgroundRefresh()`.
- Экран чата открывается на первом непрочитанном с разделителем «Новые сообщения»; если
  непрочитанных нет — внизу, как раньше.
- Первая лента после установки, обновления SDK или смены пользователя — точка отсчёта: старые
  сообщения новыми не считаются.

Контракт вебхука — [meerbot.ru/docs/mobile-sdk/webhook](https://meerbot.ru/docs/mobile-sdk/webhook).

### Интерактивная рассылка (0.8.0)

`MeerBot.registerIdentity(token)` привязывает устройство, не открывая ленту. Для отправки
персонализированных сообщений дождитесь `IdentityStatus.Verified`. При выходе вызывайте
`MeerBot.identify(null)`. Для своего интерфейса `controller.startLatest()` запрашивает
последние 30 сообщений одной страницей. На время загрузки показывайте индикатор,
при `connectionError` предложите повтор. У верхнего края вызывайте `loadOlder()`
(по 30 строк). `stop()` сохраняет 30 последних серверных сообщений и незавершённые
отправки в памяти до смены пользователя. Обычный `start()` сохраняет режим первого
непрочитанного. Располагайте `QuickReplyButtons` над вводом, ряд сам скрывается
после отправки и появляется при следующем открытии.


```text
register → chat.quickReplies → приветствие → chat/stream (quickReplyId)
история или SSE → reply → chat/stream (button.messageId, button.buttonId)
                → rating → actions → подтверждение выбора
                → link или image.link → onLinkTap + actions (click)
```

В собственном интерфейсе используйте компоненты `ru.meerbot.sdk.ui` внутри
`ChatNotices(onNotice = { ... })`: `QuickReplyButtons(controller)` над полем ввода,
`MessageAttachments(controller, message, onSurface, accent)` и `MessageButtons(controller, message, accent)`
для сообщений. Подпишитесь на `controller.conversationIds` после идентификации устройства.
Быстрые вопросы доступны в `controller.quickReplies`, нажатия передаются методами
`reply(question)`, `reply(messageId, button)`, `rate(messageId, button, score)` и
`trackClick(messageId, id, attachment)`. Встроенные компоненты отправляют их автоматически.

Звёзды соответствуют 1–5, 👎 и 👍 — 1 и 5. Ответ 409 `already_rated` восстанавливает
подтверждённое значение. При ошибке оценки можно повторить выбор. Сбой учёта перехода
записывается в лог SDK и не блокирует ссылку. GIF анимируется на Android с API 24,
WebP с API 28. Desktop, старые версии Android для WebP и режим уменьшения движения
показывают статическое превью.


Ваш бэкенд может сам написать пользователю — текст, картинку или видео и до шести кнопок
(`link`, `reply`, одна `rating`) (`POST /api/v1/mobile/outbound`, контракт — [meerbot.ru/docs/mobile-sdk/webhook](https://meerbot.ru/docs/mobile-sdk/webhook#задача-3-рассылка-пользователю-от-вашего-бэкенда)). В чате такое
сообщение показывается служебным, кнопки — на всю ширину пузыря. Нажатие на кнопку сначала
получает приложение:

```kotlin
MeerBot.onLinkTap = { url ->
    if (url.startsWith("myapp://")) { router.open(url); true } else false // остальное откроет система
}
```

Обработчик зовётся на главном потоке. Вернули `false` или он не задан — ссылку открывает
система (Android — `ACTION_VIEW`, desktop — браузер). Свою схему (`myapp`) сначала добавьте в
кабинете в «Разрешённые схемы кнопок», иначе сервер не примет такую кнопку. Рассылка не
попадает в `unreadCount` и `incomingMessages` — о ней пользователя уведомляет ваш бэкенд.


---

## Что делает SDK

| Возможность | Как работает |
|---|---|
| Потоковый ответ | `POST /api/v1/mobile/chat/stream`, SSE; текст появляется по мере генерации |
| Ответ менеджера | событие `manager_message` в открытом потоке; вне потока — `handlePush`/`refresh()` после вебхука |
| Эскалация | событие `escalation` → `state.mode` переключается, UI это отражает |
| Обрыв связи | частичный текст сохраняется, показывается баннер с «Повторить»; если сервер успел дописать ответ — лента перечитывается через `GET /api/v1/mobile/messages` |
| Протухшая сессия | 15-минутный JWT обновляется прозрачно, запрос повторяется ровно один раз; с 0.2.9 так же — `device_not_found` / `device_claim_missing` |
| Идентификация | `identify(token)` — подпись вашего бэкенда, статус наружу; `identify(null)` — выход |
| Сброс | `MeerBot.reset()` — установка, визитор, лента, токены и неотправленный выход на устройстве |
| Рассылка и кнопки | `manager_message` с `role: "system"` → служебное сообщение с кнопками-ссылками; нажатие — `MeerBot.onLinkTap`, иначе система (с 0.7.0) |

Идентификатор установки и `visitorUuid` хранятся в `EncryptedSharedPreferences` (Android) или
в `MeerBotSecureStore` хоста (desktop); JWT живёт только в памяти — 15 минут, обновляется
рукопожатием.

⚠️ Диалог привязан к **установке приложения**: `MeerBot.reset()` и переустановка начинают
переписку с чистого листа, прежняя останется на старом идентификаторе.

---

## Границы текущей версии

- **Play Integrity / cert pinning** — не реализованы; на бэкенде проверка аттестации тоже
  заглушка (`/api/v1/mobile/attestation` принимает любой непустой токен).
- **Приветствие и заголовок канала** рукопожатие не отдаёт — экран показывает свой дефолт.
- **`ChatMode.Closed`** блокирует ввод; режим приходит вместе с историей.
- Своего Maven у нас нет — артефакты собирает JitPack из зеркала по тегу версии.
- **Desktop:** пушей нет; выход до `configure` не переживает процесс; поддержка ОС заявлена
  только для Windows (`platform = "windows"` на любой ОС).

---

## Разработка

```bash
./gradlew :sdk:assembleRelease :sdk:desktopJar      # сборка библиотеки (Android и desktop)
./gradlew :sdk:testDebugUnitTest :sdk:desktopTest   # unit-тесты на обоих таргетах
./gradlew :sdk:compileDebugAndroidTestKotlinAndroid # компиляция тестов экрана
./gradlew :sdk:connectedDebugAndroidTest            # тесты экрана на устройстве/эмуляторе
./gradlew :sdk:publishToMavenLocal                  # все публикации (sdk, sdk-android, sdk-desktop)
./gradlew :demo:installDebug                        # демо-приложение
```

Общие тесты (`commonTest`) гоняются на ОБОИХ таргетах; завязанные на Android-фейки
(`SharedPreferences`) — в `androidUnitTest`, desktop-специфика — в `desktopTest`.

Тесты не ходят в интернет: транспорт подменяется `MockWebServer`, который умеет отдавать
SSE кусками и рвать соединение посреди потока. Инструментальные тесты проверяют то, что
unit-тесты не видят: что экран действительно подключён к состоянию.

Перед релизом полезно собрать демо в release (`:demo:assembleRelease`) — это единственный
прогон R8 с нашими consumer-правилами, то есть ровно то, что произойдёт у интегратора.

### Структура

```
sdk/src/commonMain/kotlin/ru/meerbot/sdk/      общий код (оба таргета — JVM: OkHttp, java.*)
  internal/MeerBotCore.kt           состояние и порядок операций SDK (за обоими фасадами MeerBot)
  internal/                         очередь главного потока, отметки раннего выхода, хранилище, лог
  network/MeerBotConfiguration.kt   ключ, адрес платформы, статусы identity
  network/ApiClient.kt              рукопожатие, JWT, SSE-поток, история, выход
  network/ClientPlatform.kt         поле platform и device-контекст рукопожатия
  network/IdentityCoordinator.kt    что значит очередной identify: вход, обновление, смена, выход
  network/SseReader.kt              построчный разбор event-stream
  network/ChatStreamEvent.kt        отображение событий сервера в типы SDK
  network/MeerBotError.kt           коды отказов канала и тексты для пользователя
  state/ChatController.kt           поведение: отправка, обрыв, повтор, догон истории
  state/ChatStore.kt                наблюдаемое состояние экрана
  ui/                               Compose: ChatScreen, NotConfiguredScreen; PlatformUi — expect
sdk/src/commonMain/composeResources/ строки (values — ru, values-en)
sdk/src/androidMain/                MeerBot (Context), prefs/Keystore, androidx.startup, Photo Picker,
                                    FileProvider, Toast, device-контекст из PackageInfo
sdk/src/desktopMain/                MeerBot (MeerBotSecureStore, MeerBotAppInfo), FileDialog,
                                    java.awt.Desktop, Skia-декодирование, EDT
demo/                               демо-приложение Android (аналог Example у iOS)
```

### Публикация

Выпуск — тег `android-X.Y.Z` в `agentbot-platform`: `.github/workflows/android-sdk-ci.yml`
прогоняет сборку, unit-тесты, lint, релизную сборку демо и RN-моста, сверяет тег с
`SDK_VERSION` и `CHANGELOG.md` и публикует срез в зеркало с тегом `X.Y.Z` — его и собирает
JitPack.

```bash
scripts/release-android-sdk-mirror.sh 0.14.0 --dry-run   # ручной аналог публикации, только проверки
scripts/release-android-sdk.sh 0.14.0                    # собрать артефакт локально в sdk/build/repo
```

> ⚠️ `scripts/release-android-sdk.sh` до 0.5.0 публиковал единственную публикацию
> (`publishReleasePublicationToBuildDirRepository`) — у KMP такой задачи нет, нужна
> `:sdk:publishAllPublicationsToBuildDirRepository`. Скрипт лежит вне `mobile-sdk-android` и
> правится отдельно.

### Контракт с бэкендом

Источник правды — `agentbot-platform`:
`src/app/api/v1/mobile/{register,chat/stream,messages}/route.ts` и
`src/app/api/v1/mobile/chat/_lib/context.ts`. Контракт SSE у мобильного канала и веб-виджета
общий; iOS SDK работает на том же канале.
