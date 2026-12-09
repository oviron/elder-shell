# Контракт репозитория `elder-shell`

`elder-shell` — Android-приложение (Kotlin, Android 14+ / SDK 34+) формата **Device Owner (DPC) + фиксированный HOME-лаунчер в Lock Task Mode** для создания максимально простого и защищённого телефона для пожилого пользователя на штатной прошивке (без root).

Личный контекст устройства, приватная инфраструктура и журналы исследования лежат в `.meta/README.md` (исключено из git).

## Ключевые технические инварианты

Эти ограничения проверены по исходникам AOSP 14 и должны соблюдаться во всей разработке:
1. **`DISALLOW_ADJUST_VOLUME` запрещён:** в AOSP 14 (`AudioService.java`) это ограничение принудительно выставляет `masterMute = true` и полностью отключает звук.
2. **`LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` не включать:** в Lock Task без этого флага работают выбор фото (`media.module`), камера и диалоги разрешений (`permissioncontroller`) внутри мессенджеров; с ним они блокируются.
3. **Свой `InCallService` не писать:** бэкендом телефонии и 112 остаётся штатный `Google Dialer` (`Single tap`), а `TelecomManager.acceptRingingCall()`/`endCall()` не используются (не работают для VoIP `isSelfManaged()` и опасны при втором входящем). Для страховки входящих при закрытой шторке используется `NotificationListenerService` + `EXTRA_ANSWER_INTENT` / `EXTRA_DECLINE_INTENT` (DO освобождён от BAL в `BackgroundActivityStartController`).
4. **Откат DO обязателен на этапе разработки:** сохранять 3 уровня выхода без сброса (`android:testOnly="true"`, shell `ContentProvider` с проверкой `Binder.getCallingUid() == 2000`, скрытое меню администратора под PIN) и **не скрывать** стоковый лаунчер.
5. **`incall_power_button_behavior` выключен:** кнопка питания не должна сбрасывать разговор.
6. **Play Store не скрывать (если стоит):** выключать глобальное автообновление, оставляя автообновление только для `WebView`/Chrome, иначе мессенджеры принудительно устаревают и упираются в тупик.

## Карта источников

- Архитектура и инварианты реализации: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- Спецификация UI, моторики, карманной защиты и системных настроек: [docs/UX-AND-MOTOR-SPEC.md](docs/UX-AND-MOTOR-SPEC.md)
- JSON-схемы Ed25519-конфига, обновлений и телеметрии: [docs/CONFIG-AND-TELEMETRY-SPEC.md](docs/CONFIG-AND-TELEMETRY-SPEC.md)
- Роадмап автономной разработки и приёмки: [docs/ROADMAP.md](docs/ROADMAP.md)
- Конкуренты и первоисточники AOSP 14: [docs/COMPETITORS-AND-REFERENCES.md](docs/COMPETITORS-AND-REFERENCES.md)
- Личный локальный контекст (опционально, вне git): `.meta/README.md`

## Проверки

- Пока код не создан: проверка приватности публичных файлов перед коммитом (`git ls-files`, `git check-ignore .meta`).
- После создания Android-проекта: `./gradlew testDebugUnitTest`, `./gradlew lintDebug`, `./gradlew assembleDebug`, проверка скриптов `bash -n scripts/*.sh`.
- На физическом устройстве (после облачной сборки): установка через `adb install -t -g`, `dpm set-device-owner`, `dumpsys activity activities | grep mLockTaskModeState` (`LOCKED`), тест входящих/исходящих звонков в Lock Task.
