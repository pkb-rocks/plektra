"""A request is bound to the reviewed bytes. Only the JDK's CMS signing time is variable."""

import base64
import datetime as dt
import getpass
import hashlib
import json
import re
import resource
import subprocess as sp
import sys
import warnings
import zipfile


def need(ok, why):
    if not ok:
        raise ValueError(why)


def digest(b):
    return hashlib.sha256(b).hexdigest()


def decode(b):
    need(type(b) is str and 0 < len(b) < 6000, "Datenlänge")
    return base64.b64decode(b, validate=True)


def encode(b):
    return base64.b64encode(b).decode("ascii")


def request_id(file, data):
    if file.endswith(".aab"):
        # JDK 21 CMS SignedAttributes. Verify tag, fixed width, format and freshness.
        need(
            len(data) == 155 and data[44:46] == b"\x17\x0d" and re.fullmatch(rb"[0-9]{12}Z", data[46:59]),
            "CMS signingTime",
        )
        moment = dt.datetime.strptime(data[46:59].decode("ascii"), "%y%m%d%H%M%SZ").replace(
            tzinfo=dt.timezone.utc
        )
        need(abs((dt.datetime.now(dt.timezone.utc) - moment).total_seconds()) < 600, "Uhrzeit prüfen")
        data = data[:46] + bytes(13) + data[59:]
    else:
        need(file.endswith(".apk") and 200 <= len(data) <= 4096, "APK-Auftrag")
    return digest(data)


def message(stream):
    line = stream.readline(8192)
    need(line.endswith(b"\n") and len(line) < 8192, "Verbindung oder Nachrichtenformat")
    return json.loads(line)


def send(stream, obj):
    stream.write(json.dumps(obj, separators=(",", ":")).encode("ascii") + b"\n")
    stream.flush()


def piv(job, data, pins):
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec, padding
    from ykman.device import list_all_devices
    from yubikit.core.smartcard import SmartCardConnection
    from yubikit.piv import PivSession, KEY_TYPE, SLOT, PIN_POLICY, TOUCH_POLICY

    ch = job["channel"]
    stable = ch == "stable"
    apk = job["name"].endswith(".apk")
    slot = SLOT((0x9C if stable else 0x82) if apk else (0x83 if stable else 0x84))
    typ = KEY_TYPE.ECCP256 if apk else KEY_TYPE.RSA4096
    pin = PIN_POLICY.ALWAYS if apk else (PIN_POLICY.ONCE if stable else PIN_POLICY.NEVER)
    touch = TOUCH_POLICY.ALWAYS if apk or stable else TOUCH_POLICY.NEVER
    fingerprint = job["fingerprint"]
    devices = list(list_all_devices())
    need(len(devices) == 1, "Bitte genau YK1 anschließen")
    need(digest(str(devices[0][1].serial).encode()) == job["device"], "Falscher YubiKey")
    with devices[0][0].open_connection(SmartCardConnection) as conn:
        session = PivSession(conn)
        meta = session.get_slot_metadata(slot)
        need(
            meta.generated and meta.key_type == typ and meta.pin_policy == pin and meta.touch_policy == touch,
            "Unerwartete PIV-Richtlinie",
        )
        cert = session.get_certificate(slot)
        pub = cert.public_key()
        need(
            cert.fingerprint(hashes.SHA256()).hex() == fingerprint
            and pub.public_numbers() == meta.public_key.public_numbers(),
            "Falscher Signierschlüssel",
        )
        if pin != PIN_POLICY.NEVER:
            if not pins:
                pins.append(getpass.getpass("YK1 PIV-PIN (einmal pro Lauf): "))
            session.verify_pin(pins[0])
        if touch == TOUCH_POLICY.ALWAYS:
            print("YK1 berühren", flush=True)
        if apk:
            sig = session.sign(slot, typ, data, hashes.SHA256())
            pub.verify(sig, data, ec.ECDSA(hashes.SHA256()))
        else:
            sig = session.sign(slot, typ, data, hashes.SHA256(), padding.PKCS1v15())
            pub.verify(sig, data, padding.PKCS1v15(), hashes.SHA256())
        return sig


def requests(reader, raw, mode):
    plan = json.loads(raw)
    need(message(reader) == dict(mode=mode, plan=digest(raw)), "Abweichender Auftrag")
    need(len(plan["items"]) == 8, "Paketanzahl")
    pending = []
    for ix, r in enumerate(plan["items"]):
        msg = message(reader)
        need(msg.get("index") == ix, "Falsche Reihenfolge")
        if set(msg) == {"index", "verified"}:
            need(mode == "sign" and re.fullmatch("[a-f0-9]{64}", msg["verified"]), "Bestätigung fehlt")
            print("Bereits geprüft:", r["name"], msg["verified"])
            continue
        need(set(msg) == {"index", "data"}, "Auftragsformat")
        data = decode(msg["data"])
        need(request_id(r["name"], data) == r["request"], "Abweichende Signierdaten")
        pending.append((ix, r, data))
    need(message(reader) == dict(ready=digest(raw)), "Unvollständiger Auftrag")
    return pending


def approve(pending, writer):
    if not pending:
        return
    for _, job, _ in pending:
        print(job["sha256"], job["name"])
    need(input("Offene Aufträge mit YK1 signieren? [ja/N] ") == "ja", "Abgebrochen")
    pins = []
    try:
        for index, job, data in pending:
            need(request_id(job["name"], data) == job["request"], "Auftrag abgelaufen")
            print(f"{index + 1}/8  {job['name']}", flush=True)
            signature = piv(job, data, pins)
            send(writer, dict(index=index, id=digest(data), signature=encode(signature)))
    finally:
        pins.clear()
    print("YK1 kann entfernt werden. Die Prüfung läuft auf dem Build-Rechner.", flush=True)


def main():
    need(sys.argv[1:] in ([], ["--check"]), "Nur --check oder ohne Argument starten")
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    mode = "check" if sys.argv[1:] else "sign"
    with zipfile.ZipFile(sys.argv[0]) as z:
        raw = z.read("plan.json")
        command = json.loads(z.read("command.json"))
    plan = json.loads(raw)
    print("Plektra", plan["commit"], plan["inputs"], flush=True)
    if mode == "sign":
        need(all(f.isatty() for f in (sys.stdin, sys.stdout, sys.stderr)), "Lokales Terminal erforderlich")
        warnings.simplefilter("error", getpass.GetPassWarning)
    cmd = [
        "ssh",
        "-T",
        "-o",
        "ForwardAgent=no",
        "-o",
        "ClearAllForwardings=yes",
        "-o",
        "ServerAliveInterval=15",
        "-o",
        "BatchMode=yes",
        "--",
        command["host"],
        command["remote"] + " " + mode + " " + digest(raw),
    ]
    with sp.Popen(cmd, stdin=sp.PIPE, stdout=sp.PIPE) as p:
        try:
            pending = requests(p.stdout, raw, mode)
            if mode == "sign":
                approve(pending, p.stdin)
            need(message(p.stdout) == dict(done=mode, commit=plan["commit"]), "Abschluss fehlt")
            need(p.wait(timeout=10) == 0, "SSH-Verbindung beendet")
        finally:
            if p.poll() is None:
                p.kill()
    print(
        "8/8 geprüft, ohne Hardwarezugriff."
        if mode == "check"
        else "Signaturen übermittelt. Ausgabeprüfung auf dem Build-Rechner kontrollieren."
    )


if __name__ == "__main__":
    try:
        main()
    except (Exception, KeyboardInterrupt) as e:
        sys.exit("Stopp. " + (str(e) if type(e) == ValueError else type(e).__name__))
