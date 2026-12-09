# Спецификация конфигурации и телеметрии (`elder-shell`)

## 1. Подписанный удалённый конфиг (`config.json` + Ed25519)

Конфиг хранится локально в защищённом хранилище приложения и периодически обновляется по HTTPS.
При каждой загрузке проверяется:
1. Подпись Ed25519 (`X-Signature` над точными байтами тела ответа) публичным ключом, зашитым в APK (`BuildConfig.CONFIG_PUBLIC_KEY`, Base64 DER SubjectPublicKeyInfo). Проверка выполняется чистой Java-реализацией BouncyCastle (`Ed25519Signer`), не зависящей от JCA-провайдера Conscrypt на конкретной прошивке; на устройстве покрыта `androidTest/Ed25519DeviceTest`. Ключи, подпись и валидация схемы: `scripts/sign-config.py generate-key | sign`.
2. Монотонный `version` (`newVersion >= currentVersion`, защита от downgrade-атаки).
3. Валидность схемы (минимум 1 рабочая плитка звонка).

При любой ошибке проверки остаётся **last-known-good** локальная копия (при первом запуске используется встроенный дефолтный конфиг из `assets/default_config.json`).

### Схема `config.json`
```json
{
  "version": 12,
  "updatedAt": "2026-12-09T12:00:00Z",
  "adminPinHash": "argon2id-or-pbkdf2-sha256-hash",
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
  "ui": {
    "columns": 2,
    "requireCallConfirmation": true,
    "confirmTimeoutSeconds": 10,
    "tremorMinDurationMs": 80,
    "tremorMoveSlopDp": 48,
    "clickCooldownMs": 1500
  },
  "tiles": [
    {
      "id": "call-family-1",
      "type": "CALL_PHONE",
      "label": "Позвонить Сыну",
      "phone": "+79990001122",
      "photoUrl": "https://example.invalid/photos/son.jpg",
      "photoSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      "colorHex": "#1B5E20"
    },
    {
      "id": "tg-family-1",
      "type": "TELEGRAM_CHAT",
      "label": "Написать в Telegram",
      "telegramUsername": "example_user",
      "phone": "+79990001122",
      "preferDirectCall": true,
      "colorHex": "#0D47A1"
    },
    {
      "id": "photo-viewer",
      "type": "BUILT_IN_PHOTOS",
      "label": "Фотографии",
      "colorHex": "#4A148C"
    },
    {
      "id": "camera",
      "type": "LAUNCH_APP",
      "packageName": "com.oneplus.camera",
      "label": "Камера",
      "colorHex": "#BF360C"
    },
    {
      "id": "wait-call",
      "type": "WAIT_FOR_CALL_TOGGLE",
      "label": "Жду звонка (врач/курьер)",
      "colorHex": "#E65100"
    }
  ]
}
```

### PIN администратора (`adminPinHash`)
- Формат: `pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>` (PBKDF2-HMAC-SHA256, 256 бит, `iterations` 100 000–1 000 000, соль 16–64 байта). Генерация: `scripts/sign-config.py hash-pin` (PIN вводится без эха, соль случайная).
- Пустой `adminPinHash` закрывает админ-меню. Исключение — только сборка `pilotDebug`: в ней `BuildConfig.PILOT_ADMIN_PIN_HASH` содержит тестовый PIN `2468` для эмулятора; во всех остальных вариантах, включая `production`, это поле пустое.
- Блокировка перебора (`AdminPinGate`, хранится в device-protected `SharedPreferences`, переживает закрытие диалога и перезапуск процесса): 3–4 ошибки → 30 с, 5–6 → 5 мин, 7+ → 15 мин; успешный вход сбрасывает счётчик.

### Поддерживаемые типы плиток (`TileType`)
- `CALL_PHONE` — звонок на номер через экран подтверждения + `ACTION_CALL`.
- `WHATSAPP_CALL` / `WHATSAPP_CHAT` — звонок через `ContactsContract.Data` (с фоллбэком на `https://wa.me/<digits>`) или сразу чат.
- `TELEGRAM_CALL` / `TELEGRAM_CHAT` — звонок через `ContactsContract.Data` или чат (`tg://resolve` / `tg://openmessage`).
- `LAUNCH_APP` — запуск разрешённого пакета из белого списка (`getLaunchIntentForPackage`).
- `BUILT_IN_PHOTOS` — встроенный Read-Only просмотрщик фото (`MediaStore`).
- `EMERGENCY_DIAL` — системный экран экстренного вызова (`ACTION_DIAL` с `tel:112` / `EmergencyDialer`).
- `WAIT_FOR_CALL_TOGGLE` — активация окна ожидания незнакомого звонка (60 мин, ≤3/сутки).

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

### Формат пакета (`POST /api/v1/telemetry`)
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

События при отсутствии сети буферизуются в локальную очередь (Room/SQLite или файл-очередь) и досылаются при появлении связи.

### `meta` событий
- Только короткие технические значения: не более 8 пар, ключ `[A-Za-z][A-Za-z0-9_]{0,31}`, значение ≤ 64 символов без управляющих символов; остальное отбрасывается.
- Никогда не передаются номера телефонов, имена, тексты SMS/уведомлений и коды. Для `SMS_CODE_ALERT_SHOWN` вместо отправителя передаётся только `senderKind` (`numeric` / `named` / `unknown`), потому что заголовок уведомления может быть именем контакта или личным номером.
- Примеры: `UNKNOWN_CALL_BLOCKED {reason: hidden|short|ru|kz|foreign|other, decision}`, `CONFIG_REJECTED {reason: <класс исключения>}`, `CRASH_RECOVERY {exception, frame, crashCount}`, `BOOT_SELF_CHECK {trigger, isDeviceOwner, callScreeningHeld, nlsGranted}`.
- `nlsConnected` в heartbeat означает реальное подключение слушателя (`onListenerConnected` в живом основном процессе), а не только выданное разрешение.
- Пробуждение `:svc` в Doze: `WorkManager` `PeriodicWorkRequest` (15 мин, `NetworkType.CONNECTED`) отправляет запрос в `SyncAndTelemetryService`; сам синк выполняется только в `:svc`.
