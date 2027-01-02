"""The SSH protocol and approval boundary require neither hardware nor the Android SDK."""

from contextlib import redirect_stdout
import datetime
import io
import json
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch
import sys

from scripts.signing import mobile_client as client


class MobileSigningTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(redirect_stdout(io.StringIO()))
        self.data = [bytes([index]) * 256 for index in range(8)]
        self.items = [
            dict(
                name=f"test{index}.apk",
                sha256="a" * 64,
                request=client.digest(data),
                channel="stable",
                fingerprint="ab",
                device=client.digest(b"1"),
            )
            for index, data in enumerate(self.data)
        ]
        self.raw = json.dumps(dict(items=self.items)).encode()
        self.pending = [(index, item, self.data[index]) for index, item in enumerate(self.items)]
        self.messages = [dict(index=i, data=client.encode(data)) for i, data in enumerate(self.data)]

    def read(self, messages):
        wire = io.BytesIO()
        for msg in [
            dict(mode="sign", plan=client.digest(self.raw)),
            *messages,
            dict(ready=client.digest(self.raw)),
        ]:
            client.send(wire, msg)
        wire.seek(0)
        return client.requests(wire, self.raw, "sign")

    def test_validate_all_before_approval_and_resume(self):
        self.assertEqual(self.read(self.messages), self.pending)
        resumed = [dict(index=0, verified="b" * 64), *self.messages[1:]]
        self.assertEqual(self.read(resumed), self.pending[1:])
        for bad in (
            self.messages[:-1],
            self.messages[::-1],
            self.messages * 2,
            [*self.messages[:-1], dict(index=7, data=client.encode(self.data[0]))],
        ):
            with self.assertRaises(ValueError):
                self.read(bad)
        with patch("builtins.input", return_value="nein"), patch.object(client, "piv") as signer:
            with self.assertRaises(ValueError):
                client.approve(self.pending, io.BytesIO())
            signer.assert_not_called()

    def test_cms_timestamp_is_the_only_variable_field(self):
        now = datetime.datetime.now(datetime.timezone.utc)

        def request(moment, prefix=bytes(44)):
            return client.request_id(
                "test.aab", prefix + b"\x17\x0d" + moment.strftime("%y%m%d%H%M%SZ").encode() + bytes(96)
            )

        self.assertEqual(request(now), request(now - datetime.timedelta(seconds=1)))
        self.assertNotEqual(request(now), request(now, b"x" * 44))
        with self.assertRaises(ValueError):
            request(now - datetime.timedelta(hours=1))

    def test_pin_once_policy_checks_and_no_retry(self):
        token = SimpleNamespace(serial=1)
        device = MagicMock()
        piv = MagicMock()
        session = piv.PivSession.return_value
        cert = session.get_certificate.return_value
        cert.fingerprint.return_value = b"\xab"
        meta = session.get_slot_metadata.return_value
        meta.generated = True
        meta.key_type = piv.KEY_TYPE.ECCP256
        meta.pin_policy = piv.PIN_POLICY.ALWAYS
        meta.touch_policy = piv.TOUCH_POLICY.ALWAYS
        meta.public_key = cert.public_key.return_value
        piv.SLOT.side_effect = int
        play = {
            0x83: SimpleNamespace(
                generated=True,
                key_type=piv.KEY_TYPE.RSA4096,
                pin_policy=piv.PIN_POLICY.ONCE,
                touch_policy=piv.TOUCH_POLICY.ALWAYS,
                public_key=meta.public_key,
            ),
            0x84: SimpleNamespace(
                generated=True,
                key_type=piv.KEY_TYPE.RSA4096,
                pin_policy=piv.PIN_POLICY.NEVER,
                touch_policy=piv.TOUCH_POLICY.NEVER,
                public_key=meta.public_key,
            ),
        }
        session.get_slot_metadata.side_effect = lambda slot: play.get(slot, meta)
        now = datetime.datetime.now(datetime.timezone.utc).strftime("%y%m%d%H%M%SZ").encode()
        for index, item in enumerate(self.items):
            item["channel"] = "stable" if index < 4 else "nightly"
            if index % 4 == 3:
                data = bytes([index]) * 44 + b"\x17\x0d" + now + bytes(96)
                item["name"] = f"test{index}.aab"
                item["request"] = client.request_id(item["name"], data)
                self.pending[index] = (index, item, data)
        session.sign.return_value = b"test-signature"
        devices = MagicMock()
        devices.list_all_devices.return_value = [(device, token)]
        modules = {
            name: MagicMock()
            for name in (
                "cryptography",
                "cryptography.hazmat",
                "cryptography.hazmat.primitives",
                "cryptography.hazmat.primitives.asymmetric",
                "ykman",
                "yubikit",
                "yubikit.core",
                "yubikit.core.smartcard",
            )
        }
        modules.update({"ykman.device": devices, "yubikit.piv": piv})
        with (
            patch.dict(sys.modules, modules),
            patch("builtins.input", return_value="ja") as approve,
            patch.object(client.getpass, "getpass", return_value="mock-only") as prompt,
        ):
            responses = io.BytesIO()
            client.approve(self.pending, responses)
            approve.assert_called_once()
            prompt.assert_called_once()
            self.assertEqual(session.verify_pin.call_count, 7)
            self.assertEqual(session.sign.call_count, 8)
            self.assertEqual(
                [call.args[0] for call in session.sign.call_args_list],
                [0x9C] * 3 + [0x83] + [0x82] * 3 + [0x84],
            )
            self.assertNotIn(b"mock-only", responses.getvalue())
            session.verify_pin.side_effect = ValueError("wrong PIN")
            with self.assertRaisesRegex(ValueError, "wrong PIN"):
                client.approve(self.pending, io.BytesIO())
            self.assertEqual(session.verify_pin.call_count, 8)
            self.assertEqual(session.sign.call_count, 8)
            meta.touch_policy = piv.TOUCH_POLICY.NEVER
            with self.assertRaisesRegex(ValueError, "Richtlinie"):
                client.approve(self.pending, io.BytesIO())
            self.assertEqual(session.verify_pin.call_count, 8)
