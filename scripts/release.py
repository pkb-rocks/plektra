#!/usr/bin/env python3
"""Check, prepare, sign or prepare GitHub drafts for a Stable/Nightly pair."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import time
from contextlib import contextmanager, ExitStack
from datetime import datetime, timezone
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
CHANNEL_SMOKE_CLASSES = (
    'rocks.pkb.plektra.FlavorBuildConfigTest',
    'rocks.pkb.plektra.ImeIdentityTest',
    'rocks.pkb.plektra.update.UpdateCheckerFlavorLogicTest',
)
NIGHTLY_FLAVOR_SMOKE_CLASSES = (
    *CHANNEL_SMOKE_CLASSES,
    'rocks.pkb.plektra.settings.SettingsEngineTest',
    'rocks.pkb.plektra.training.TypingTrainingSharingLinkTest',
)


def versions(base, stamp, *, nightly_only=False):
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
        publishing = channel == 'nightly' or not nightly_only
        if publishing and code == int(previous) and f'    commit: {revision()}\n' not in source:
            raise ValueError(f'Cannot reuse version code for {tag} on another commit')
        releases[channel] = version, str(code), tag
    return releases


def stamped_version():
    path = ROOT / 'gradle/release.properties'
    props = dict(line.split('=', 1) for line in path.read_text().splitlines())
    base = props['PLEKTRA_VERSION_NAME']
    suffix = props['PLEKTRA_NIGHTLY_VERSION_SUFFIX']
    if not re.fullmatch(r'-nightly\.[0-9]{2}\.[0-9]{6}Z', suffix):
        raise ValueError(f'Invalid Nightly timestamp in {path}')
    return base, '20' + base.replace('.', '') + suffix[len('-nightly.'):-1]


def candidate_recipe(channel, tag, commit):
    recipe = runpy.run_path(str(SCRIPTS / 'fdroid-recipe.py'))
    return recipe['render'](channel, tag, commit, candidate=True)


def version_stamp(releases, write=False):
    """The same committed values drive Gradle and F-Droid's native tag scanner."""
    recipe = runpy.run_path(str(SCRIPTS / 'fdroid-recipe.py'))
    path = ROOT / recipe['VERSION_FILE']
    data = recipe['release_properties'](releases).encode()
    if path.is_symlink():
        raise ValueError(f'Unexpected symlink: {path}')
    if path.is_file() and path.read_bytes() == data:
        return
    if not write:
        raise ValueError('Run the stamp stage and commit gradle/release.properties before preparing')
    if subprocess.check_output(['git', 'status', '--porcelain', '--', str(path)], cwd=ROOT):
        raise ValueError(f'Uncommitted changes in {path}')
    path.write_bytes(data)


def reproduce(commit, jobs, approved, verified=None):
    """Independently rebuild approved unsigned packages without Gradle output caching."""
    with build_tree(commit) as tree, tempfile.TemporaryDirectory(prefix='plektra-rebuild-') as tmp:
        env = build_env(tree, '1')
        env['GRADLE_OPTS'] = env.get('GRADLE_OPTS', '') + ' -Dorg.gradle.caching=false'
        env['PLEKTRA_REBUILD'] = 'true'
        for path, command in jobs.items():
            output = Path(tmp) / path.name
            helper = tree / 'scripts' / command[0].name
            subprocess.run([helper, *(output if arg == path else arg for arg in command[1:])],
                           cwd=tree, env=env, check=True)
            actual = sums([output], output.parent).split()[0]
            if actual != approved[path]:
                raise ValueError(f'Rebuild mismatch: {path.name}: {actual} != {approved[path]}')
            if verified:
                verified(path)
            print(f'{actual}  {path.name}', flush=True)
    if revision() != commit:
        raise ValueError('Source changed during reproduction')


def builds(base, stamp, releases, directory):
    for channel, (version, code, _) in releases.items():
        helper = SCRIPTS / f'build-{channel}-release-unsigned.sh'
        for variant in (*VARIANTS, 'fdroid'):
            location = 'fdroid' if variant == 'fdroid' else 'github'
            apk = directory / channel / location / f'Plektra-{version}-{variant}-unsigned.apk'
            args = [code, '--output-apk', apk] if channel == 'stable' else [apk, '--timestamp', stamp]
            options = ['--fdroid'] if variant == 'fdroid' else ['--variant', variant]
            yield apk, [helper, base, *args, *options, '--skip-unit-tests']
        bundle = directory / channel / 'play' / f'Plektra-{version}-play-unsigned.aab'
        yield bundle, [SCRIPTS / 'build-play-bundle-unsigned.sh', channel, base, bundle,
                       *([stamp] if channel == 'nightly' else []), '--skip-unit-tests']


def qa_checks(releases, commit):
    """Single canonical StableDebug suite (with mandatory 9 v3 model tests) plus variant/NightlyRelease smokes."""
    base, stable_code, _ = releases['stable']
    nightly_version, nightly_code, _ = releases['nightly']
    nightly_suffix = nightly_version.removeprefix(base)
    common = [
        f'-PPLEKTRA_GIT_COMMIT={commit}',
        '-PPLEKTRA_GIT_DIRTY=false',
        '-PPLEKTRA_ABI_FILTERS=arm64-v8a',
        '-PPLEKTRA_BUNDLED_LM_DIR=',
        f'-PPLEKTRA_VERSION_NAME={base}',
        f'-PPLEKTRA_VERSION_CODE={stable_code}',
        f'-PPLEKTRA_NIGHTLY_VERSION_CODE={nightly_code}',
        f'-PPLEKTRA_NIGHTLY_VERSION_SUFFIX={nightly_suffix}',
    ]
    return [
        [SCRIPTS / 'ci-variants.py', *(f'--gradle-arg={arg}' for arg in common)],
        [SCRIPTS / 'ci-variants.py', '--fdroid', *(f'--gradle-arg={arg}' for arg in common)],
        [SCRIPTS / 'ci-tests.py', 'run', '--variant', 'StableDebug', '--require-v3-models',
         '--report-name', 'release-canonical',
         *(f'--gradle-arg={arg}' for arg in (*common, '-Pplektra.typingTrainingUploadUrl='))],
        [SCRIPTS / 'ci-tests.py', 'run', '--variant', 'NightlyRelease',
         '--report-name', 'release-nightly-smoke',
         *(arg for cls in NIGHTLY_FLAVOR_SMOKE_CLASSES for arg in ('--class', cls)),
         *(f'--gradle-arg={arg}' for arg in (*common, '-PPLEKTRA_UNSIGNED_RELEASE_BUILD=true',
                                             '-Pplektra.typingTrainingUploadUrl=https://plektra.pkb.rocks'))],
        *([SCRIPTS / 'ci-tests.py', 'run', '--variant', f'Play{channel}Release',
           *(arg for cls in CHANNEL_SMOKE_CLASSES for arg in ('--class', cls)),
           *(f'--gradle-arg={arg}' for arg in (*common, '-PPLEKTRA_UNSIGNED_RELEASE_BUILD=true',
                                               '-PPLEKTRA_FDROID_BUILD=false',
                                               '-Pplektra.typingTrainingUploadUrl='))]
          for channel in ('Stable', 'Nightly')),
        [SCRIPTS / 'release-gradle.py', ':app:lintStableDebug', '--console=plain', *common],
        [SCRIPTS / 'check-lint.py', 'app/build/reports/lint-results-stableDebug.xml'],
    ]


def _qa_env():
    env = dict(os.environ, PLEKTRA_REQUIRE_AGE_CLI="true")
    if not env.get('ANDROID_HOME'):
        for candidate in (env.get('ANDROID_SDK_ROOT', ''), str(Path.home() / 'Android/Sdk'),
                          str(Path.home() / 'Library/Android/sdk'), '/opt/android-sdk', '/usr/lib/android-sdk'):
            if candidate and Path(candidate).is_dir():
                env['ANDROID_HOME'] = candidate
                break
    return env


def run_qa(commit, qa_commands):
    with build_tree(commit) as tree:
        env = build_env(tree, '2')
        result = subprocess.run([sys.executable, tree / 'scripts/ci-lm-bundles.py'],
                                cwd=tree, env=env, capture_output=True, text=True, check=True)
        if not result.stdout.strip():
            raise ValueError('Missing verified model bundle directory')
        for script, *args in qa_commands:
            cmd_env = env
            if '--require-v3-models' in args:
                cmd_env = dict(env, PLEKTRA_LM_BUNDLES_DIR=result.stdout.strip().splitlines()[-1])
            command = [tree / 'scripts' / script.name, *args]
            if script.name != 'release-gradle.py':
                command.insert(0, sys.executable)
            subprocess.run(command, cwd=tree, env=cmd_env, check=True)
            if revision() != commit:
                raise ValueError('Source changed during QA')


def build_env(tree, slot):
    return dict(_qa_env(), PLEKTRA_RELEASE_SLOT=slot,
                PLEKTRA_RELEASE_GRADLE=str(tree / 'scripts/release-gradle.py'))


def rebuild_all(base, commit):
    """Only reduce coverage when the previous monthly release is an ancestor."""
    year, month = map(int, base.split('.'))
    previous = f'v{year if month > 1 else year - 1:02d}.{month - 1 if month > 1 else 12:02d}'
    tag = 'refs/tags/' + previous
    try:
        def git(*args):
            return subprocess.check_output(['git', *args], cwd=ROOT, stderr=subprocess.DEVNULL)
        if git('rev-parse', '--is-shallow-repository').strip() != b'false':
            return True
        ancestor = git('rev-parse', '--verify', tag + '^{commit}').decode().strip()
        git('merge-base', '--is-ancestor', ancestor, commit)
        if ('PLEKTRA_VERSION_NAME=' + previous[1:]).encode() not in git(
                'show', ancestor + ':gradle/release.properties').splitlines():
            return True
        changed = git('diff', '--name-only', '--no-renames', '-z', ancestor, commit).split(b'\0')
    except (subprocess.CalledProcessError, UnicodeError):
        return True
    return any(path and build_sensitive(os.fsdecode(path)) for path in changed)


def build_sensitive(path):
    if path == 'gradle/release.properties':
        return False
    if path.startswith(('docs/', 'fastlane/', '.github/release-templates/')) or path.endswith('.md'):
        return False
    # Treat unknown files and source-set build rules as build changes.
    return not re.fullmatch(r'app/src/[^/]+/(?:java|kotlin|res|assets)/.+\.(?:kt|java|xml|png|webp|json|txt|ttf)', path)


def require_proof(path, data, *, create=False):
    if path.is_symlink() or path.parent.is_symlink():
        raise ValueError(f'Unexpected proof symlink: {path}')
    if create and not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        save(path, data)
    if not path.is_file() or path.read_bytes() != data:
        raise ValueError(f'Missing or stale release proof: {path}')


def proofs(directory, jobs, expected):
    digest = hashlib.sha256(expected).hexdigest()
    scope = json.loads((directory / 'release.json').read_bytes())['rebuild']
    folder = directory / '.verified'
    qa = folder / 'qa', f'qa {digest}\n'.encode()
    rebuilds = {
        path: (folder / (path.name + '.reproduced'), f'reproduced {digest} {path.name}\n'.encode())
        for path in jobs if scope == 'all' or path.parent.name == 'fdroid'
    }
    return qa, rebuilds


def require_delivery(directory, jobs, expected):
    qa, rebuilds = proofs(directory, jobs, expected)
    for proof in (qa, *rebuilds.values()):
        require_proof(*proof)


def verify_rebuilds(directory, commit, jobs, expected):
    _, checks = proofs(directory, jobs, expected)
    pending = {}
    for path, (proof, data) in checks.items():
        if proof.exists() or proof.is_symlink():
            require_proof(proof, data)
        else:
            pending[path] = jobs[path]
    if pending:
        def verified(path):
            require_proof(*checks[path], create=True)
        reproduce(commit, pending, approved_hashes(directory, expected), verified)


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
        if source.name.endswith('-fdroid-unsigned.apk'):
            # F-Droid copies the signing block onto its rebuild. Re-alignment by
            # apksigner changes local ZIP headers even when every entry decodes identically.
            with source.open('rb') as original, signed.open('rb') as reference:
                block = 1024 * 1024
                for offset in range(0, before.start_dir, block):
                    size = min(block, before.start_dir - offset)
                    if original.read(size) != reference.read(size):
                        raise ValueError(f'Signed F-Droid ZIP layout changed: {signed}')
        if names != payload(after) or any(before.read(n) != after.read(n) for n in names):
            raise ValueError(f'Signed payload changed: {signed}')


def approved_hashes(directory, expected):
    return {directory / name: digest for digest, name in
            (line.split('  ', 1) for line in expected.decode().splitlines())}


def signed_path(path):
    folder = path.parent.parent / 'github' if path.parent.name == 'fdroid' else path.parent
    return folder / path.name.replace('-unsigned.', '.')


def signing_approval(directory, jobs, expected, sign=False):
    proof = directory / '.verified/signing'
    any_signed = any(signed_path(path).exists() for path in jobs)
    require_proof(proof, hashlib.sha256(expected).hexdigest().encode() + b'\n',
                  create=sign and not any_signed)


def signed_batch(directory, jobs, expected, *, create=False):
    """Neither delivery path may race a failed or incomplete signing round."""
    outputs = [signed_path(path) for path in jobs]
    data = hashlib.sha256(expected).hexdigest() + '\n' + sums(outputs, directory)
    require_proof(directory / '.verified/signed-batch', data.encode(), create=create)


def play_tool(channel):
    return [os.environ.get('PLEKTRA_YKMAN_PYTHON', sys.executable),
            SCRIPTS / 'sign-play-bundle-piv.py', '--channel', channel]


def play_identity(channel):
    return json.loads(subprocess.check_output([*play_tool(channel), '--public-identity']))


def verification_cache(path, approved, checksum):
    # Only trust receipts from this local checkout, never an imported release directory.
    root = path.parents[2]
    if root.parent != ROOT / 'release' or not (ROOT / '.git').exists():
        return None
    private = Path(subprocess.check_output(
        ['git', 'rev-parse', '--absolute-git-dir'], cwd=ROOT, text=True).strip())
    identity = play_identity(path.parents[1].name)['fingerprint'] if path.suffix == '.aab' else ''
    key = json.dumps([approved[root / 'release.json'], approved[path], identity, checksum.decode()])
    return private / 'plektra-verified' / hashlib.sha256(key.encode()).hexdigest()


def verify_signature(signed, channel, releases):
    if signed.suffix == '.apk':
        verifier = [SCRIPTS / f'verify-plektra-{channel}-rotation-apk.sh', signed, releases[channel][1]]
    else:
        verifier = [*play_tool(channel), '--verify', signed]
    subprocess.run(verifier, check=True, stdout=sys.stderr)


def verify_signed(path, source, signed, releases, approved, *, record=False):
    channel = path.parents[1].name
    before = sums([signed], signed.parent).encode()
    cache = verification_cache(path, approved, before)
    if cache and (cache.exists() or cache.is_symlink()):
        require_proof(cache, before)
        return before
    verify_signature(signed, channel, releases)
    verify_payload(source, signed)
    if sums([signed], signed.parent).encode() != before:
        raise ValueError(f'Signed output changed during verification: {signed}')
    if cache and record:
        require_proof(cache, before, create=True)
    return before


def bundle_sidecar(signed, data, create):
    checksum = signed.with_suffix('.aab.sha256')
    if checksum.is_symlink():
        raise ValueError(f'Unexpected checksum symlink: {checksum}')
    if not checksum.exists():
        if not create:
            raise ValueError(f'Missing {checksum.name}. Resume the sign stage to restore it.')
        save(checksum, data)
    if not checksum.is_file() or checksum.read_bytes() != data:
        raise ValueError(f'Bundle checksum mismatch: {checksum}')


def sign_or_verify(inputs, releases, sign, approved):
    pin = None
    bundle_hashes = {}
    for path in inputs:
        channel = path.parent.parent.name
        signed = signed_path(path)
        if signed.is_symlink() or path.is_symlink() or not path.is_file():
            raise ValueError(f'Unexpected signing path: {path}')
        tool = play_tool(channel)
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
            data = verify_signed(path, source, signed, releases, approved, record=sign)
            if signed.suffix == '.aab':
                bundle_sidecar(signed, data, sign)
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


def prepared(directory, releases, jobs, prepare=False, full=False, before_build=None):
    commit = revision()
    qa = qa_checks(releases, commit)
    record = directory / 'release.json'
    if record.is_symlink():
        raise ValueError('Unexpected plan symlink')
    # Store only paths relative to the source and release roots.
    def portable(command):
        return [command[0].name, *(str(arg.relative_to(directory)) if isinstance(arg, Path) else arg
                                   for arg in command[1:])]
    config = {'source': 'git-archive', 'abi': 'arm64-v8a', 'bundled_lm': False,
              'qa': [portable(cmd) for cmd in qa],
              'commands': [portable(cmd) for cmd in jobs.values()]}
    if record.exists() and json.loads(record.read_bytes()).get('rebuild') == 'all':
        full = True
    scope = 'all' if full or rebuild_all(releases['stable'][0], commit) else 'fdroid'
    metadata = json.dumps({'commit': commit, 'releases': releases, 'config': config,
                           'rebuild': scope}, indent=2).encode()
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
                           cwd=tree, env=build_env(tree, '1'), check=True)
            if revision() != commit:
                raise ValueError('Source changed during preparation')
        producers[path] = build
    for channel, (version, _, tag) in releases.items():
        appid = 'rocks.pkb.plektra' + ('.nightly' if channel == 'nightly' else '')
        metadata_path = directory / channel / 'fdroid' / (appid + '.yml')
        def render_metadata(output, channel=channel, tag=tag):
            output.write_text(candidate_recipe(channel, tag, commit))
        producers[metadata_path] = render_metadata
        files.append(metadata_path)
        github = directory / channel / 'github'
        source = github / f'Plektra-{version}-source.tar.gz'
        def archive(output, version=version):
            with output.open('xb') as stream:
                subprocess.run(['git', 'archive', '--format=tar.gz', f'--prefix=Plektra-{version}/', commit],
                               stdout=stream, cwd=ROOT, check=True)
        producers[source] = archive
        files.append(source)
        variants = (*VARIANTS, 'fdroid')
        assets[channel] = [github / f'Plektra-{version}-{v}.apk' for v in variants] + [source]
        for variant in variants:
            stem = f'Plektra-{version}-{variant}'
            sbom = github / f'{stem}-sbom.cdx.json'
            folder = directory / channel / 'fdroid' if variant == 'fdroid' else github
            def extract(output, apk=folder / f'{stem}-unsigned.apk'):
                with zipfile.ZipFile(apk) as package:
                    output.write_bytes(package.read('assets/plektra-sbom.cdx.json'))
            producers[sbom] = extract
            files.append(sbom)
            assets[channel].append(sbom)
    for path in producers:
        if path.parent.is_symlink() or path.parent.parent.is_symlink():
            raise ValueError(f'Unexpected symlink for {path}')
    if pending and before_build:
        before_build()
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


def pipeline(directory, releases, jobs, stage, full=False, serial=False):
    start = time.monotonic()
    coordinator = Path(os.environ.get('PLEKTRA_GRADLE_COORDINATOR') or
                       Path.home() / 'gits/GitHub/agent-config/tools/android-gradle')
    if not coordinator.is_file() and os.environ.get('PLEKTRA_GRADLE_COORDINATOR'):
        raise ValueError(f'Missing Gradle coordinator: {coordinator}')
    parallel = coordinator.is_file() and not serial
    with tempfile.TemporaryDirectory(prefix='plektra-lanes-') as tmp, ThreadPoolExecutor(1) as pool:
        if coordinator.is_file():
            os.environ['PLEKTRA_GRADLE_COORDINATOR'] = str(coordinator.resolve())
        os.environ['PLEKTRA_RELEASE_ADMISSION'] = str(Path(tmp) / 'admission')
        commit = revision()
        qa = qa_checks(releases, commit)
        pending = None

        def start_qa():
            nonlocal pending
            if stage == 'prepare' and parallel and not (directory / '.verified/qa').exists():
                pending = pool.submit(run_qa, commit, qa)

        source, files, _, expected = prepared(directory, releases, jobs,
                                               stage in ('prepare', 'package'), full, start_qa)
        if source != commit:
            raise ValueError('Source changed before packaging')
        print(f'Signing ready after {time.monotonic()-start:.1f}s. '
              f'SHA256SUMS.unsigned.txt SHA-256: {hashlib.sha256(expected).hexdigest()}', flush=True)
        if stage == 'package':
            return
        proof, _ = proofs(directory, jobs, expected)
        if stage in ('prepare', 'qa') and pending is None:
            if proof[0].exists() or proof[0].is_symlink():
                require_proof(*proof)
            elif parallel:
                pending = pool.submit(run_qa, commit, qa)
            else:
                run_qa(commit, qa)
                require_proof(*proof, create=True)
        if pending is not None:
            def record_qa():
                pending.result()
                require_proof(*proof, create=True)
            recorded = pool.submit(record_qa)
        if stage in ('prepare', 'reproduce'):
            verify_rebuilds(directory, commit, jobs, expected)
        if pending is not None:
            recorded.result()
        if revision() != commit or sums(files, directory).encode() != expected:
            raise ValueError('Source or packages changed during release checks')
        if stage == 'prepare':
            require_delivery(directory, jobs, expected)
            print(f'All release checks passed after {time.monotonic()-start:.1f}s.', flush=True)


def verified_play_bundles(base: str, stamp: str) -> dict[str, dict]:
    releases = versions(base, stamp)
    version_stamp(releases)
    directory = ROOT / 'release' / releases['nightly'][0]
    jobs = dict(builds(base, stamp, releases, directory))
    commit, files, _, expected = prepared(directory, releases, jobs)
    require_delivery(directory, jobs, expected)
    signing_approval(directory, jobs, expected)
    signed_batch(directory, jobs, expected)
    bundles = [path for path in jobs if path.suffix == '.aab']
    hashes = sign_or_verify(bundles, releases, False, approved_hashes(directory, expected))
    result = {}
    for path in bundles:
        channel = path.parent.parent.name
        version, code, _ = releases[channel]
        signed = path.with_name(path.name.replace('-unsigned.', '.'))
        result[channel] = dict(path=signed, version=version, code=int(code), commit=commit,
                               sha256=hashes[channel])
    if revision() != commit or sums(files, directory).encode() != expected:
        raise ValueError('Release changed during verification')
    require_delivery(directory, jobs, expected)
    signed_batch(directory, jobs, expected)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('stage', choices=('stamp', 'check', 'package', 'qa', 'prepare', 'reproduce', 'sign', 'drafts'))
    parser.add_argument('--full-rebuild', action='store_true', help='Require all eight rebuilds from the first package')
    parser.add_argument('--serial', action='store_true', help='Run packaging and QA sequentially')
    parser.add_argument('base', nargs='?')
    parser.add_argument('--timestamp')
    parser.add_argument('--nightly-only', action='store_true', help='Stamp a standalone Nightly for this month')
    parser.add_argument('--stable-notes', type=Path)
    parser.add_argument('--nightly-notes', type=Path)
    parser.add_argument('--execute', metavar='APPROVAL', help='SHA-256 of both previewed GitHub plans')
    args = parser.parse_args()
    if args.full_rebuild and args.stage not in ('prepare', 'package'):
        parser.error('Choose --full-rebuild when starting prepare or package')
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
    if args.nightly_only and args.stage != 'stamp':
        parser.error('--nightly-only applies only to stamp')
    if bool(args.base) != bool(args.timestamp):
        parser.error('Supply both the month and --timestamp, or neither')
    if not args.base:
        if args.stage == 'stamp':
            now = datetime.now(timezone.utc)
            args.base, args.timestamp = now.strftime('%y.%m'), now.strftime('%Y%m%d.%H%M%S')
        else:
            args.base, args.timestamp = stamped_version()
    releases = versions(args.base, args.timestamp, nightly_only=args.nightly_only)
    if args.stage == 'stamp':
        version_stamp(releases, write=True)
        for channel, (_, code, tag) in releases.items():
            if not args.nightly_only or channel == 'nightly':
                print(channel, tag, code)
        print('Include gradle/release.properties in the release commit before tagging.')
        return
    version_stamp(releases)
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

    if args.stage in ('prepare', 'package', 'qa', 'reproduce'):
        pipeline(directory, releases, jobs, args.stage, args.full_rebuild, args.serial)
        return
    commit, files, assets, expected = prepared(directory, releases, jobs)
    if args.stage == 'drafts':
        require_delivery(directory, jobs, expected)
        signed_batch(directory, jobs, expected)
    if args.stage == 'check':
        print('Signing inputs match.', hashlib.sha256(expected).hexdigest())
        require_delivery(directory, jobs, expected)
        print('QA and rebuilds verified.')
        return
    if args.stage == 'sign':
        print(expected.decode(), flush=True)
        print('SHA256SUMS.unsigned.txt SHA-256:', hashlib.sha256(expected).hexdigest(), flush=True)
        if (not sys.stdin.isatty() or not sys.stdout.isatty()
                or input('Sign four direct APKs, two F-Droid APKs and two Play bundles? [y/N] ') != 'y'):
            raise ValueError('Interactive signing approval required')
        if sums(files, directory).encode() != expected:
            raise ValueError('Inputs changed during approval')
    signing_approval(directory, jobs, expected, args.stage == 'sign')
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
    signed_batch(directory, jobs, expected, create=args.stage == 'sign')
    if args.stage == 'drafts':
        if revision() != commit or sums(files, directory).encode() != expected:
            raise ValueError('Release changed during verification')
        require_delivery(directory, jobs, expected)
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
