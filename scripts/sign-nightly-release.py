#!/usr/bin/env python3
"""Sign both prepared Nightly APKs with one hidden PIN prompt and resumable verification."""
import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
import resource
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_checksums(release):
    for line in (release / 'SHA256SUMS.unsigned.txt').read_text().splitlines():
        expected, name = line.split('  ', 1)
        if Path(name).name != name or digest(release / name) != expected:
            raise ValueError('Input checksum mismatch: ' + name)


def verify_signed(unsigned, signed, code):
    result = subprocess.run([str(ROOT / 'scripts/verify-plektra-nightly-rotation-apk.sh'), str(signed), str(code)],
                            capture_output=True, text=True)
    if result.returncode:
        raise ValueError('Signature verification failed; file preserved: ' + signed.name)
    with zipfile.ZipFile(unsigned) as source, zipfile.ZipFile(signed) as output:
        if source.namelist() != output.namelist():
            raise ValueError('Signed APK entry list differs: ' + signed.name)
        for name in source.namelist():
            if hashlib.sha256(source.read(name)).digest() != hashlib.sha256(output.read(name)).digest():
                raise ValueError('Signed APK content differs: ' + signed.name)


def sign_one(unsigned, signed, pin, log):
    read_fd, write_fd = os.pipe()
    try:
        os.write(write_fd, pin.encode('utf-8') + b'\n')
        os.close(write_fd)
        write_fd = None
        with log.open('wb') as output:
            subprocess.run([str(ROOT / 'scripts/sign-plektra-nightly-apk-piv.sh'), str(unsigned), str(signed),
                            '--yes', '--pin-fd', str(read_fd)], pass_fds=(read_fd,), stdout=output, check=True)
    finally:
        os.close(read_fd)
        if write_fd is not None:
            os.close(write_fd)


def sign_release(release):
    verify_checksums(release)
    metadata = json.loads((release / 'release-metadata.json').read_text())
    version, code = metadata['full_version'], metadata['version_code']
    pairs = [(release / f'Plektra-{version}-{variant}-unsigned.apk', release / f'Plektra-{version}-{variant}.apk')
             for variant in ('full', 'no-accessibility')]
    pending = []
    for unsigned, signed in pairs:
        if signed.exists():
            verify_signed(unsigned, signed, code)
            print('Already signed and verified: ' + signed.name, flush=True)
        else:
            pending.append((unsigned, signed))
    pin = None
    try:
        if pending:
            pin = getpass.getpass('YubiKey PIV PIN (once for both APKs): ')
            if not pin or '\n' in pin or '\r' in pin:
                raise ValueError('Empty or invalid PIN')
        for unsigned, signed in pending:
            print('Signing ' + signed.name + '. Touch the YubiKey when it requests your touch.', flush=True)
            sign_one(unsigned, signed, pin, release / 'diagnostics' / (signed.stem + '.signing.log'))
            verify_signed(unsigned, signed, code)
            print('Signed and verified: ' + signed.name, flush=True)
    finally:
        pin = None
    assets = [signed for _, signed in pairs]
    assets += [release / f'Plektra-{version}-source.tar.gz']
    assets += [release / f'Plektra-{version}-{variant}-sbom.cdx.json' for variant in ('full', 'no-accessibility')]
    assets += [release / name for name in ('plektra-lm-r05a-de-en-int8.tar.gz', 'RELEASE-NOTES.md', 'HIGHLIGHTS.txt',
                                         'release-metadata.json', 'verification.json')]
    checksums = ''.join(digest(path) + '  ' + path.name + '\n' for path in assets)
    final = release / 'SHA256SUMS.txt'
    if final.exists():
        if dict(line.split('  ', 1)[::-1] for line in final.read_text().splitlines()) != {path.name: digest(path) for path in assets}:
            raise ValueError('Existing signed checksums differ; file preserved')
    else:
        with final.open('x') as output:
            output.write(checksums)
    print('Both APKs signed and verified. Ready for publication.', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('release_dir', type=Path)
    args = parser.parse_args()
    if not sys.stdin.isatty():
        parser.error('Run in your own interactive Terminal')
    os.umask(0o077)
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    try:
        sign_release(args.release_dir.resolve())
    except (ValueError, OSError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        print('Signing stopped: ' + str(error) + '. Run again to resume; no automatic PIN retry.', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
