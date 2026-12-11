# Спецификация конфигурации и телеметрии (`elder-shell`)

## 1. Подписанный удалённый конфиг (`config.json` + Ed25519)

Конфиг хранится локально в защищённом хранилище приложения и периодически обновляется по HTTPS.
При каждой загрузке проверяется:
1. Подпись Ed25519 (`X-Signature` над точными байтами тела ответа) публичным ключом, зашитым в APK (`BuildConfig.CONFIG_PUBLIC_KEY`, Base64 DER SubjectPublicKeyInfo). Проверка выполняется чистой Java-реализацией BouncyCastle (`Ed25519Signer`), не зависящей от JCA-провайдера Conscrypt на конкретной прошивке; на устройстве покрыта `androidTest/Ed25519DeviceTest`. Ключи, подпись и валидация схемы: `scripts/sign-config.py generate-key | sign`.
2. Монотонный `version` (`newVersion >= currentVersion`, защита от downgrade-атаки).
3. Валидность схемы: есть способ позвонить (контакт, плитка `DIALER` или `EMERGENCY_DIAL`), главный экран помещается без прокрутки (плитки + «Ещё» ≤ `columns × 4`, «Ещё» ≤ `columns × 4`, контактов ≤ 4), подписи ≤ 24 символов, id уникальны.

При любой ошибке проверки остаётся **last-known-good** локальная копия (при первом запуске используется встроенный дефолтный конфиг из `assets/default_config.json`).

### Схема `config.json`
```json
{
  "version": 12,
  "updatedAt": "2026-12-09T12:00:00Z",
  "adminPinHash": "pbkdf2-sha256$200000$<base64 salt>$<base64 hash>",
  "telemetry": {
    "endpointUrl": "https://example.invalid/api/v1/telemetry",
    "configUrl": "https://example.invalid/api/v1/config.json",
    "updateManifestUrl": "https://example.invalid/api/v1/update.json",
    "heartbeatIntervalMinutes": 15,
    "authToken": "bearer-token-per-device"
  },
  "lockTask": {
    "allowedPackages": [
      "com.google.android.dialer",
      "com.android.phone",
      "org.telegram.messenger",
      "com.whatsapp",
      "ru.oneme.app",
      "com.google.android.permissioncontroller",
      "com.google.android.providers.media.module",
      "com.android.intentresolver",
      "com.google.android.documentsui",
      "com.oneplus.camera"
    ],
    "screenCaptureDisabled": true,
    "screenCaptureUnlockUntilEpochMs": 0
  },
  "antiFraud": {
    "callScreeningEnabled": true,
    "waitCallWindowMinutes": 60,
    "waitCallMaxPerDay": 3,
    "remoteWaitCallUntilEpochMs": 0,
    "allowedCountryPrefix": "+7",
    "trustedNumbers": ["+79990001122"],
    "smsCodeAlertEnabled": true
  },
  "network": {
    "alwaysOnVpnPackage": ""
  },
  "ui": {
    "columns": 2,
    "requireCallConfirmation": true,
    "confirmTimeoutSeconds": 10,
    "tremorMinDurationMs": 80,
    "tremorMoveSlopDp": 48,
    "clickCooldownMs": 1500
  },
  "contacts": [
    {
      "id": "son",
      "name": "Сын",
      "phone": "+79990001122",
      "photoUrl": "https://example.invalid/photos/son.jpg",
      "photoSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      "colorHex": "#1D4ED8"
    }
  ],
  "apps": [
    {"id": "dial", "type": "DIALER", "label": "Телефон", "colorHex": "#16A34A"},
    {"id": "whatsapp", "type": "LAUNCH_APP", "label": "WhatsApp", "packageName": "com.whatsapp", "colorHex": "#15803D"},
    {"id": "photos", "type": "BUILT_IN_PHOTOS", "label": "Фото", "colorHex": "#1D4ED8"},
    {"id": "camera", "type": "CAMERA", "label": "Камера", "colorHex": "#4B5563"},
    {"id": "magnifier", "type": "BUILT_IN_MAGNIFIER", "label": "Лупа", "colorHex": "#111827"}
  ],
  "moreApps": [
    {"id": "calculator", "type": "CALCULATOR", "label": "Калькулятор", "colorHex": "#374151"},
    {"id": "wait-call", "type": "WAIT_FOR_CALL_TOGGLE", "label": "Жду звонка", "colorHex": "#C2410C"},
    {"id": "emergency", "type": "EMERGENCY_DIAL", "label": "SOS 112", "colorHex": "#B91C1C"}
  ]
}
```

### PIN администратора (`adminPinHash`)
- Формат: `pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>` (PBKDF2-HMAC-SHA256, 256 бит, `iterations` 100 000–1 000 000, соль 16–64 байта). Генерация: `scripts/sign-config.py hash-pin` (PIN вводится без эха, соль случайная).
- Пустой `adminPinHash` закрывает админ-меню. Исключение — только сборка `pilotDebug`: в ней `BuildConfig.PILOT_ADMIN_PIN_HASH` содержит тестовый PIN `2468` для эмулятора; во всех остальных вариантах, включая `production`, это поле пустое.
- Блокировка перебора (`AdminPinGate`, хранится в device-protected `SharedPreferences`, переживает закрытие диалога и перезапуск процесса): 3–4 ошибки → 30 с, 5–6 → 5 мин, 7+ → 15 мин; успешный вход сбрасывает счётчик.

### Главный экран: `contacts`, `apps`, `moreApps`
- `contacts` — до 4 избранных людей в ряду сверху. Тап → экран подтверждения с одной кнопкой «ПОЗВОНИТЬ» (сотовый звонок через `ACTION_CALL`). Номера контактов автоматически считаются доверенными для `CallScreeningService`. Звонки мессенджеров в карточку не встраиваются.
- `apps` — крупные плитки главного экрана (`ui.columns` = 2 или 3 колонки, до 4 рядов, включая плитку «Ещё»).
- `moreApps` — плитки за «Ещё» (тот же размер, до `columns × 4`). Плитка «Ещё» появляется сама, если список не пуст.
- `network.alwaysOnVpnPackage` — пакет VPN-приложения, которое Device Owner закрепляет как always-on (без lockdown: упавший VPN не отрезает сотовые данные). Пусто — VPN не трогается.

### Поддерживаемые типы плиток (`TileType`)
- `LAUNCH_APP` — разрешённое приложение по `packageName` (`getLaunchIntentForPackage`); пакет автоматически попадает в `lockTaskPackages`.
- `DIALER` / `CAMERA` / `CALCULATOR` — системные звонилка, камера и калькулятор, пакет определяется на устройстве (`TelecomManager.defaultDialerPackage`, `IMAGE_CAPTURE`, `CATEGORY_APP_CALCULATOR`), поэтому один конфиг подходит OxygenOS, Pixel и эмулятору.
- `BUILT_IN_PHOTOS` — встроенный Read-Only просмотрщик фото (`MediaStore`).
- `BUILT_IN_MAGNIFIER` — встроенная лупа (камера, увеличение, свет, стоп-кадр).
- `EMERGENCY_DIAL` — системный экран экстренного вызова (`ACTION_DIAL` с `tel:112`).
- `WAIT_FOR_CALL_TOGGLE` — активация окна ожидания незнакомого звонка (60 мин, ≤3/сутки).
- `colorHex` — фон встроенного глифа или буквенной заглушки, пока приложение не установлено.

---

## 2. Манифест обновлений (`update.json` + Ed25519)

Используется процессом `:svc` для тихой установки/обновления `elder-shell` и разрешённых сторонних приложений (например, мессенджеров) через `PackageInstaller` от Device Owner (`USER_ACTION_NOT_REQUIRED`).

```json
{
  "manifestVersion": 3,
  "packages": [
    {
      "packageName": "io.github.oviron.eldershell",
      "versionCode": 102,
      "minAndroidSdk": 34,
      "files": [
        {
          "url": "https://example.invalid/apk/elder-shell-102.apk",
          "sha256": "...",
          "sizeBytes": 4123456
        }
      ]
    }
  ]
}
```
- Перед установкой проверяются: подпись Ed25519 манифеста, совпадение `packageName`, `versionCode > installedVersionCode`, `sha256` каждого скачанного файла/split-APK, достаточный заряд батареи (>20 % или на зарядке) и отсутствие активного звонка (`CALL_STATE_IDLE`).

---

## 3. Телеметрия и heartbeat (`:svc`)

Вся телеметрия обезличена по содержимому: **никогда не передаются тексты SMS, тексты уведомлений, фото или полный журнал звонков**.

### Формат пакета (`POST <telemetry.endpointUrl>`, `Authorization: Bearer <telemetry.authToken>`)
Все поля сериализуются, включая значения по умолчанию (`type` обязателен). `wifiIp` и `adbPort` заполняются только во время сеанса поддержки.
```json
{
  "deviceId": "sha256-of-android-id-plus-salt",
  "timestampEpochMs": 1796818800000,
  "type": "HEARTBEAT",
  "batteryPercent": 78,
  "isCharging": false,
  "ringerMode": "NORMAL",
  "dndFilter": "ALL",
  "lockTaskState": "LOCKED",
  "isDefaultHome": true,
  "isDeviceOwner": true,
  "nlsConnected": true,
  "callScreeningHeld": true,
  "networkType": "WIFI",
  "configVersion": 12,
  "supportUntilEpochMs": 0,
  "wirelessDebugging": false,
  "wifiIp": "",
  "adbPort": 0,
  "appVersions": {
    "io.github.oviron.eldershell": 100,
    "com.google.android.dialer": 20264708,
    "org.telegram.messenger": 54321
  },
  "events": [
    {
      "eventType": "SMS_CODE_ALERT_SHOWN",
      "timestampEpochMs": 1796818750000,
      "meta": { "sender": "BankAlert" }
    }
  ]
}
```

### Типы событий (`events`)
- `BOOT_SELF_CHECK` (статус LockTask, DO, ролей и NLS сразу после перезагрузки)
- `BATTERY_LOW` (пороги 20 %, 10 %, 5 %)
- `RINGER_NOT_NORMAL` (переключатель/режим ушёл в Silent/Vibrate/DND)
- `UNKNOWN_CALL_BLOCKED` (номер звонившего в маске или с метаданными, вне окна ожидания)
- `WAIT_CALL_WINDOW_ACTIVATED` / `WAIT_CALL_PASSED`
- `SMS_CODE_ALERT_SHOWN` (факт срабатывания без самого кода!)
- `CRASH_RECOVERY` (стектрейс падения UI)
- `CONFIG_APPLIED` / `CONFIG_REJECTED`
- `COMMAND_DONE` / `COMMAND_FAILED` (`seq`, `command`, `reason`), `COMMANDS_REJECTED` (файл команд не прошёл подпись или схему; один раз на каждое содержимое)
- `SUPPORT_STARTED` (`minutes`) / `SUPPORT_STOPPED` (`reason`: `command` | `expired`), `MESSAGE_READ`

События при отсутствии сети буферизуются в локальную очередь (Room/SQLite или файл-очередь) и досылаются при появлении связи.

### `meta` событий
- Только короткие технические значения: не более 8 пар, ключ `[A-Za-z][A-Za-z0-9_]{0,31}`, значение ≤ 64 символов без управляющих символов; остальное отбрасывается.
- Никогда не передаются номера телефонов, имена, тексты SMS/уведомлений и коды. Для `SMS_CODE_ALERT_SHOWN` вместо отправителя передаётся только `senderKind` (`numeric` / `named` / `unknown`), потому что заголовок уведомления может быть именем контакта или личным номером.
- Примеры: `UNKNOWN_CALL_BLOCKED {reason: hidden|short|ru|kz|foreign|other, decision}`, `CONFIG_REJECTED {reason: <класс исключения>}`, `CRASH_RECOVERY {exception, frame, crashCount}`, `BOOT_SELF_CHECK {trigger, isDeviceOwner, callScreeningHeld, nlsGranted}`.
- `nlsConnected` в heartbeat означает реальное подключение слушателя (`onListenerConnected` в живом основном процессе), а не только выданное разрешение.
- Пробуждение `:svc` в Doze: `WorkManager` `PeriodicWorkRequest` (15 мин, `NetworkType.CONNECTED`) отправляет запрос в `SyncAndTelemetryService`; сам синк выполняется только в `:svc`.

---

## 4. Удалённое управление (`commands.json`, сеанс поддержки)

Администратор управляет телефоном с мака командой `scripts/elderctl.py`; сервер (`server/elder_hub.py`) только хранит и раздаёт файлы и принимает пульс. **Закрытый ключ Ed25519 есть только на маке**: взлом сервера не позволяет подделать ни конфиг, ни команду.

### Что меняется удалённо
- **Плитки, контакты, фото, адреса** — подписанный `config.json` (`elderctl.py publish-config`), фото — `elderctl.py upload` (адрес и SHA-256 для `photoUrl`/`photoSha256`).
- **Установка и обновление приложений** — подписанный `update.json` (`elderctl.py publish-update`), APK — `elderctl.py upload`. Новое приложение ставится, если на него есть плитка `LAUNCH_APP` (или это `lockTask.allowedPackages` / `network.alwaysOnVpnPackage`).
- **Команды** — подписанный `commands.json` (`elderctl.py send …`).
- **Экран и полное управление** — сеанс поддержки + `scrcpy` (`elderctl.py screen`).

### `commands.json`
```json
{"commands": [
  {"seq": 1797006333122, "type": "MESSAGE", "expiresAtEpochMs": 1797092733122, "text": "Позвоню вечером", "from": "Сын"},
  {"seq": 1797006490072, "type": "SUPPORT_START", "expiresAtEpochMs": 1797013690072, "minutes": 120}
]}
```
- `REBOOT` — перезагрузка Device Owner (во время звонка платформа отказывает → `COMMAND_FAILED`).
- `MAINTENANCE` (`minutes` 1–60) — снять Lock Task, шторку и запрет настроек Wi-Fi; по истечении всё возвращается само.
- `SUPPORT_START` (`minutes` 1–240) / `SUPPORT_STOP` — сеанс поддержки (ниже).
- `MESSAGE` (`text` ≤ 300, `from` ≤ 24) — полноэкранная записка на HOME до нажатия «ПОНЯТНО» (`MESSAGE_READ`).
- `SYNC` — полная синхронизация сейчас.

Правила приёма (`RemoteControl.kt`): подпись над точными байтами тела; `seq` строго возрастает внутри файла (CLI берёт миллисекунды времени); выполняются только `seq` больше последнего выполненного и с `expiresAtEpochMs` в будущем (не дальше 24 ч); последний `seq` сохраняется **до** выполнения, поэтому повтор файла или перезагрузка не запускают команду второй раз. Ошибка в одной команде отвергает весь файл.

Опрос: каждые 10 с во время сеанса поддержки, раз в минуту при включённом экране, иначе раз в 15 минут; включение экрана — сразу.

### Сеанс поддержки (экран через домашний роутер)
1. `SUPPORT_START` → приложение (разрешение `WRITE_SECURE_SETTINGS`, выдаётся `pm grant` при провижининге) запоминает прежние `development_settings_enabled`/`adb_enabled` и включает `adb_wifi_enabled`.
2. Пульс сразу сообщает `wirelessDebugging`, `wifiIp`, `adbPort` (порт TLS-adbd случайный при каждом включении).
3. Мак: SSH-туннель через обратные каналы роутера (`-L 127.0.0.1:15555:<wifiIp>:<adbPort>`), `adb connect`, `scrcpy`.
4. `SUPPORT_STOP` или истечение срока (в том числе найденное после перезагрузки) → беспроводная отладка выключается, прежние значения восстанавливаются: банковские приложения вне сеанса видят отладку в прежнем состоянии.

Однократно на месте: сопрячь мак с телефоном (`adb pair` / ключ из USB-авторизации) и отметить **обе** домашние сети Wi-Fi как доверенные («Всегда разрешать в этой сети»). Иначе система показывает диалог SystemUI, Lock Task его блокирует, и отладка не включается (проверено на эмуляторе). Вне домашнего Wi-Fi экран недоступен, команды и конфиг работают в любой сети.

### Сервер (`server/`)
- `elder_hub.py`: всё под секретным префиксом пути (адрес-ключ: в `config.json` имена и номера семьи). Подписанные файлы хранятся как `<имя>.signed` — строка подписи и точные байты; замена одним `rename`, телефон никогда не видит тело со старой подписью. Пульс — `state/heartbeat.json`, события — `state/events.jsonl`.
- `elder_hub_watch.py` (таймер, 5 мин): тревога, если пульса нет 60 минут, и короткие заметки о событиях в Telegram (`ELDER_NOTIFY_CMD`).

