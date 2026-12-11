#!/usr/bin/env python3
"""elder-hub watchdog: run every few minutes (systemd timer).

- Dead-man's switch: no heartbeat for ELDER_WATCH_SILENCE_MIN minutes (default 60) -> one alert,
  and one more when the phone is back.
- Forwards new events from state/events.jsonl as short Russian notes (no message text, codes or
  numbers ever reach the journal, see CONFIG-AND-TELEMETRY-SPEC §3).

Notifications go to ELDER_NOTIFY_CMD as JSON on stdin: {"topic", "text", "silent"} (the input of a
Telegram notifier such as shrimp-notify); without it they are printed. ELDER_WATCH_LABEL prefixes
every note (default "Телефон").
"""

import json
import os
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(os.environ.get("ELDER_HUB_DIR", "~/elder-hub")).expanduser()
STATE = ROOT / "state"
LABEL = os.environ.get("ELDER_WATCH_LABEL", "Телефон")
SILENCE_MS = int(os.environ.get("ELDER_WATCH_SILENCE_MIN", "60")) * 60_000

# event type -> (text, loud). {name} placeholders come from the event meta (short technical values).
EVENTS = {
    "SMS_CODE_ALERT_SHOWN": ("пришло SMS с кодом, на экране показано «никому не говорите»", True),
    "COMMANDS_REJECTED": ("отверг файл команд ({reason}): проверь подпись", True),
    "CONFIG_REJECTED": ("отверг конфиг ({reason})", True),
    "COMMAND_FAILED": ("команда {command} не выполнена ({reason})", True),
    "CRASH_RECOVERY": ("оболочка упала и перезапустилась ({exception})", True),
    "WAIT_CALL_WINDOW_ACTIVATED": ("включено «Жду звонка» на 60 минут", True),
    "WAIT_CALL_PASSED": ("прошёл звонок с незнакомого номера в окне «Жду звонка»", True),
    "RINGER_NOT_NORMAL": ("выключен звук звонка", True),
    "BATTERY_LOW": ("низкий заряд", True),
    "MESSAGE_READ": ("сообщение прочитано", False),
    "COMMAND_DONE": ("команда {command} выполнена", False),
    "SUPPORT_STARTED": ("режим поддержки включён на {minutes} мин", False),
    "SUPPORT_STOPPED": ("режим поддержки выключен ({reason})", False),
    "BOOT_SELF_CHECK": ("перезапуск ({trigger})", False),
    "CONFIG_APPLIED": ("применён конфиг v{configVersion}", False),
}


def notify(text: str, loud: bool) -> None:
    payload = json.dumps({"topic": "infra", "text": f"{LABEL}: {text}", "silent": not loud}, ensure_ascii=False)
    command = os.environ.get("ELDER_NOTIFY_CMD")
    if not command:
        print(payload)
        return
    subprocess.run(command, shell=True, input=payload.encode("utf-8"), check=True, timeout=60)


class Meta(dict):
    def __missing__(self, key):
        return "?"


def describe(event: dict) -> tuple[str, bool] | None:
    template = EVENTS.get(event.get("eventType", ""))
    if template is None:
        return None
    text, loud = template
    meta = Meta({key: str(value) for key, value in (event.get("meta") or {}).items()})
    return text.format_map(meta), loud


def main() -> int:
    STATE.mkdir(parents=True, exist_ok=True)
    memory_path = STATE / "watch.json"
    memory = json.loads(memory_path.read_text()) if memory_path.exists() else {}
    now = int(time.time() * 1000)

    heartbeat_path = STATE / "heartbeat.json"
    if heartbeat_path.exists():
        last = json.loads(heartbeat_path.read_text()).get("receivedAtEpochMs", 0)
        silent = now - last > SILENCE_MS
        if silent and not memory.get("silent"):
            notify(f"нет связи {round((now - last) / 60_000)} мин (последний пульс в "
                   f"{time.strftime('%H:%M', time.localtime(last / 1000))})", True)
        elif not silent and memory.get("silent"):
            notify("снова на связи", True)
        memory["silent"] = silent

    journal = STATE / "events.jsonl"
    offset = memory.get("offset", 0)
    if journal.exists():
        size = journal.stat().st_size
        if size < offset:  # rotated by elder_hub.py
            offset = 0
        with journal.open("rb") as source:
            source.seek(offset)
            blocked = 0
            for line in source:
                try:
                    event = json.loads(line)
                except ValueError:
                    continue
                if event.get("eventType") == "UNKNOWN_CALL_BLOCKED":
                    blocked += 1
                    continue
                note = describe(event)
                if note:
                    notify(*note)
            offset = source.tell()
        if blocked:
            notify(f"заблокировано звонков с незнакомых номеров: {blocked}", False)
    memory["offset"] = offset
    memory_path.write_text(json.dumps(memory))
    return 0


if __name__ == "__main__":
    sys.exit(main())
