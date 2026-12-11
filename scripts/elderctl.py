#!/usr/bin/env python3
"""elderctl: remote administration of an elder-shell phone from the administrator's Mac.

Commands:
  status                        last heartbeat: battery, network, Lock Task, support session
  events [-n N]                 last events from the phone
  publish-config FILE           validate, sign and publish config.json (tiles, contacts, URLs)
  publish-update FILE           validate, sign and publish update.json (silent installs/updates)
  upload FILE                   put a photo (by SHA-256) or an APK on the hub, print URL, size and hash
  send reboot|sync|support-stop
  send maintenance MINUTES      lift Lock Task / status bar / Wi-Fi restrictions (1-60 min)
  send support MINUTES          wireless debugging for adb/scrcpy (1-240 min)
  send message TEXT [--from N]  big note on HOME until she taps ПОНЯТНО
  screen [--minutes M] [--keep] open a support session and scrcpy through the home router

Settings: ~/.config/elder-shell/elderctl.conf (KEY=VALUE lines):
  SIGNING_KEY   Ed25519 private key (scripts/sign-config.py generate-key), never leaves the Mac
  HUB_SSH       ssh host of the hub (elder_hub.py)
  HUB_DIR       data directory of the hub on that host, relative to its home (default elder-hub)
  HUB_URL       public base URL of the hub including the secret prefix
  ROUTER_SSH    ssh host of the home router (reverse channels); the phone is reached through it
  LOCAL_ADB_PORT  local port of the adb tunnel (default 15555)

Commands take effect when the phone polls: every 10 s during a support session, every minute while
the screen is on, otherwise up to 15 minutes (immediately when the screen turns on).
"""

import argparse
import hashlib
import json
import os
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
CONF = Path("~/.config/elder-shell/elderctl.conf").expanduser()
# How long a command stays valid if the phone is offline; a stale REBOOT must not surprise anybody.
LIFETIME_MIN = {"REBOOT": 30, "MAINTENANCE": 30, "MESSAGE": 24 * 60}
DEFAULT_LIFETIME_MIN = 120
KEEP_COMMANDS = 16


class Failure(Exception):
    pass


def settings() -> dict:
    if not CONF.exists():
        raise Failure(f"no settings: create {CONF} (see `elderctl.py --help`)")
    values = {"HUB_DIR": "elder-hub", "LOCAL_ADB_PORT": "15555"}
    for line in CONF.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    for key in ("SIGNING_KEY", "HUB_SSH", "HUB_URL"):
        if not values.get(key):
            raise Failure(f"{CONF}: {key} is not set")
    values["SIGNING_KEY"] = str(Path(values["SIGNING_KEY"]).expanduser())
    return values


def ssh(conf: dict, command: str, check: bool = True, capture: bool = True) -> str:
    result = subprocess.run(["ssh", "-o", "BatchMode=yes", conf["HUB_SSH"], command],
                            capture_output=capture, text=True)
    if check and result.returncode != 0:
        raise Failure(f"ssh {conf['HUB_SSH']}: {(result.stderr or '').strip() or result.returncode}")
    return result.stdout if capture else ""


def remote_read(conf: dict, relative: str) -> str | None:
    path = shlex.quote(f"{conf['HUB_DIR']}/{relative}")
    output = ssh(conf, f"test -f {path} && cat {path} || echo __missing__")
    return None if output.strip() == "__missing__" else output


def upload(conf: dict, data: bytes, relative: str) -> None:
    """Copies to a temporary name and renames on the hub: readers see the old or the new file only."""
    target = f"{conf['HUB_DIR']}/public/{relative}"
    staging = f"{conf['HUB_DIR']}/public/.upload-{os.getpid()}"
    with tempfile.NamedTemporaryFile() as local:
        local.write(data)
        local.flush()
        ssh(conf, f"mkdir -p {shlex.quote(os.path.dirname(target))}")
        if subprocess.run(["scp", "-q", "-o", "BatchMode=yes", local.name, f"{conf['HUB_SSH']}:{staging}"]).returncode:
            raise Failure("scp failed")
    ssh(conf, f"chmod 644 {shlex.quote(staging)} && mv -f {shlex.quote(staging)} {shlex.quote(target)}")


def sign(conf: dict, payload: bytes) -> str:
    """scripts/sign-config.py validates the schema (config, update manifest or commands) and signs."""
    with tempfile.NamedTemporaryFile(suffix=".json") as local:
        local.write(payload)
        local.flush()
        result = subprocess.run([sys.executable, str(HERE / "sign-config.py"), "sign", conf["SIGNING_KEY"], local.name],
                                capture_output=True, text=True)
    if result.returncode:
        raise Failure(result.stderr.strip())
    return result.stdout.strip()


def publish_signed(conf: dict, name: str, payload: bytes) -> None:
    upload(conf, sign(conf, payload).encode("ascii") + b"\n" + payload, f"{name}.signed")


def heartbeat(conf: dict) -> dict | None:
    raw = remote_read(conf, "state/heartbeat.json")
    return json.loads(raw) if raw else None


def age(epoch_ms: int) -> str:
    minutes = max(0, int(time.time() * 1000 - epoch_ms) // 60_000)
    return "только что" if minutes == 0 else f"{minutes} мин назад" if minutes < 120 else f"{minutes // 60} ч назад"


def command_status(conf: dict, _: argparse.Namespace) -> None:
    beat = heartbeat(conf)
    if not beat:
        print("Пульса ещё не было.")
        return
    print(f"Последний пульс: {age(beat['receivedAtEpochMs'])}")
    print(f"Заряд: {beat.get('batteryPercent')} %{' (заряжается)' if beat.get('isCharging') else ''}")
    print(f"Сеть: {beat.get('networkType')}; звонок: {beat.get('ringerMode')}, не беспокоить: {beat.get('dndFilter')}")
    print(f"Киоск: {beat.get('lockTaskState')}; Device Owner: {beat.get('isDeviceOwner')}; "
          f"конфиг v{beat.get('configVersion')}")
    until = beat.get("supportUntilEpochMs") or 0
    if until > time.time() * 1000:
        print(f"Поддержка до {time.strftime('%H:%M', time.localtime(until / 1000))}: "
              f"отладка {'включена' if beat.get('wirelessDebugging') else 'НЕ включилась'}, "
              f"{beat.get('wifiIp') or 'нет Wi-Fi'}:{beat.get('adbPort') or '-'}")
    else:
        print("Поддержка: выключена")


def command_events(conf: dict, options: argparse.Namespace) -> None:
    path = shlex.quote(f"{conf['HUB_DIR']}/state/events.jsonl")
    for line in ssh(conf, f"tail -n {int(options.n)} {path} 2>/dev/null || true").splitlines():
        event = json.loads(line)
        when = time.strftime("%d.%m %H:%M", time.localtime(event.get("timestampEpochMs", 0) / 1000))
        print(when, event.get("eventType"), json.dumps(event.get("meta") or {}, ensure_ascii=False))


def command_publish(conf: dict, options: argparse.Namespace, name: str) -> None:
    payload = Path(options.file).read_bytes()
    publish_signed(conf, name, payload)
    print(f"Опубликовано {name}; телефон заберёт его при следующей синхронизации (send sync — сразу).")


def command_upload(conf: dict, options: argparse.Namespace) -> None:
    data = Path(options.file).read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if options.file.lower().endswith(".apk"):
        relative = f"apks/{Path(options.file).name}"
    else:
        relative = f"photos/{digest}"
    upload(conf, data, relative)
    print(json.dumps({"url": f"{conf['HUB_URL'].rstrip('/')}/{relative}", "sha256": digest, "sizeBytes": len(data)},
                     ensure_ascii=False, indent=1))


def queue(conf: dict, command: dict) -> int:
    """Appends a command to commands.json on the hub, dropping expired ones; returns its seq."""
    now = int(time.time() * 1000)
    raw = remote_read(conf, "public/commands.json.signed")
    existing = json.loads(raw.partition("\n")[2])["commands"] if raw else []
    kept = [item for item in existing if item["expiresAtEpochMs"] > now][-(KEEP_COMMANDS - 1):]
    # Milliseconds since the epoch: increasing without any counter to keep on the Mac.
    seq = max([now] + [item["seq"] + 1 for item in existing])
    lifetime = LIFETIME_MIN.get(command["type"], DEFAULT_LIFETIME_MIN)
    kept.append({"seq": seq, "expiresAtEpochMs": now + lifetime * 60_000, **command})
    publish_signed(conf, "commands.json", json.dumps({"commands": kept}, ensure_ascii=False).encode("utf-8"))
    return seq


def command_send(conf: dict, options: argparse.Namespace) -> None:
    kind = options.kind
    if kind in ("reboot", "sync", "support-stop"):
        command = {"type": {"reboot": "REBOOT", "sync": "SYNC", "support-stop": "SUPPORT_STOP"}[kind]}
    elif kind in ("maintenance", "support"):
        if not options.value or not options.value.isdigit():
            raise Failure(f"send {kind} MINUTES")
        command = {"type": "MAINTENANCE" if kind == "maintenance" else "SUPPORT_START", "minutes": int(options.value)}
    elif kind == "message":
        if not options.value:
            raise Failure("send message TEXT")
        command = {"type": "MESSAGE", "text": options.value, "from": options.sender or ""}
    else:
        raise Failure(f"unknown command {kind}")
    seq = queue(conf, command)
    print(f"Команда {command['type']} поставлена (seq {seq}).")


def wait_for_session(conf: dict, since: int, timeout_s: int) -> dict:
    deadline = time.time() + timeout_s
    print("Ждём телефон: до минуты при включённом экране, до 15 минут в покое…", flush=True)
    while time.time() < deadline:
        beat = heartbeat(conf) or {}
        if beat.get("receivedAtEpochMs", 0) >= since and (beat.get("supportUntilEpochMs") or 0) > since:
            if beat.get("wirelessDebugging") and beat.get("adbPort") and beat.get("wifiIp"):
                return beat
            if not beat.get("wifiIp"):
                raise Failure("телефон не в Wi-Fi: экран доступен только через домашний роутер")
        time.sleep(5)
    raise Failure("телефон не ответил; `elderctl.py status` покажет, что он прислал последним. Если отладка "
                  "не включилась, домашняя сеть не отмечена как доверенная для беспроводной отладки")


def command_screen(conf: dict, options: argparse.Namespace) -> None:
    for tool in ("adb", "scrcpy"):
        if not shutil.which(tool):
            raise Failure(f"{tool} not found (brew install scrcpy android-platform-tools)")
    if not conf.get("ROUTER_SSH"):
        raise Failure(f"{CONF}: ROUTER_SSH is not set")
    since = int(time.time() * 1000)
    queue(conf, {"type": "SUPPORT_START", "minutes": options.minutes})
    beat = wait_for_session(conf, since, timeout_s=20 * 60)
    local = f"127.0.0.1:{conf['LOCAL_ADB_PORT']}"
    tunnel = subprocess.Popen(["ssh", "-N", "-o", "ExitOnForwardFailure=yes", "-o", "BatchMode=yes",
                               "-L", f"{local}:{beat['wifiIp']}:{beat['adbPort']}", conf["ROUTER_SSH"]])
    try:
        time.sleep(3)
        if tunnel.poll() is not None:
            raise Failure("ssh tunnel through the router failed")
        connected = subprocess.run(["adb", "connect", local], capture_output=True, text=True).stdout
        print(connected.strip())
        if "connected" not in connected:
            raise Failure("adb did not connect: pair this Mac with the phone once on site")
        print("scrcpy открыт; закройте окно, чтобы завершить сеанс.")
        subprocess.run(["scrcpy", "-s", local, "--window-title", "Телефон (поддержка)"])
    finally:
        subprocess.run(["adb", "disconnect", local], capture_output=True)
        tunnel.terminate()
        if not options.keep:
            queue(conf, {"type": "SUPPORT_STOP"})
            print("Режим поддержки будет выключен.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("status")
    events = sub.add_parser("events")
    events.add_argument("-n", type=int, default=30)
    for name in ("publish-config", "publish-update", "upload"):
        sub.add_parser(name).add_argument("file")
    send = sub.add_parser("send")
    send.add_argument("kind", choices=["reboot", "sync", "support-stop", "maintenance", "support", "message"])
    send.add_argument("value", nargs="?")
    send.add_argument("--from", dest="sender")
    screen = sub.add_parser("screen")
    screen.add_argument("--minutes", type=int, default=120)
    screen.add_argument("--keep", action="store_true", help="leave the session open after scrcpy exits")
    options = parser.parse_args()
    try:
        conf = settings()
        if options.command == "status":
            command_status(conf, options)
        elif options.command == "events":
            command_events(conf, options)
        elif options.command == "publish-config":
            command_publish(conf, options, "config.json")
        elif options.command == "publish-update":
            command_publish(conf, options, "update.json")
        elif options.command == "upload":
            command_upload(conf, options)
        elif options.command == "send":
            command_send(conf, options)
        else:
            command_screen(conf, options)
    except (Failure, OSError, ValueError, KeyError) as error:
        print(f"elderctl: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
