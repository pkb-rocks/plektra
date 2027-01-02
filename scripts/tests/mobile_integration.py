"""Opt-in JDK 21/Android SDK integration check using ephemeral test certificates only."""

import datetime as dt
import io
import json
from pathlib import Path
import runpy
import subprocess as sp
import sys
import tempfile
import time
from unittest.mock import patch
import zipfile

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, ec, rsa

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import release as R
from signing import mobile_client as client

mobile = runpy.run_path(str(SCRIPTS / "mobile-sign.py"))
sdk = Path(R._qa_env()["ANDROID_HOME"]) / "build-tools/36.0.0"


def identity(directory, apk):
    key = ec.generate_private_key(ec.SECP256R1()) if apk else rsa.generate_private_key(65537, 4096)
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Ephemeral test")])
    now = dt.datetime.now(dt.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(1)
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    pem = directory / ("test-ec.pem" if apk else "test-rsa.pem")
    pem.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return key, pem, cert.fingerprint(hashes.SHA256()).hex()


def main(folder):
    cli = mobile["compile_bridge"](folder)
    sp.run(
        [
            "javac",
            "-cp",
            cli[3],
            "-d",
            folder,
            SCRIPTS / "tests/TestLineage.java",
            SCRIPTS / "VerifyApkSigningLineage.java",
        ],
        check=True,
    )
    apk_key, apk_cert, fp = identity(folder, True)
    bundle_key, bundle_cert, bundle_fp = identity(folder, False)
    lineage = folder / "test.lineage"
    sp.run([*cli[:-1], "TestLineage", apk_cert, lineage], check=True)
    manifest = folder / "AndroidManifest.xml"
    manifest.write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.example.test"><uses-sdk android:minSdkVersion="29"/><application/></manifest>'
    )
    apk = folder / "fixture.apk"
    sp.run(
        [
            sdk / "aapt2",
            "link",
            "-I",
            sdk.parents[1] / "platforms/android-36/android.jar",
            "--manifest",
            manifest,
            "-o",
            apk,
        ],
        check=True,
    )
    batch = mobile["Batch"].__new__(mobile["Batch"])
    root = folder
    sp.run(["git", "init", "--quiet", root], check=True)
    folder = root / "release/test"
    batch.folder = folder
    batch.state = folder / ".verified"
    batch.pending = batch.state / "mobile-pending"
    batch.pending.mkdir(parents=True)
    batch.plan = batch.state / "mobile.json"
    batch.commit = "a" * 40
    batch.versions = R.versions("27.02", "20270201.120000")
    batch.jobs = dict(R.builds("27.02", "20270201.120000", batch.versions, folder))
    batch.assets = {}
    batch.certificate = lambda path: lineage if path.suffix == ".apk" else bundle_cert
    batch.keys = {ch: [fp] for ch in batch.versions}
    batch.play = {ch: dict(device="test", fingerprint=bundle_fp) for ch in batch.versions}
    for path in batch.jobs:
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.suffix == ".apk":
            path.write_bytes(apk.read_bytes())
        else:
            with zipfile.ZipFile(path, "w") as bundle:
                bundle.writestr("BundleConfig.pb", b"fixture")
                bundle.writestr("base/manifest/AndroidManifest.xml", path.name.encode())
        batch.assets.setdefault(path.parents[1].name, [])
        if path.suffix == ".apk":
            batch.assets[path.parents[1].name].append(R.signed_path(path))
    record = folder / "release.json"
    record.write_text(json.dumps({"commit": batch.commit}))
    batch.files = [record, *batch.jobs]
    batch.raw = R.sums(batch.files, folder).encode()
    batch.approved = R.approved_hashes(folder, batch.raw)

    with patch.object(R, "revision", return_value=batch.commit):
        raw = batch.make_plan(cli)
        plan = batch.load(client.digest(raw))
        verified = []

        def verify(signed, channel, releases):
            if signed.suffix == ".apk":
                sp.run([sdk / "apksigner", "verify", signed], check=True)
                sp.run([sdk / "zipalign", "-c", "-P", "16", "4", signed], check=True)
                sp.run([*cli[:-1], "VerifyApkSigningLineage", signed, fp, fp], check=True)
            else:
                sp.run([*cli[:-1], "SignPlayBundle", "verify", signed, bundle_cert], check=True)
            verified.append(signed)

        class Replies:
            def __init__(self, count):
                self.wire = io.BytesIO()
                self.queue = None
                self.count = count

            def readline(self, size):
                if self.queue is None:
                    self.wire.seek(0)
                    self.queue = client.requests(self.wire, raw, "sign")
                    self.wire.seek(0, 2)
                    self.start = time.monotonic()
                if not self.count:
                    return b""
                index, item, data = self.queue.pop(0)
                self.count -= 1
                sig = (
                    apk_key.sign(data, ec.ECDSA(hashes.SHA256()))
                    if item["name"].endswith(".apk")
                    else bundle_key.sign(data, padding.PKCS1v15(), hashes.SHA256())
                )
                return (
                    json.dumps(
                        dict(index=index, id=client.digest(data), signature=client.encode(sig))
                    ).encode()
                    + b"\n"
                )

        with (
            patch.object(R, "verify_signature", side_effect=verify),
            patch.object(R, "ROOT", root),
            patch.object(R, "play_identity", side_effect=batch.play.get),
        ):
            for count in (1, 7):
                replies = Replies(count)
                completed = []
                try:
                    batch.serve(
                        cli,
                        plan,
                        client.digest(raw),
                        "sign",
                        replies,
                        replies.wire,
                        lambda: completed.append(True),
                    )
                except ValueError as error:
                    if count != 1 or "Verbindung" not in str(error):
                        raise
                    assert not completed and len(list(batch.pending.iterdir())) == 1
                    continue
                assert completed and count == 7 and not replies.queue and len(verified) == 1
                print(
                    "Remaining seven replies assembled in",
                    round(time.monotonic() - replies.start, 3),
                    "seconds",
                )
                batch.finish()
                assert all(R.signed_path(path).is_file() for path in batch.jobs)
                R.sign_or_verify(batch.jobs, batch.versions, False, batch.approved)
                assert len(verified) == 8
                path = next(iter(batch.jobs))
                signed = R.signed_path(path)
                signed.write_bytes(b"changed")
                with patch.object(R, "verify_signature", side_effect=ValueError("Invalid")) as fresh:
                    try:
                        batch.existing(path)
                    except ValueError as exc:
                        assert str(exc) == "Invalid"
                    fresh.assert_called_once()
                print("All eight fixture signatures verified")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        main(Path(tmp))
