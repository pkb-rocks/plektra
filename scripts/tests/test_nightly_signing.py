import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('nightly_signing', Path(__file__).parents[1] / 'sign-nightly-release.py')
signing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signing)


class NightlySigningTest(unittest.TestCase):
    def release(self, root):
        version = '26.12-nightly.10.010000Z'
        (root / 'diagnostics').mkdir()
        (root / 'release-metadata.json').write_text(json.dumps({'full_version': version, 'version_code': 123}))
        for variant in ('full', 'no-accessibility'):
            (root / f'Plektra-{version}-{variant}-unsigned.apk').write_bytes(b'unsigned test fixture')
            (root / f'Plektra-{version}-{variant}-sbom.cdx.json').write_text('{}')
        for name in (f'Plektra-{version}-source.tar.gz', 'plektra-lm-r05a-de-en-int8.tar.gz', 'RELEASE-NOTES.md',
                     'HIGHLIGHTS.txt', 'verification.json'):
            (root / name).write_bytes(b'test fixture')
        files = [p for p in root.iterdir() if p.is_file()]
        (root / 'SHA256SUMS.unsigned.txt').write_text(''.join(signing.digest(p) + '  ' + p.name + '\n' for p in files))
        return version

    def test_pin_uses_inherited_pipe_without_arguments_or_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            received = []
            environment = dict(os.environ)
            def run(args, **kwargs):
                self.assertNotIn('test-pin', ' '.join(args))
                self.assertIn('--yes', args)
                fd = kwargs['pass_fds'][0]
                self.assertEqual(str(fd), args[-1])
                received.append(os.read(fd, 100))
            with patch.object(signing.subprocess, 'run', side_effect=run):
                signing.sign_one(root / 'input.apk', root / 'output.apk', 'test-pin', root / 'signing.log')
            self.assertEqual([b'test-pin\n'], received)
            self.assertEqual(environment, dict(os.environ))
            self.assertEqual(b'', (root / 'signing.log').read_bytes())

    def test_one_prompt_for_both_and_zero_on_verified_resume(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.release(root)
            def sign(unsigned, signed, pin, log):
                self.assertEqual('test-pin', pin)
                signed.write_bytes(b'signed fixture')
            with patch.object(signing.getpass, 'getpass', return_value='test-pin') as prompt, \
                 patch.object(signing, 'sign_one', side_effect=sign) as signer, \
                 patch.object(signing, 'verify_signed'):
                signing.sign_release(root)
                self.assertEqual(1, prompt.call_count)
                self.assertEqual(2, signer.call_count)
                signing.sign_release(root)
                self.assertEqual(1, prompt.call_count)
                self.assertEqual(2, signer.call_count)

    def test_stops_after_first_failure_without_pin_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.release(root)
            with patch.object(signing.getpass, 'getpass', return_value='test-pin') as prompt, \
                 patch.object(signing, 'sign_one', side_effect=subprocess.CalledProcessError(1, ['signer'])) as signer:
                with self.assertRaises(subprocess.CalledProcessError):
                    signing.sign_release(root)
                self.assertEqual(1, prompt.call_count)
                self.assertEqual(1, signer.call_count)

    def test_invalid_inputs_fail_before_pin_prompt(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            version = self.release(root)
            (root / f'Plektra-{version}-full-unsigned.apk').write_bytes(b'changed')
            with patch.object(signing.getpass, 'getpass') as prompt:
                with self.assertRaises(ValueError):
                    signing.sign_release(root)
                prompt.assert_not_called()
