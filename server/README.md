# elder-hub

Ретранслятор между маком администратора и телефоном с `elder-shell`: раздаёт подписанные `config.json`, `update.json`, `commands.json`, фото и APK, принимает пульс. Ключей не хранит. Протокол — `docs/CONFIG-AND-TELEMETRY-SPEC.md` §3–4, управление с мака — `scripts/elderctl.py`.

Только стандартная библиотека Python 3.10+.

## Установка (systemd user)

1. Скопировать `elder_hub.py` и `elder_hub_watch.py` в `~/elder-hub/bin/`, юниты из `systemd/` — в `~/.config/systemd/user/`.
2. Создать `~/.config/elder-hub/env` (режим 600):
   ```
   ELDER_HUB_PREFIX=/elder/<24+ случайных символов>
   ELDER_HUB_TOKEN=<24+ случайных символов>
   ELDER_HUB_BIND=127.0.0.1:8797
   ELDER_NOTIFY_CMD=<команда, читающая {"topic","text","silent"} из stdin>
   ELDER_WATCH_LABEL=Телефон
   ```
3. `systemctl --user daemon-reload && systemctl --user enable --now elder-hub.service elder-hub-watch.timer`.
4. Обратный прокси с TLS на префикс, например Caddy: `handle /elder/* { reverse_proxy 127.0.0.1:8797 }`.

Телефон получает `<URL>/config.json` через `-PelderConfigUrl`, а `telemetry.endpointUrl` (`<URL>/telemetry`), `commandsUrl` (`<URL>/commands.json`), `updateManifestUrl` и `authToken` — из подписанного конфига.

## Проверка

`python3 -m py_compile server/*.py`; на хосте — `curl -sI <URL>/commands.json` (200 и `X-Signature` после первой команды) и `journalctl --user -u elder-hub` (в журнале нет префикса).
