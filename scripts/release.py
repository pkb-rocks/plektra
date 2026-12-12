#!/usr/bin/env python3
"""Check, prepare, sign or prepare GitHub drafts for a Stable/Nightly pair."""
import argparse
from contextlib import contextmanager, ExitStack
from datetime import datetime
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import warnings
import sys
import zipfile

SCRIPTS = Path(__file__).resolve().parent
ROOT = SCRIPTS.parent
VARIANTS = ('full', 'no-accessibility')
RECIPE_DIR = ROOT / 'fdroiddata/metadata'


def versions(base, stamp):
    if not re.fullmatch(r'[0-9]{2}\.(0[1-9]|1[0-2])', base):
        raise ValueError('Expected YY.MM')
    if not re.fullmatch(r'20[0-9]{6}\.[0-9]{6}', stamp):
        raise ValueError('Expected a UTC timestamp YYYYMMDD.HHmmss')
    datetime.strptime(stamp, "%Y%m%d.%H%M%S")
    if stamp[2:6] != base.replace('.', ''):
        raise ValueError('Timestamp does not match release month')
    recipe = runpy.run_path(str(SCRIPTS / 'fdroid-recipe.py'))
    tags = {'stable': 'v' + base, 'nightly': f'nightly/v{base}-nightly.{stamp[6:]}Z'}
    releases = {}
    for channel, tag in tags.items():
        version, code = recipe['version_for'](channel, tag)
        app = 'rocks.pkb.plektra' + ('.nightly' if channel == 'nightly' else '')
        source = (RECIPE_DIR / (app + '.yml')).read_text()
        previous, = re.findall(r'^CurrentVersionCode: ([0-9]+)$', source, re.M)
        if tag == 'nightly/v26.12-nightly.09.233303Z':
            raise ValueError('Withdrawn Nightly cannot be released')
        if not 0 < code <= 2_100_000_000:
            raise ValueError(f'Invalid Android version code for {tag}')
        if code < int(previous):
            raise ValueError(f'Version code downgrade for {tag}')
        if code == int(previous) and f'    commit: {revision()}\n' not in source:
            raise ValueError(f'Cannot reuse version code for {tag} on another commit')
        releases[channel] = version, str(code), tag
    return releases


def builds(base, stamp, releases, directory):
    for channel, (version, code, _) in releases.items():
        helper = SCRIPTS / f'build-{channel}-release-unsigned.sh'
        for variant in (*VARIANTS, 'fdroid'):
            location = 'fdroid' if variant == 'fdroid' else 'github'
            apk = directory / channel / location / f'Plektra-{version}-{variant}-unsigned.apk'
            args = [code, '--output-apk', apk] if channel == 'stable' else [apk, '--timestamp', stamp]
            options = ['--fdroid'] if variant == 'fdroid' else ['--variant', variant]
            yield apk, [helper, base, *args, *options]
        bundle = directory / channel / 'play' / f'Plektra-{version}-play-unsigned.aab'
        yield bundle, [SCRIPTS / 'build-play-bundle-unsigned.sh', channel, base, bundle,
                       *([stamp] if channel == 'nightly' else [])]


def revision():
    def git(*args):
        return subprocess.check_output(['git', '--no-optional-locks', *args], cwd=ROOT, text=True).strip()
    if git('status', '--porcelain', '--untracked-files=normal'):
        raise ValueError('Use a clean release checkout')
    return git('rev-parse', 'HEAD')


def sums(files, directory):
    lines = []
    for path in files:
        if path.is_symlink() or not path.is_file():
            raise ValueError(f'Expected regular file: {path}')
        with path.open('rb') as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        lines.append(f'{digest}  {path.relative_to(directory)}\n')
    return ''.join(lines)


def save(path, data):
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        staged = Path(tmp) / path.name
        staged.write_bytes(data)
        os.link(staged, path)


def verify_payload(source, signed):
    def payload(archive):
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError('Duplicate archive entries')
        if source.suffix == '.aab':
            return {n for n in names if not re.fullmatch(
                r'META-INF/(MANIFEST\.MF|PLEKTRA\.(SF|RSA))', n, re.I)}
        return set(names)

    with zipfile.ZipFile(source) as before, zipfile.ZipFile(signed) as after:
        names = payload(before)
        if names != payload(after) or any(before.read(n) != after.read(n) for n in names):
            raise ValueError(f'Signed payload changed: {signed}')


def approved_hashes(directory, expected):
    return {directory / name: digest for digest, name in
            (line.split('  ', 1) for line in expected.decode().splitlines())}


def sign_or_verify(inputs, releases, sign, approved):
    python = os.environ.get('PLEKTRA_YKMAN_PYTHON', sys.executable)
    pin = None
    bundle_hashes = {}
    for path in inputs:
        if path.parent.name == 'fdroid':
            continue
        channel = path.parent.parent.name
        signed = path.with_name(path.name.replace('-unsigned.', '.'))
        if signed.is_symlink() or path.is_symlink() or not path.is_file():
            raise ValueError(f'Unexpected signing path: {path}')
        tool = [python, SCRIPTS / 'sign-play-bundle-piv.py', '--channel', channel]
        with tempfile.TemporaryDirectory(prefix='plektra-input-') as tmp:
            source = Path(tmp) / path.name
            shutil.copyfile(path, source)
            source.chmod(0o400)
            if sums([source], source.parent).split()[0] != approved[path]:
                raise ValueError(f'Input changed after approval: {path.name}')
            if sign and not signed.exists():
                if channel == 'nightly' and path.suffix == '.apk':
                    if pin is None:
                        resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
                        with warnings.catch_warnings():
                            warnings.simplefilter('error', getpass.GetPassWarning)
                            pin = getpass.getpass('PIV PIN for the pending Nightly APKs: ')
                        if not pin or len(pin) > 8 or any(c in pin for c in '\r\n\0'):
                            raise ValueError('Invalid PIN')
                    print(f'Signing {signed.name}. Confirm on the device when requested.', flush=True)
                    sign_one = runpy.run_path(str(SCRIPTS / 'sign-nightly-release.py'))['sign_one']
                    if sums([source], source.parent).split()[0] != approved[path]:
                        raise ValueError(f'Input changed during PIN prompt: {path.name}')
                    sign_one(source, signed, pin, Path(os.devnull))
                elif path.suffix == '.apk':
                    subprocess.run([SCRIPTS / f'sign-plektra-{channel}-apk-piv.sh', source, signed, '--yes'],
                                   check=True)
                else:
                    pin = None
                    subprocess.run([*tool, source, signed], check=True)
            if not signed.is_file() or signed.is_symlink():
                raise ValueError(f'Missing signed file: {signed}')
            if path.suffix == '.apk':
                verifier = [SCRIPTS / f'verify-plektra-{channel}-rotation-apk.sh', signed, releases[channel][1]]
            else:
                verifier = [*tool, '--verify', signed]
                before = sums([signed], signed.parent).encode()
            subprocess.run(verifier, check=True, stdout=sys.stderr)
            verify_payload(source, signed)
            if signed.suffix == '.aab':
                checksum = signed.with_suffix('.aab.sha256')
                data = sums([signed], signed.parent).encode()
                if data != before:
                    raise ValueError(f'Bundle changed during verification: {signed}')
                if checksum.is_symlink():
                    raise ValueError(f'Unexpected checksum symlink: {checksum}')
                if not checksum.exists():
                    if not sign:
                        raise ValueError(f'Missing {checksum.name}. Resume the sign stage to restore it.')
                    save(checksum, data)
                if not checksum.is_file() or checksum.read_bytes() != data:
                    raise ValueError(f'Bundle checksum mismatch: {checksum}')
                bundle_hashes[channel] = data.decode().split()[0]
    return bundle_hashes


@contextmanager
def build_tree(commit):
    """Build only committed inputs, excluding ignored assets and local build outputs."""
    with tempfile.TemporaryDirectory(prefix='plektra-source-') as tmp:
        archive = Path(tmp) / 'source.tar'
        tree = Path(tmp) / 'source'
        subprocess.run(['git', 'archive', '--format=tar', '-o', archive, commit], cwd=ROOT, check=True)
        with tarfile.open(archive) as source:
            source.extractall(tree, filter='data')
        save(tree / '.release-source-commit', (commit + '\n').encode())
        yield tree


def materialize(path, plan, produce):
    """Expose an output only after its producer and all checks have succeeded."""
    cache = path.parent / '.verified' / path.name
    if path.is_symlink() or cache.is_symlink() or cache.parent.is_symlink():
        raise ValueError(f'Unexpected symlink for {path}')
    if not cache.exists():
        if path.exists() or produce is None:
            raise ValueError(f'Missing verification record for {path}')
        cache.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=cache.parent) as tmp:
            stage = Path(tmp) / 'verified'
            stage.mkdir()
            output = Path(tmp) / path.name
            produce(output)
            if output.is_symlink() or not output.is_file() or not output.stat().st_size:
                raise ValueError(f'Missing or empty build output for {path}')
            output.rename(stage / path.name)
            output = stage / path.name
            proof = plan + '\n' + sums([output], stage)
            (stage / 'receipt').write_text(proof)
            stage.rename(cache)
    output = cache / path.name
    receipt = cache / 'receipt'
    if (receipt.is_symlink() or not receipt.is_file() or receipt.read_text() != plan + '\n' + sums([output], cache)):
        raise ValueError(f'Prepared checksums or plan differ for {path}')
    if not path.exists() and produce is not None:
        os.link(output, path)
    if not path.is_file() or not path.samefile(output):
        raise ValueError(f'Prepared checksums differ for {path}')


def prepared(directory, releases, jobs, prepare=False):
    commit = revision()
    config = {'source': 'git-archive', 'abi': 'arm64-v8a', 'bundled_lm': False, 'direct_nightly_upload': 'https://plektra.pkb.rocks',
              'other_upload': '', 'commands': [[str(arg) for arg in cmd] for cmd in jobs.values()]}
    metadata = json.dumps({'commit': commit, 'releases': releases, 'config': config}, indent=2).encode()
    record = directory / 'release.json'
    checksums = directory / 'SHA256SUMS.unsigned.txt'
    if any(p.is_symlink() for p in (directory.parent, directory, record, checksums)):
        raise ValueError('Unexpected release symlink')
    if prepare and not directory.exists():
        directory.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=directory.parent) as tmp:
            initial = Path(tmp) / 'plan'
            initial.mkdir()
            (initial / record.name).write_bytes(metadata)
            initial.rename(directory)
    if record.read_bytes() != metadata:
        raise ValueError('Source, configuration or version differs from preparation')
    plan = hashlib.sha256(metadata).hexdigest()
    pending = prepare and not checksums.exists()
    files = [record, *jobs]
    assets = {}
    producers = {}
    for path, command in jobs.items():
        def build(output, path=path, command=command):
            nonlocal tree
            if tree is None:
                tree = stack.enter_context(build_tree(commit))
            helper = tree / 'scripts' / command[0].name
            subprocess.run([helper, *(output if arg == path else arg for arg in command[1:])],
                           cwd=tree, check=True)
            if revision() != commit:
                raise ValueError('Source changed during preparation')
        producers[path] = build
    for channel, (version, _, _) in releases.items():
        github = directory / channel / 'github'
        source = github / f'Plektra-{version}-source.tar.gz'
        def archive(output, version=version):
            with output.open('xb') as stream:
                subprocess.run(['git', 'archive', '--format=tar.gz', f'--prefix=Plektra-{version}/', commit],
                               stdout=stream, cwd=ROOT, check=True)
        producers[source] = archive
        files.append(source)
        assets[channel] = [github / f'Plektra-{version}-{v}.apk' for v in VARIANTS] + [source]
        for variant in VARIANTS:
            stem = f'Plektra-{version}-{variant}'
            sbom = github / f'{stem}-sbom.cdx.json'
            def extract(output, apk=github / f'{stem}-unsigned.apk'):
                with zipfile.ZipFile(apk) as package:
                    output.write_bytes(package.read('assets/plektra-sbom.cdx.json'))
            producers[sbom] = extract
            files.append(sbom)
            assets[channel].append(sbom)
    for path in producers:
        if path.parent.is_symlink() or path.parent.parent.is_symlink():
            raise ValueError(f'Unexpected symlink for {path}')
    tree = None
    with ExitStack() as stack:
        for path, producer in producers.items():
            materialize(path, plan, producer if pending else None)
    expected = sums(files, directory).encode()
    if pending:
        if revision() != commit:
            raise ValueError('Source changed during preparation')
        save(checksums, expected)
    if checksums.read_bytes() != expected:
        raise ValueError('Prepared input checksums differ')
    return commit, files, assets, expected


def verified_play_bundles(base: str, stamp: str) -> dict[str, dict]:
    releases = versions(base, stamp)
    directory = ROOT / 'release' / releases['nightly'][0]
    jobs = dict(builds(base, stamp, releases, directory))
    commit, _, _, expected = prepared(directory, releases, jobs)
    bundles = [path for path in jobs if path.suffix == '.aab']
    hashes = sign_or_verify(bundles, releases, False, approved_hashes(directory, expected))
    result = {}
    for path in bundles:
        channel = path.parent.parent.name
        version, code, _ = releases[channel]
        signed = path.with_name(path.name.replace('-unsigned.', '.'))
        result[channel] = dict(path=signed, version=version, code=int(code), commit=commit,
                               sha256=hashes[channel])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('stage', choices=('check', 'prepare', 'sign', 'drafts'))
    parser.add_argument('base')
    parser.add_argument('--timestamp', required=True)
    parser.add_argument('--stable-notes', type=Path)
    parser.add_argument('--nightly-notes', type=Path)
    parser.add_argument('--execute', metavar='APPROVAL', help='SHA-256 of both previewed GitHub plans')
    args = parser.parse_args()
    notes = {'stable': args.stable_notes, 'nightly': args.nightly_notes}
    if args.execute is not None or any(notes.values()):
        if args.stage != 'drafts' or not all(notes.values()):
            parser.error('Use drafts with both --stable-notes and --nightly-notes')
        if args.stable_notes.samefile(args.nightly_notes):
            parser.error('Provide distinct Stable and Nightly notes files')
        if __package__:
            from .github_drafts import Draft, prepare_drafts
        else:
            from github_drafts import Draft, prepare_drafts
    drafts = []
    listing = {}
    releases = versions(args.base, args.timestamp)
    directory = ROOT / 'release' / releases['nightly'][0]
    jobs = dict(builds(args.base, args.timestamp, releases, directory))
    if args.stage != 'drafts':
        for channel, (version, code, tag) in releases.items():
            print(channel, tag, code, flush=True)
        print(directory, flush=True)
    if args.stage == 'check':
        for command in jobs.values():
            print(*command)
        if not directory.exists():
            return

    commit, files, assets, expected = prepared(directory, releases, jobs, args.stage == 'prepare')
    if args.stage == 'prepare':
        return
    if args.stage == 'check':
        print('Prepared inputs match.')
        return
    if args.stage == 'sign':
        print(expected.decode(), flush=True)
        if (not sys.stdin.isatty() or not sys.stdout.isatty()
                or input('Sign four GitHub APKs and two Play bundles? [y/N] ') != 'y'):
            raise ValueError('Interactive signing approval required')
        if sums(files, directory).encode() != expected:
            raise ValueError('Inputs changed during approval')
    hashes = sign_or_verify(jobs, releases, args.stage == 'sign', approved_hashes(directory, expected))
    for channel, paths in assets.items():
        folder = paths[0].parent
        final = folder / 'SHA256SUMS.txt'
        data = sums(paths, folder).encode()
        if args.stage == 'sign' and not final.exists():
            save(final, data)
        if final.is_symlink() or final.read_bytes() != data:
            raise ValueError(f'Checksum mismatch: {final}')
        if args.stage == 'drafts':
            if notes[channel]:
                drafts.append(Draft(channel, releases[channel][2], commit, notes[channel], paths, data))
            else:
                bundle = directory / channel / 'play' / f'Plektra-{releases[channel][0]}-play.aab'
                listing[channel] = dict(tag=releases[channel][2], commit=commit,
                                        github=[str(p) for p in [*paths, final]],
                                        play=dict(path=str(bundle), sha256=hashes[channel]))
    if drafts:
        prepare_drafts(drafts, args.execute)
    elif listing:
        print(json.dumps(listing, indent=2))


if __name__ == '__main__':
    os.umask(0o077)
    try:
        main()
    except (ValueError, OSError, getpass.GetPassWarning, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        sys.exit(f'Release stopped: {error}')
