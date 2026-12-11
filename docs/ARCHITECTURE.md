# Техническая архитектура `elder-shell`

## 1. Общие параметры проекта

- **Платформа:** Android 14+ (`minSdk = 34`, `targetSdk = 34`), Stock OEM (включая OxygenOS 14 / ColorOS 14) и AOSP, без root и без разблокировки загрузчика.
- **Стек:** Kotlin, Jetpack Compose (Material 3 с кастомным крупным контрастным UI), Gradle Kotlin DSL (`build.gradle.kts`), мультимодульная или чистая пакетная структура.
- **Единый APK (`elder-shell`):** объединяет **Device Owner (DPC) + HOME-лаунчер + Read-Only просмотрщик фото + `NotificationListenerService` + `CallScreeningService` + фоновый процесс `:svc` (обновление конфига, DO `PackageInstaller`, heartbeat)**.

### Почему один APK вместо связки с `OwnDroid`
По аудиту `OwnDroid` v8.4.1:
- У `OwnDroid` отсутствует `addPersistentPreferredActivity()` (не закрепляет сторонний HOME политикой Device Owner).
- У `OwnDroid` отсутствует автозапуск Lock Task при `BOOT_COMPLETED`.
- На ColorOS/OxygenOS обычная подпись падает при активации DO (требуется `testkey`).
Поэтому целевое решение — один собственный APK, который сам является Device Owner и HOME. *(Запасной вариант: если на конкретной OEM-сборке `dpm set-device-owner` не пройдёт со своим ключом, в `scripts/provision.sh` предусматривается документация для `testkey` или запасного DPC).*

---

## 2. Модули и компоненты

### 2.1. Device Owner & Policy Controller (`dpc`)
- **`ElderDeviceAdminReceiver : DeviceAdminReceiver`**:
  - При активации (и при `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED`) применяет политики:
    - `dpm.addPersistentPreferredActivity(admin, homeIntentFilter, homeComponent)` — вечное закрепление HOME.
    - `dpm.setLockTaskPackages(admin, whitelistPackages)` — белый список разрешённых пакетов.
    - `dpm.setLockTaskFeatures(admin, LOCK_TASK_FEATURE_HOME or LOCK_TASK_FEATURE_SYSTEM_INFO)`.
    - `dpm.setStatusBarDisabled(admin, true)`.
    - `dpm.setKeyguardDisabled(admin, true)` (если не задан пароль/PIN).
    - `dpm.setScreenCaptureDisabled(admin, true)` (по умолчанию включено; временно снимается администратором по таймеру на время сессии удалённой помощи и возвращается при перезагрузке/таймауте).
    - `dpm.setPermittedInputMethods(admin, listOf("com.google.android.inputmethod.latin"))` (фиксирует Gboard, исключает сторонние клавиатуры).
    - `dpm.setFactoryResetProtectionPolicy(admin, policy)` (привязка к админ-аккаунту из конфига против сброса через recovery).
    - `UserManager` ограничения: `DISALLOW_FACTORY_RESET`, `DISALLOW_SAFE_BOOT`, `DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY`, `DISALLOW_UNINSTALL_APPS`, `DISALLOW_MODIFY_ACCOUNTS`, `DISALLOW_ADD_USER`, `DISALLOW_CONFIG_WIFI`, `DISALLOW_CONFIG_CREDENTIALS`, `DISALLOW_CONFIG_DATE_TIME`, `DISALLOW_SYSTEM_ERROR_DIALOGS`, `DISALLOW_USB_FILE_TRANSFER`. **`DISALLOW_INSTALL_APPS` не выставляется** (и снимается, если был выставлен ранее): оно блокирует установку через `PackageInstaller` и самим Device Owner, и Play Store.
    - `dpm.setPermissionGrantState(..., PERMISSION_GRANT_STATE_GRANTED)` для `CALL_PHONE`, `READ_CONTACTS`, `READ_PHONE_STATE`, `READ_MEDIA_IMAGES`, `POST_NOTIFICATIONS` (без системных диалогов и частичного доступа к фото).

### 2.2. Трёхуровневый безопасный откат без сброса
1. **Build flavor `pilot` (`android:testOnly="true"`):** установка через `adb install -t -g`, снятие `adb shell dpm remove-active-admin <pkg>/.dpc.ElderDeviceAdminReceiver`.
2. **Shell `ContentProvider` (`AdminReleaseProvider`):** вызов `adb shell content call --uri content://<pkg>.admin --method release` проверяет `Binder.getCallingUid() == Process.SHELL_UID` (2000), откатывает `clearPackagePersistentPreferredActivities`, сбрасывает критичные ограничения и вызывает `dpm.clearDeviceOwnerApp(packageName)`.
3. **Скрытое меню администратора (Family/Admin Gate):** долгое удержание (3 сек) в заданной зоне угла + ввод PIN (проверка по SHA-256/Argon2id/PBKDF2 хешу из конфига) → временный выход из Lock Task, доступ к системным Настройкам / Wi-Fi, принудительный синк конфига или снятие DO.
- **Страховка при краше:** стоковый системный лаунчер **НЕ скрывать** через `setApplicationHidden`. Если HOME упадёт, система не окирпичится, а политики DO продолжат действовать. `DISALLOW_DEBUGGING_FEATURES` **НЕ включать**.

### 2.3. Белый список `setLockTaskPackages`
Базовый список (расширяется через конфиг):
- Собственный пакет `elder-shell`
- Штатная звонилка (`com.google.android.dialer` или текущий держатель `ROLE_DIALER`) и `com.android.phone` (экстренный 112 / USSD)
- Разрешённые мессенджеры из конфига (например, `org.telegram.messenger`, `com.whatsapp`, `ru.oneme.app`)
- Системные диалоги и медиа: `com.google.android.permissioncontroller`, `com.google.android.providers.media.module`, `com.android.intentresolver`, `com.google.android.documentsui`
- Камера (например, `com.oneplus.camera` или системный обработчик `IMAGE_CAPTURE`)
- Целевые прикладные приложения из плиток `apps` / `moreApps` конфига (мессенджеры, карты, банки и т.д.)

**Строго НЕ включать в белый список:** `com.android.settings`, `com.google.android.gms`, `com.android.vending` (Play Store — он не скрыт, чтобы обновлять `WebView`, но недоступен из Lock Task), браузеры (фишинговые ссылки из SMS и чатов просто не откроются), системный лаунчер.

### 2.4. HOME Activity & Crash Safety (`ui.home`)
- В `AndroidManifest.xml`: `android:lockTaskMode="if_whitelisted"`, `launchMode="singleTask"`, портретная фиксация (`screenOrientation="portrait"`).
- В `onResume()`: если `isDeviceOwner` и `ActivityManager.getLockTaskModeState() == LOCK_TASK_MODE_NONE`, вызывает `startLockTask()`.
- `Direct Boot`: `LOCKED_BOOT_COMPLETED` + `BOOT_COMPLETED` ресиверы.
- `UncaughtExceptionHandler`: логирование краша и перезапуск через `AlarmManager`. Если крашей >3 раз подряд за короткое время → запуск **Safe Fallback Screen** (только базовые плитки звонков без сети и фото).

### 2.5. Страховка входящих звонков и алерт SMS-кодов (`service.ElderNotificationListenerService`)
- При выключенном `LOCK_TASK_FEATURE_NOTIFICATIONS` шторка закрыта, но heads-up при включённом экране может подавляться SystemUI.
- Так как Device Owner освобождён от Background Activity Launch (BAL) в AOSP 14 (`BackgroundActivityStartController.java`), `NotificationListenerService` слушает `CallStyle` / `Notification.CATEGORY_CALL` от звонилки и мессенджеров:
  - Поднимает полноэкранную крупную карточку входящего звонка поверх любого приложения.
  - Кнопки «Ответить» / «Отклонить» вызывают `PendingIntent` из `Notification.EXTRA_ANSWER_INTENT` / `Notification.EXTRA_DECLINE_INTENT` (или action-кнопок уведомления) с `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)`. Это корректно работает и для сотовых, и для VoIP-звонков, и для второго входящего.
- Перехват SMS с OTP/кодами подтверждения: показывает полноэкранный красный баннер «ЭТОТ КОД НИКОМУ НЕ ГОВОРИТЕ» и ставит в очередь телеметрии **только факт события** (без текста SMS и без самого кода).

### 2.6. Антиспам и антифрод звонков (`service.ElderCallScreeningService`)
- Роль `ROLE_CALL_SCREENING` (выдаётся при провижининге через `cmd role add-role-holder`).
- Контакты проходят со звуком (сервис их даже не получает).
- Разбор номера (`parseNumber`) отделён от решения (`CallScreeningPolicy`): `+7…`, `8…`, `7…` (11 цифр) и 10 цифр без `+` приводятся к `+7XXXXXXXXXX`; короткие сервисные номера из 3–6 цифр (`900`, `0611`) считаются локальными, а не скрытыми; диапазоны Казахстана `+7 0xx`, `+7 6xx`, `+7 7xx` отделяются от РФ и считаются иностранными (окно «Жду звонка» на них не действует). Доверенные номера и контакты проходят всегда.
- Вне окна «Жду звонка»:
  - Скрытые и иностранные номера (включая Казахстан) → `setDisallowCall(true)` + `setRejectCall(true)`.
  - Незнакомые локальные номера → `setDisallowCall(true)` (без звука и без всплывающего экрана, с записью в журнал и событием в телеметрию; не использовать `setSilenceCall`, так как при включённом экране Telecom всё равно показывает окно звонка).
- Внутри окна «Жду звонка · 60 мин» → звонок пропускается, но на карточке вызова выводится красная плашка «НЕЗНАКОМЫЙ НОМЕР. Не называйте коды».

### 2.7. Фоновый процесс `:svc` (`service.SyncAndTelemetryService`)
- Работает в отдельном процессе `:svc` как `ForegroundService` (`foregroundServiceType="specialUse"`), чтобы падение UI не убивало телеметрию и синк.
- Загружает подписанный Ed25519 `config.json` и `update-manifest.json` раз в 15 минут (WorkManager / alarm-цикл).
- Устанавливает обновления через `PackageInstaller` от DO с `setRequireUserAction(USER_ACTION_NOT_REQUIRED)`.
- Отправляет heartbeat и буферизованные на диске события.

---

## 3. Запрещённые паттерны (жёсткие инварианты AOSP 14)

1. **НЕ использовать `UserManager.DISALLOW_ADJUST_VOLUME`:** в AOSP 14 (`AudioService.java`) он включает `masterMute = true` и полностью глушит весь звук на телефоне.
2. **НЕ включать `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK`:** ломает выбор фото (`media.module`), камеру и диалоги разрешений (`permissioncontroller`) внутри разрешённых мессенджеров.
3. **НЕ реализовывать `InCallService` и НЕ использовать `TelecomManager.acceptRingingCall()` / `endCall()`:** ломает экстренные вызовы 112 / VoWiFi, не работает для VoIP (`call.isSelfManaged()`) и сбрасывает активный вызов при втором входящем.
4. **НЕ использовать `AccessibilityService`:** триггерит антифрод банковских приложений и хрупко ломается при обновлениях мессенджеров.
5. **`incall_power_button_behavior = 1`, НЕ `2` (hang up):** пожилые случайно сбрасывают разговор при попытке разбудить экран кнопкой питания. Значение `0` в AOSP недопустимо.
6. **НЕ скрывать Play Store и системный лаунчер через `setApplicationHidden`:** скрытый Play блокирует обновление WebView и приводит к тупику при принудительном устаревании WhatsApp; скрытый системный лаунчер убирает страховку при краше HOME.
7. **НЕ выставлять `UserManager.DISALLOW_INSTALL_APPS`:** блокирует `PackageInstaller` самого Device Owner и обновления из Play.
