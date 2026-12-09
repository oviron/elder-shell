# Конкуренты, аналоги и первоисточники

## 1. Open-Source проекты (что можно изучить и переиспользовать)

| Проект | Ссылка | Полезные паттерны | Почему не подходит как готовый продукт |
|---|---|---|---|
| **OwnDroid** | https://github.com/BinTianqi/OwnDroid | Эталон Android Enterprise / DPC на Kotlin + Jetpack Compose (`LockTaskModeViewModel.kt`, `UserRestrictionsRepository.kt`, `WorkingModesViewModel.kt`). Точные вызовы `setLockTaskPackages`, `setLockTaskFeatures`, `setStatusBarDisabled`, `clearDeviceOwnerApp`, нюанс `testkey` для ColorOS. | Нет `addPersistentPreferredActivity`, нет автозапуска Lock Task при `BOOT_COMPLETED`, нет HOME-лаунчера. |
| **BaldPhone Neo** | https://github.com/DamianKuzmiak/BaldPhoneNeo | Живой форк на Kotlin под Android 14/15+. Хорошие UX-идеи для пожилых: карточки контактов с действиями WhatsApp, уведомления прямо на главном экране, крупные контролы. | Заменяет системную звонилку своим `InCallService`, имеет лишние меню настроек, без DO/Lock Task сбрасывается OEM-оболочкой. |
| **Elder Launcher** | https://github.com/itsarjunsinh/elder_launcher | Минималистичный UX избранных приложений и контактов, блокировка редактирования. | На Flutter, заброшен с 2022 года (`targetSdk` Android 12), нет Lock Task. |
| **Fossify (Phone / Gallery / Contacts / Messages)** | https://github.com/FossifyOrg | В `Fossify Phone` — паттерн кнопок «Ответить / Отклонить» в одно касание вместо свайпа; в `Fossify Gallery` — чистый локальный просмотр без облака. | У `Phone` на ColorOS/OxygenOS проблемы с экраном блокировки и смахиванием уведомления; в `Gallery` есть удаление и редактор; в `Contacts` нет облачной синхронизации; в `Messages` нет RCS. |
| **TestDPC (Google)** | https://github.com/googlesamples/android-testdpc | Эталон `DeviceAdminReceiver`, `addPersistentPreferredActivity`, `setFactoryResetProtectionPolicy`, `PackageInstaller` от DO. | Инженерная панель, не лаунчер. |

## 2. Коммерческие решения и ориентиры

| Решение | Ссылка | Что взять / ориентир | Ограничения |
|---|---|---|---|
| **Apple Assistive Access** | — | Эталон изоляции внутри белого списка приложений с крупными контрастными кнопками и без системных жестов. | Только iOS; на Android воспроизводим через DO + Lock Task. |
| **BIG Launcher Full** | https://biglauncher.com/manual/en/ | Сетка `3×4` / `3×5`, крупный контраст, PIN на настройки. | Нет Lock Task (шторка/Recents/Настройки открыты), платный (~$41), в WhatsApp открывает только чат, долгое удержание открывает Preferences. |
| **Senior Launcher - Simple Phone** | Google Play (`com.eldo.launcher`) | Плитки контактов с ролями, индикатор батареи, опциональный TTS. | Freemium, нет Lock Task, чувствителен к микро-свайпам при треморе. |
| **Fully Kiosk Universal Launcher** | https://www.fully-kiosk.com/docs/en/configuration/universal-launcher | Полноценный DO + Lock Task, перехват шторки, автостарт. | Ориентирован на веб-стенды (~$11), неудобен для контактов и звонков. |
| **Headwind MDM** | https://dev.h-mdm.com/kiosk-mode/ | Архитектура удалённого управления конфигурацией и APK. | Бесплатная Community Edition не включает Kiosk Mode. |
| **Google Phone (`v248+`)** | https://9to5google.com/2025/09/03/google-phone-incoming-call-gesture/ | Встроенная настройка *Incoming call gesture → Single tap* (кнопки ответа вместо свайпа) без поломки 112 и VoWiFi. | — |

## 3. Первоисточники AOSP 14 и UX-исследования

- **Gerontechnology UX:** NN/g *UX Design for Seniors*, W3C WAI *Older Users and Mobile Accessibility*, Petrovčič et al. / Kobayashi et al. (размеры целей 14–20 мм, dead zones, отказ от свайпов и скрытых меню).
- **AOSP 14:**
  - `LockTaskController.java` / Android Enterprise Dedicated Devices (`setLockTaskFeatures`, поведение `NOTIFICATIONS` и `BLOCK_ACTIVITY_START_IN_TASK`).
  - `BackgroundActivityStartController.java` (исключение BAL для `isDeviceOwner`).
  - `AudioService.java` (`DISALLOW_ADJUST_VOLUME` → `masterMute = true`).
  - `TelecomServiceImpl.java` (`acceptRingingCall`/`endCall` не работают для `call.isSelfManaged()`).
  - `FontScaleConverterFactory.java` (нелинейный `font_scale` до 2.0, порог `sw320dp` при `wm density 540`).
  - `dontkillmyapp.com` (OnePlus background process killer).
