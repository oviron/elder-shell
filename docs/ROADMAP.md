# Роадмап и план автономной разработки (`M0`–`M4`)

Разработка разделена на **облачную/автономную фазу** (полная реализация, тестирование, сборка APK и скриптов) и **фазу приёмки на физическом устройстве**.

---

## Что делает облачный воркер (автономно в репозитории)

### Этап A — Каркас проекта и DPC + Откат (`M1`)
1. Создать Android Gradle-проект (Kotlin, `minSdk = 34`, `targetSdk = 34`, Jetpack Compose, Gradle KTS, AndroidX, kotlinx-serialization, Tink/BouncyCastle или стандартный `java.security` Ed25519 для Android API 34+, WorkManager, Robolectric/JUnit5/MockK).
2. Реализовать `dpc`:
   - `ElderDeviceAdminReceiver` (`DeviceAdminReceiver`) с полным набором политик (`ARCHITECTURE.md` §2.1).
   - `PolicyManager`: `addPersistentPreferredActivity`, `setLockTaskPackages`, `setLockTaskFeatures(HOME | SYSTEM_INFO)`, `setStatusBarDisabled(true)`, `setKeyguardDisabled(true)`, `setScreenCaptureDisabled(true)`, `setPermittedInputMethods`, `setFactoryResetProtectionPolicy`, `UserRestrictions` (**без `DISALLOW_ADJUST_VOLUME`** и **без `BLOCK_ACTIVITY_START_IN_TASK`**!).
   - Трёхуровневый откат: `pilot` build flavor (`android:testOnly="true"`), `AdminReleaseProvider` (`Binder.getCallingUid() == Process.SHELL_UID`), админ-меню с проверкой PIN.
3. Реализовать `BootReceiver` (`LOCKED_BOOT_COMPLETED`, `BOOT_COMPLETED`) и `CrashGuard` (`UncaughtExceptionHandler` + Safe Fallback Screen при >3 крашах подряд).

### Этап B — UI, моторика, фото и звонки (`M2`)
1. `HomeActivity` (`lockTaskMode="if_whitelisted"`, `onResume` → `startLockTask()`):
   - Ряд избранных контактов + 2 колонки крупных плиток с иконками приложений (до 4 рядов) и плитка «Ещё» по `config.json`.
   - Красная плашка при `ringerMode != RINGER_MODE_NORMAL` или активном DND.
   - Индикатор заряда (<20 % / <10 %) и крупное время/дата.
2. `TremorTouchModifier` / `TouchGuard`: `ACTION_UP` в пределах плитки (48 dp), `<80 мс` отбрасывается, мультитач/большой `touchMajor` отбрасывается, cooldown `1500 мс`, виброотклик.
3. Экран подтверждения звонка (`CallConfirmScreen`): смещённая зелёная кнопка «ПОЗВОНИТЬ», кнопка «ОТМЕНА», автозакрытие 10 с.
4. `TileActionLauncher`: поддержка `CALL_PHONE`, `WHATSAPP_*` / `TELEGRAM_*` (через `ContactsContract.Data` с фоллбэком на `wa.me` / `tg://`), `LAUNCH_APP`, `EMERGENCY_DIAL`.
5. `ReadOnlyPhotosActivity`: просмотр `MediaStore.Images.Media` крупными кнопками «Назад» / «Вперёд» без удаления и редактирования.
6. `ElderNotificationListenerService` + `IncomingCallOverlayActivity`: перехват `CallStyle` / `CATEGORY_CALL`, запуск поверх экрана благодаря DO BAL-привилегии, вызов `EXTRA_ANSWER_INTENT` / `EXTRA_DECLINE_INTENT` с `MODE_BACKGROUND_ACTIVITY_START_ALLOWED`.
7. `PocketGuard`: подписка на `TYPE_PROXIMITY` (>1.5 с → `dpm.lockNow()`), игнор 300 мс после `ACTION_SCREEN_ON`.

### Этап C — Антифрод, удалённый конфиг, обновлятор и `:svc` (`M3`)
1. `ElderCallScreeningService` (`CallScreeningService`): пропуск доверенных и контактов; вне окна «Жду звонка» — `setDisallowCall(true)` для незнакомых и скрытых номеров; внутри окна (60 мин, ≤3/сутки, только `+7`) — пропуск с флагом для предупреждающей плашки.
2. Детектор SMS с OTP/кодами в `ElderNotificationListenerService` → красный экран предупреждения + событие в очередь (без текста/кода).
3. `SignedConfigManager`: загрузка `config.json`, проверка подписи Ed25519 (используя `Signature.getInstance("Ed25519")` в Android API 33+), защита от downgrade (`version`), откат к last-known-good.
4. `SilentPackageUpdater`: загрузка `update.json` + проверка Ed25519 + SHA-256 + установка через `PackageInstaller` (`USER_ACTION_NOT_REQUIRED`).
5. Процесс `:svc` (`SyncAndTelemetryService`): FGS `specialUse`, буфер событий в локальном хранилище, периодический heartbeat.
6. Удалённое управление: подписанные команды (`commands.json`), сеанс поддержки (беспроводная отладка на время сеанса → `scrcpy` через обратные каналы домашнего роутера), сервер `server/elder_hub.py` и CLI `scripts/elderctl.py` (CONFIG-AND-TELEMETRY-SPEC §4).

### Этап D — Скрипты провижининга и автоматические проверки (`M0/M4` подготовка)
1. Скрипты в `scripts/`:
   - `scripts/provision.sh` — пошаговый безопасный скрипт установки через ADB (`install -t -g`, `dpm set-device-owner`, выдача `CALL_SCREENING` роли и `allow_listener`, применение системных настроек ввода/дисплея с флагами `--dry-run`).
   - `scripts/verify.sh` — read-only диагностика состояния устройства по ADB (`dpm list-owners`, `mLockTaskModeState`, `navigation_mode`, `font_scale`, `wm density`, `role`, `appops`).
   - `scripts/sign-config.py` (или `.kt`/CLI) — утилита генерации Ed25519-ключей и подписи `config.json` / `update.json`.
2. Тестовое покрытие (без физического устройства):
   - Unit-тесты и Robolectric-тесты на: `SignedConfigManager` (подпись Ed25519, downgrade, битый JSON), `CallScreeningPolicy` (все кейсы: контакты, `+7` вне окна, `+7` в окне, лимит 3/сутки, скрытый номер), `TremorTouchLogic` (<80 мс, уход >48 dp, мультитач, cooldown), `PolicyManager` (проверка, что `DISALLOW_ADJUST_VOLUME` и `BLOCK_ACTIVITY_START_IN_TASK` **НЕ** передаются), `TelemetryQueue`, `SmsOtpDetector`.
   - `./gradlew lintDebug` и `./gradlew assembleDebug` (а также `assemblePilotDebug` если есть flavor).

---

## Что выполняется на реальном устройстве после сборки (`M0` + `M4` приёмка)

1. Проверка регистрации целевой SIM в сотовой сети без Wi-Fi и проверка звонков WhatsApp/Telegram через домашний роутер.
2. Очистка аккаунтов (или сброс) и проверка `adb shell dpm set-device-owner` на `OxygenOS 14` (`scripts/provision.sh`).
3. Проверка `LOCKED` Lock Task после холодной перезагрузки и разряда в 0.
4. Прогон живых входящих звонков (сотовая, VoWiFi, WhatsApp, Telegram, второй входящий) на погашенном экране, на HOME и внутри чата с клавиатурой; дамп `dumpsys notification --noredact`.
5. Проверка 112, выбора фото/камеры внутри мессенджеров, карманного теста (`TYPE_PROXIMITY`), калибровки `wm density` (480–504) + `font_scale` (1.2–1.25) и чехла под Alert Slider.
6. 48-часовой прогон автономности и доставки телеметрии.
