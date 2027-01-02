import hashlib
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from scripts import release

SCRIPTS = Path(__file__).resolve().parents[1]


def load(name):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


archive = load('check-release-archive')
STAMP = '20261212.120000'
COMMIT = 'a' * 40


def write_archive(command):
    with tarfile.open(command[4], 'w') as archive:
        content = b'from commit'
        item = tarfile.TarInfo('app/src/main/assets/tracked.txt')
        item.size = len(content)
        archive.addfile(item, io.BytesIO(content))


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.enterContext(patch.dict(os.environ))
        self.enterContext(patch.object(release, 'rebuild_all', return_value=True))
        self.enterContext(patch.object(release, 'candidate_recipe',
                                      side_effect=lambda channel, tag, commit: f'{channel} {tag} {commit}'))
        recipes = self.root / 'recipes'
        recipes.mkdir()
        self.enterContext(patch.object(release, 'RECIPE_DIR', recipes))
        for suffix, code in [('', 26100000), ('.nightly', 1796859183)]:
            (recipes / f'rocks.pkb.plektra{suffix}.yml').write_text(
                f'    commit: {COMMIT}\nCurrentVersionCode: {code}\n')
        self.releases = release.versions('26.12', STAMP)
        self.jobs = dict(release.builds('26.12', STAMP, self.releases, self.root))

    def test_build_matrix_and_actual_properties_before_packaging(self):
        self.assertEqual(self.releases['stable'], ('26.12', '26120000', 'v26.12'))
        self.assertEqual(self.releases['nightly'][1], '1797076800')
        self.assertEqual(len(self.jobs), 8)
        # Intercept the commands in an isolated copy. No Gradle wrapper or SDK is installed here.
        scripts = self.root / 'scripts'
        scripts.mkdir()
        (self.root / '.release-source-commit').write_text(COMMIT + '\n')
        for helper in ('nightly-version.sh', 'release-tools.sh'):
            shutil.copy(SCRIPTS / helper, scripts)
        for name in ('build-tools/36.0.0/apksigner', 'cmdline-tools/latest/bin/apkanalyzer',
                     '.local/share/agent-tools/android/bundletool.jar'):
            path = self.root / name
            path.parent.mkdir(parents=True)
            path.touch(mode=0o700)
        for path, (helper, *args) in self.jobs.items():
            self.assertIn('--skip-unit-tests', args)
            copy = scripts / helper.name
            copy.write_text(helper.read_text().replace('"${PLEKTRA_RELEASE_GRADLE:-./gradlew}" ', "printf '%s\\n' "))
            # 1) Release pipeline invocation passes --skip-unit-tests (single packaging Gradle call).
            result = subprocess.run(['bash', copy, *args], env={**os.environ, 'HOME': str(self.root),
                                    'ANDROID_SDK_ROOT': str(self.root),
                                    'PLEKTRA_TYPING_TRAINING_UPLOAD_URL': 'https://invalid.invalid'}, capture_output=True, text=True)
            self.assertIn('not found' if path.suffix == '.aab' else 'did not create', result.stderr)
            flags = result.stdout.splitlines()
            self.assertEqual(1, flags.count('-PPLEKTRA_UNSIGNED_RELEASE_BUILD=true'))
            fdroid = str(path.parent.name == 'fdroid').lower()
            self.assertEqual(1, flags.count('-PPLEKTRA_FDROID_BUILD=' + fdroid))
            self.assertEqual(1, flags.count('-PPLEKTRA_VERSION_NAME=26.12'))
            nightly = path.parent.parent.name == 'nightly'
            for flag in ('-PPLEKTRA_GIT_COMMIT=' + COMMIT, '-PPLEKTRA_GIT_DIRTY=false',
                         '-PPLEKTRA_ABI_FILTERS=arm64-v8a', '-PPLEKTRA_BUNDLED_LM_DIR=',
                         '-Pplektra.typingTrainingUploadUrl=' + ('https://plektra.pkb.rocks'
                          if nightly and path.suffix == '.apk' else '')):
                self.assertEqual(1, flags.count(flag), (path, flag))
            code = 'NIGHTLY_VERSION_CODE=1797076800' if nightly else 'VERSION_CODE=26120000'
            self.assertEqual(1, flags.count('-PPLEKTRA_' + code))
            self.assertFalse(any(f.startswith(':app:test') for f in flags))
            self.assertNotIn('--tests', flags)
            task = 'Nightly' if nightly else 'Stable'
            if 'no-accessibility' in path.name:
                task += 'NoAccessibility'
            self.assertIn((':app:bundlePlay' if path.suffix == '.aab' else ':app:assemble') + task + 'Release', flags)

            # 2) Standalone default without --skip-unit-tests still runs unit tests safely.
            standalone_args = [arg for arg in args if arg != '--skip-unit-tests']
            standalone = subprocess.run(['bash', copy, *standalone_args], env={**os.environ, 'HOME': str(self.root),
                                        'ANDROID_SDK_ROOT': str(self.root),
                                        'PLEKTRA_TYPING_TRAINING_UPLOAD_URL': 'https://invalid.invalid'}, capture_output=True, text=True)
            self.assertIn('not found' if path.suffix == '.aab' else 'did not create', standalone.stderr)
            standalone_flags = standalone.stdout.splitlines()
            self.assertEqual(2, standalone_flags.count('-PPLEKTRA_UNSIGNED_RELEASE_BUILD=true'))
            self.assertTrue(any(f.startswith(':app:test') for f in standalone_flags))

    def test_wrong_month_and_invalid_timestamp(self):
        with self.assertRaises(ValueError):
            release.versions('26.12', '20261219')
        with self.assertRaises(ValueError):
            release.versions('26.11', STAMP)
        for base, stamp, reason in [('26.12', '20261209.233303', 'Withdrawn'),
                                    ('26.12', '20261209.233302', 'downgrade'),
                                    ('26.09', '20260901.000000', 'downgrade'),
                                    ('37.01', '20370101.000000', 'Android')]:
            with self.subTest(stamp=stamp), self.assertRaisesRegex(ValueError, reason):
                release.versions(base, stamp)

    def test_equal_code_requires_same_recipe_commit(self):
        for suffix, code in [('', 26120000), ('.nightly', 1797076800)]:
            recipe = release.RECIPE_DIR / f'rocks.pkb.plektra{suffix}.yml'
            previous = recipe.read_text()
            recipe.write_text(f'    commit: {COMMIT}\nCurrentVersionCode: {code}\n')
            with patch.object(release, 'revision', return_value=COMMIT):
                self.assertEqual(release.versions('26.12', STAMP), self.releases)
            with patch.object(release, 'revision', return_value='b' * 40):
                with self.assertRaisesRegex(ValueError, 'reuse'):
                    release.versions('26.12', STAMP)
            recipe.write_text(previous)

    def test_standalone_nightly_can_advance_within_an_already_tagged_month(self):
        (release.RECIPE_DIR / 'rocks.pkb.plektra.yml').write_text(
            f'    commit: {COMMIT}\nCurrentVersionCode: 26120000\n')
        with patch.object(release, 'revision', return_value='b' * 40):
            self.assertEqual(self.releases, release.versions('26.12', STAMP, nightly_only=True))
            with self.assertRaisesRegex(ValueError, 'reuse'):
                release.versions('26.12', STAMP)
            with self.assertRaisesRegex(ValueError, 'downgrade'):
                release.versions('26.12', '20261209.233302', nightly_only=True)

    def test_direct_helper_rejects_ignored_input_without_git_access(self):
        (self.root / '.git').mkdir()
        program = """
            source "$1"
            git() {
              case " $* " in
                *" status "*) return 0 ;;
                *" ls-files "*" --ignored "*" app/src "*) echo app/src/main/assets/extra.onnx ;;
                *) echo 'Unexpected call' >&2; return 2 ;;
              esac
            }
            release_source_commit "$2"
        """
        result = subprocess.run(['bash', '-c', program, 'test', SCRIPTS / 'release-tools.sh', self.root],
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('ignored source inputs', result.stderr)

    def test_build_uses_only_archived_inputs(self):
        assets = self.root / 'app/src/main/assets'
        assets.mkdir(parents=True)
        (assets / 'extra.onnx').write_bytes(b'ignored')
        def fake(command, **kwargs):
            self.assertEqual(command[:4], ['git', 'archive', '--format=tar', '-o'])
            self.assertEqual(command[-1], COMMIT)
            write_archive(command)
        with patch.object(release, 'ROOT', self.root), patch.object(subprocess, 'run', side_effect=fake):
            with release.build_tree(COMMIT) as tree:
                self.assertEqual((tree / '.release-source-commit').read_text().strip(), COMMIT)
                built = tree / 'app/src/main/assets'
                self.assertEqual((built / 'tracked.txt').read_bytes(), b'from commit')
                self.assertFalse((built / 'extra.onnx').exists())

    def test_signing_uses_private_copy_and_rejects_later_replacement(self):
        files = list(self.jobs)[:2]
        for path in files:
            path.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(path, 'w') as package:
                package.writestr('classes.dex', path.name)
        approved = release.approved_hashes(self.root, release.sums(files, self.root).encode())
        def fake(command, **kwargs):
            if 'verify-' in str(command[0]):
                return
            source, signed = command[1:3]
            self.assertNotEqual(source, files[0])
            self.assertEqual(source.stat().st_mode & 0o777, 0o400)
            self.assertEqual(source.parent.stat().st_mode & 0o777, 0o700)
            files[0].write_bytes(b'changed original')
            files[1].write_bytes(b'changed later input')
            shutil.copyfile(source, signed)
        with patch.object(subprocess, 'run', side_effect=fake) as calls:
            with self.assertRaisesRegex(ValueError, 'after approval.*no-accessibility'):
                release.sign_or_verify(files, self.releases, True, approved)
            self.assertEqual(calls.call_count, 2)

    def test_bundle_output_link_preserves_competing_file(self):
        signer = load('sign-play-bundle-piv')
        unsigned = self.root / 'unsigned.aab'
        output = self.root / 'output.aab'
        with zipfile.ZipFile(unsigned, 'w') as bundle:
            bundle.writestr('BundleConfig.pb', b'config')
            bundle.writestr('base/manifest/AndroidManifest.xml', b'manifest')
        def fake(command, **kwargs):
            if command[2] == 'sign':
                Path(command[4]).write_bytes(b'complete verified fixture')
            else:
                self.assertEqual(command[2], 'verify')
                self.assertFalse(output.exists())
                if collision:
                    output.write_bytes(b'competing file')
        identity = ({'package': 'test', 'certificate': 'fixture'}, None, None, None, None)
        with patch.object(signer, 'signing_identity', return_value=identity), \
                patch.object(sys, 'argv', ['test', '--channel', 'nightly', str(unsigned), str(output)]), \
                patch.object(subprocess, 'check_output', return_value='test'), \
                patch.object(subprocess, 'run', side_effect=fake):
            collision = True
            with self.assertRaises(FileExistsError):
                signer.main()
            self.assertEqual(output.read_bytes(), b'competing file')
            self.assertFalse(output.with_suffix('.aab.sha256').exists())
            collision = False
            output = self.root / 'second.aab'
            sys.argv[-1] = str(output)
            signer.main()
            self.assertEqual(output.read_bytes(), b'complete verified fixture')
            self.assertEqual(output.with_suffix('.aab.sha256').read_text(), release.sums([output], self.root))

    def test_interrupted_bundle_sidecar_recovery_requires_verified_payload(self):
        path = next(p for p in self.jobs if p.suffix == '.aab')
        path.parent.mkdir(parents=True)
        signed = path.with_name(path.name.replace('-unsigned.', '.'))
        checksum = signed.with_suffix('.aab.sha256')
        for bundle, data in [(path, b'approved'), (signed, b'changed')]:
            with zipfile.ZipFile(bundle, 'w') as archive:
                archive.writestr('base/dex/classes.dex', data)
        approved = release.approved_hashes(self.root, release.sums([path], self.root).encode())
        def resume():
            release.sign_or_verify([path], self.releases, True, approved)
        with patch.object(subprocess, 'run') as verifier:
            with self.assertRaisesRegex(ValueError, 'payload'):
                resume()
            self.assertFalse(checksum.exists())
            shutil.copyfile(path, signed)
            verifier.side_effect = subprocess.CalledProcessError(1, ['verify'])
            with self.assertRaises(subprocess.CalledProcessError):
                resume()
            self.assertFalse(checksum.exists())
            verifier.side_effect = None
            with self.assertRaisesRegex(ValueError, 'Resume'):
                release.sign_or_verify([path], self.releases, False, approved)
            self.assertFalse(checksum.exists())
            resume()
            self.assertEqual(checksum.read_text(), release.sums([signed], signed.parent))
            self.assertTrue(all('--verify' in c.args[0] for c in verifier.call_args_list))
            checksum.write_text('mismatch')
            with self.assertRaisesRegex(ValueError, 'checksum mismatch'):
                resume()
            self.assertEqual(checksum.read_text(), 'mismatch')

    def test_legacy_stable_tag_output(self):
        script = (SCRIPTS / 'build-release.sh').read_text()
        # Run only argument handling and the output block, with synthetic paths.
        program = script.split('ROOT_DIR=')[0] + 'APK_PATH=test SHA_PATH=test\n' + script[script.index("printf 'version_name="):]
        result = subprocess.check_output(['bash', '-c', program, 'test', '26.12', '26120000'], text=True)
        self.assertIn('tag_name=v26.12\n', result)

    def test_library_override_fails_closed(self):
        library = self.root / 'mock.so'
        for exists in (False, True):
            if exists:
                library.touch()
            result = subprocess.run(['bash', '-c', 'source "$1"; release_piv_library', 'test',
                                     SCRIPTS / 'release-tools.sh'], capture_output=True, text=True,
                                    env={**os.environ, 'PLEKTRA_YKCS11_LIBRARY': str(library)})
            self.assertEqual(result.returncode == 0, exists)
            if exists:
                self.assertEqual(result.stdout.strip(), str(library))

    def test_local_stages(self):
        root = self.root
        (root / 'gradle').mkdir()
        (root / 'gradle/release.properties').write_text(load('fdroid-recipe').release_properties(self.releases))
        qa_seen = []
        def fake(command, **kwargs):
            if command[0] == 'git':
                self.assertEqual(command[1], 'archive')
                if '-o' in command:
                    return write_archive(command)
                kwargs['stdout'].write(b'source')
                return
            if len(command) > 1 and str(command[1]).endswith('ci-lm-bundles.py'):
                qa_seen.append('ci-lm-bundles')
                return subprocess.CompletedProcess(command, 0, stdout=str(root / 'bundles') + '\n', stderr='')
            if str(command[0]).endswith('release-gradle.py'):
                self.assertIn(':app:lintStableDebug', command)
                qa_seen.append(('lint', ()))
                return
            if len(command) > 1 and str(command[1]).endswith(('ci-variants.py', 'ci-tests.py', 'check-lint.py')):
                self.assertEqual('true', kwargs['env']['PLEKTRA_REQUIRE_AGE_CLI'])
                qa_seen.append((Path(command[1]).name, tuple(command[2:])))
                if '--require-v3-models' in command:
                    self.assertEqual(kwargs['env']['PLEKTRA_LM_BUNDLES_DIR'], str(root / 'bundles'))
                return
            if 'build-' in str(command[0]):
                self.assertIn('--skip-unit-tests', command)
                output = next(p for p in command if isinstance(p, Path) and p.suffix in ('.apk', '.aab'))
                output.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(output, 'w') as package:
                    package.writestr(zipfile.ZipInfo('assets/plektra-sbom.cdx.json'), b'{}')
                return
            if 'fdroid' in str(command):
                self.assertIn('github', str(command))
                self.assertIn('-fdroid.apk', str(command))
            if '--verify' in command or 'verify-' in str(command[0]):
                self.assertIs(kwargs['stdout'], sys.stderr)
            if '--verify' not in command and 'verify-' not in str(command[0]):
                src, dst = [Path(p) for p in command if Path(p).suffix in ('.apk', '.aab')]
                if '--pin-fd' in command:
                    self.assertNotIn('123456', str(command))
                    self.assertEqual(os.read(kwargs['pass_fds'][0], 32), b'123456\n')
                shutil.copy(src, dst)

        def run(stage):
            with patch.object(sys, 'argv', ['release.py', stage, '26.12', '--timestamp', STAMP]):
                release.main()

        with patch.object(release, 'ROOT', root), patch.object(release, 'revision', return_value='abc'), \
             patch.object(release, 'versions', return_value=self.releases), \
             patch.object(subprocess, 'run', side_effect=fake) as calls, \
             patch('sys.stdin.isatty', return_value=True), patch('sys.stdout', new=io.StringIO()) as out, \
             patch.object(out, 'isatty', return_value=True), patch('builtins.input', return_value='n') as approve:
            run('check')
            calls.assert_not_called()
            run('package')
            self.assertFalse(qa_seen)
            for channel, (_, _, tag) in self.releases.items():
                manifest, = (root / 'release' / self.releases['nightly'][0] / channel / 'fdroid').glob('*.yml')
                self.assertEqual(manifest.read_text(), f'{channel} {tag} abc')
            calls.reset_mock()
            with self.assertRaises(ValueError):
                run('sign')
            calls.assert_not_called()
            approve.return_value = 'y'
            with patch.object(release.getpass, 'getpass', return_value='123456') as prompt, \
                    patch.object(release.resource, 'setrlimit'):
                run('sign')
                prompt.assert_called_once()
                self.assertEqual(16, calls.call_count)
                calls.reset_mock()
                run('sign')
                prompt.assert_called_once()
                self.assertEqual(8, calls.call_count)
            directory = root / 'release' / self.releases['nightly'][0]
            self.assertNotIn(str(root), (directory / 'release.json').read_text())
            def blocked():
                with self.assertRaisesRegex(ValueError, 'proof'):
                    run('drafts')
                with self.assertRaisesRegex(ValueError, 'proof'):
                    release.verified_play_bundles('26.12', STAMP)
            blocked()
            run('qa')
            blocked()
            self.assertEqual('ci-lm-bundles', qa_seen[0])
            self.assertEqual(['ci-variants.py'] * 2 + ['ci-tests.py'] * 4 + ['lint', 'check-lint.py'],
                             [entry[0] for entry in qa_seen[1:]])
            self.assertIn('--require-v3-models', qa_seen[3][1])
            self.assertIn('NightlyRelease', qa_seen[4][1])
            for index, variant in enumerate(('PlayStableRelease', 'PlayNightlyRelease'), 5):
                self.assertIn(variant, qa_seen[index][1])
                self.assertEqual(qa_seen[index][1].count('--class'), 3)
                for name in release.CHANNEL_SMOKE_CLASSES:
                    self.assertIn(name, qa_seen[index][1])
            run('reproduce')
            checks = directory / '.verified'
            self.assertEqual(len(list(checks.glob('*.reproduced'))), 8)
            for path in (checks / 'qa', checks / 'signing', checks / 'signed-batch', *checks.glob('*.reproduced')):
                saved = path.read_bytes()
                path.write_bytes(b'wrong release')
                blocked()
                path.write_bytes(saved)
            calls.reset_mock()
            run('prepare')
            run('check')
            calls.assert_not_called()
            out.seek(0)
            out.truncate()
            bundles = release.verified_play_bundles('26.12', STAMP)
            self.assertEqual(out.getvalue(), '')
            for channel, bundle in bundles.items():
                self.assertEqual(self.releases[channel][:2], (bundle['version'], str(bundle['code'])))
                self.assertEqual('abc', bundle['commit'])
                self.assertEqual(release.sums([bundle['path']], root).split()[0], bundle['sha256'])
            calls.reset_mock()
            out.truncate(0)
            out.seek(0)
            run('drafts')
            self.assertEqual(8, calls.call_count)
            self.assertEqual(set(json.loads(out.getvalue())), {'stable', 'nightly'})
            for channel, listing in json.loads(out.getvalue()).items():
                version = self.releases[channel][0]
                self.assertIn(str(root / 'release' / self.releases['nightly'][0] / channel / 'github'
                                  / f'Plektra-{version}-fdroid.apk'), listing['github'])
                self.assertEqual(8, len(listing['github']))
            self.assertNotIn('unsigned', out.getvalue())
            self.assertLess(out.getvalue().index('-full.apk'), out.getvalue().index('-no-accessibility.apk'))
            calls.reset_mock()
            out.seek(0)
            out.truncate()
            stable, nightly = root / 'stable.md', root / 'nightly.md'
            stable.write_text('Stable notes')
            nightly.write_text('Nightly notes')
            with patch.object(sys, 'argv', ['release.py', 'drafts', '26.12', '--timestamp', STAMP,
                                            '--stable-notes', str(stable), '--nightly-notes', str(nightly)]):
                release.main()
            preview = json.loads(out.getvalue())
            self.assertEqual(preview['plans']['nightly']['release']['body'], 'Nightly notes')
            self.assertRegex(preview['approval'], '^[0-9a-f]{64}$')
            calls.reset_mock()
            next(root.rglob('*-unsigned.apk')).write_bytes(b'changed')
            with self.assertRaisesRegex(ValueError, 'checksums'):
                run('sign')
            calls.assert_not_called()

    def test_independent_rebuild_does_not_accept_cached_or_different_outputs(self):
        path, command = next(iter(self.jobs.items()))
        path.parent.mkdir(parents=True)
        path.write_bytes(b'original')
        approved = {path: hashlib.sha256(path.read_bytes()).hexdigest()}
        def rebuild(cmd, **kwargs):
            self.assertTrue(kwargs['env']['GRADLE_OPTS'].endswith('-Dorg.gradle.caching=false'))
            output = next(p for p in cmd if isinstance(p, Path) and p.suffix == '.apk')
            self.assertNotEqual(path, output)
            output.write_bytes(payload)
        with patch.object(release, 'build_tree', return_value=contextlib.nullcontext(self.root)), \
                patch.object(release, 'revision', return_value=COMMIT), \
                patch.object(subprocess, 'run', side_effect=rebuild):
            payload = b'original'
            release.reproduce(COMMIT, {path: command}, approved)
            payload = b'changed'
            with self.assertRaisesRegex(ValueError, 'Rebuild mismatch'):
                release.reproduce(COMMIT, {path: command}, approved)
            self.assertEqual(path.read_bytes(), b'original')

    def test_stamp_is_one_source_for_gradle_and_both_tag_scans(self):
        path = self.root / 'gradle/release.properties'
        path.parent.mkdir()
        with patch.object(release, 'ROOT', self.root), patch.object(subprocess, 'check_output', return_value=b''):
            with self.assertRaisesRegex(ValueError, 'stamp'):
                release.version_stamp(self.releases)
            release.version_stamp(self.releases, write=True)
            release.version_stamp(self.releases)
            self.assertEqual(release.stamped_version(), ('26.12', STAMP))
            self.assertEqual(path.read_text().splitlines(), [
                'PLEKTRA_VERSION_NAME=26.12', 'PLEKTRA_VERSION_CODE=26120000',
                'PLEKTRA_NIGHTLY_VERSION_SUFFIX=-nightly.12.120000Z', 'PLEKTRA_NIGHTLY_VERSION_CODE=1797076800'])
            path.write_text('local edit')
            with patch.object(subprocess, 'check_output', return_value=b'M'):
                with self.assertRaisesRegex(ValueError, 'Uncommitted'):
                    release.version_stamp(self.releases, write=True)
            self.assertEqual('local edit', path.read_text())

    def test_late_failure_resumes_only_matching_verified_jobs(self):
        directory = self.root / 'pair'
        jobs = dict(release.builds('26.12', STAMP, self.releases, directory))
        completed = []
        qa_runs = []
        def fake(command, **kwargs):
            self.assertTrue((directory / 'release.json').is_file())
            if command[0] == 'git':
                if '-o' in command:
                    return write_archive(command)
                kwargs['stdout'].write(b'source')
                return
            if len(command) > 1 and str(command[1]).endswith('ci-lm-bundles.py'):
                qa_runs.append('bundles')
                return subprocess.CompletedProcess(command, 0, stdout=str(self.root / 'bundles') + '\n', stderr='')
            if len(command) > 1 and str(command[1]).endswith(('ci-variants.py', 'ci-tests.py')):
                qa_runs.append(Path(command[1]).name)
                return
            output = next(p for p in command if isinstance(p, Path) and p.suffix in ('.apk', '.aab'))
            if len(completed) == 7 and not interrupted:
                output.write_bytes(b'partial')
                interrupted.append(output.name)
                raise subprocess.CalledProcessError(1, command)
            completed.append(output.name)
            with zipfile.ZipFile(output, 'w') as package:
                package.writestr('assets/plektra-sbom.cdx.json', b'{}')

        interrupted = []
        with patch.object(release, 'revision', return_value='abc') as revision, \
                patch.object(subprocess, 'run', side_effect=fake):
            with self.assertRaises(subprocess.CalledProcessError):
                release.prepared(directory, self.releases, jobs, True)
            self.assertEqual([], qa_runs)
            self.assertEqual(7, len(completed))
            self.assertFalse(list(jobs)[-1].exists())
            revision.return_value = 'def'
            with self.assertRaisesRegex(ValueError, 'configuration'):
                release.prepared(directory, self.releases, jobs, True)
            revision.return_value = 'abc'
            with self.assertRaisesRegex(ValueError, 'configuration'):
                release.prepared(directory, self.releases, {p: [a for a in cmd if a != '--skip-unit-tests']
                                                             for p, cmd in jobs.items()}, True)
            release.prepared(directory, self.releases, jobs, True)
            # Package recovery is independent of QA.
            self.assertEqual([], qa_runs)
            self.assertEqual(completed, [path.name for path in jobs])
            next(iter(jobs)).write_bytes(b'corrupt')
            with self.assertRaisesRegex(ValueError, 'checksums'):
                release.prepared(directory, self.releases, jobs, True)

    def test_reject_unverified_or_redirected_build_results(self):
        path = self.root / 'output.apk'
        path.write_bytes(b'unknown')
        with self.assertRaisesRegex(ValueError, 'Missing verification'):
            release.materialize(path, 'plan', lambda p: self.fail('unexpected rebuild'))
        link = self.root / 'redirected.apk'
        link.symlink_to(path)
        with self.assertRaisesRegex(ValueError, 'symlink'):
            release.materialize(link, 'plan', lambda p: self.fail('unexpected rebuild'))
        with self.assertRaisesRegex(ValueError, 'empty'):
            release.materialize(self.root / 'broken.apk', 'plan', lambda p: p.touch())

    def test_generated_upload_contract(self):
        for flavor in ('stable', 'nightly', 'nightlyNoAccessibility', 'playNightly', 'playStable'):
            url = 'https://plektra.pkb.rocks' if flavor.startswith('nightly') else ''
            config = f"""
            public static final String GIT_COMMIT = "{COMMIT}";
            public static final String GIT_DIRTY = "false";
            public static final String FLAVOR = "{flavor}";
            public static final String VERSION_NAME = "26.12";
            public static final int VERSION_CODE = 26120000;
            public static final boolean IS_FDROID_BUILD = false;
            public static final String TYPING_TRAINING_UPLOAD_URL = "{url}";
            """
            archive.check_config(config, flavor, '26.12', '26120000', False, COMMIT)
            with self.assertRaisesRegex(ValueError, 'GIT_COMMIT'):
                archive.check_config(config, flavor, '26.12', '26120000', False, 'b' * 40)
            with self.assertRaisesRegex(ValueError, 'GIT_DIRTY'):
                archive.check_config(config.replace('"false"', '"true"'), flavor, '26.12', '26120000', False, COMMIT)
            with self.assertRaisesRegex(ValueError, 'UPLOAD_URL'):
                archive.check_config(config.replace(f'"{url}"', '"override"'), flavor, '26.12', '26120000', False, COMMIT)

    def test_no_legacy_publication(self):
        for name, args in [('nightly', ['26.12']), ('release', ['26.12', '26120000'])]:
            script = SCRIPTS / f'build-{name}.sh'
            self.assertNotIn('gh release', script.read_text())
            result = subprocess.run(['bash', script, *args, '--publish'], text=True, capture_output=True)
            self.assertEqual(result.returncode, 2)
            self.assertIn('release.py drafts', result.stderr)
        for workflow in ('debug', 'release'):
            source = (SCRIPTS.parent / '.github/workflows' / (workflow + '.yml')).read_text()
            self.assertIn('contents: read', source)
            self.assertIn('actions/upload-artifact@', source)
            self.assertIn('-release-unsigned.sh', source)
            for forbidden in ('contents: write', 'action-gh-release', 'gh release', 'secrets.', 'publish_github',
                              'create_github_release'):
                self.assertNotIn(forbidden, source)

    def test_fdroid_signature_requires_the_original_zip_layout(self):
        for channel in self.releases:
            script = (SCRIPTS / f'sign-plektra-{channel}-apk-piv.sh').read_text()
            self.assertIn('--alignment-preserved true', script)
        source = self.root / 'input-fdroid-unsigned.apk'
        output = self.root / 'reference.apk'
        for path, extra in [(source, b''), (output, bytes.fromhex('35d9040004000000'))]:
            with zipfile.ZipFile(path, 'w') as package:
                info = zipfile.ZipInfo('assets/dexopt/baseline.prof')
                info.extra = extra
                package.writestr(info, b'profile')
        with self.assertRaisesRegex(ValueError, 'ZIP layout'):
            release.verify_payload(source, output)
        shutil.copyfile(source, output)
        release.verify_payload(source, output)

    def test_payload_allows_only_bundle_signature_additions(self):
        source = self.root / 'input.aab'
        output = self.root / 'output.aab'
        with zipfile.ZipFile(source, 'w') as bundle:
            bundle.writestr('base/dex/classes.dex', b'test')
        shutil.copy(source, output)
        with zipfile.ZipFile(output, 'a') as bundle:
            bundle.writestr('META-INF/PLEKTRA.SF', b'fixture')
        release.verify_payload(source, output)
        with zipfile.ZipFile(output, 'a') as bundle:
            bundle.writestr('base/dex/classes2.dex', b'changed')
        with self.assertRaisesRegex(ValueError, 'payload'):
            release.verify_payload(source, output)

    def test_archive_checks(self):
        path = self.root / 'test.zip'
        component = {'version': '26.12', 'properties': [{'name': 'android:versionCode', 'value': '26120000'}]}
        sbom = json.dumps({'bomFormat': 'CycloneDX', 'metadata': {'component': component}, 'components': []})
        with zipfile.ZipFile(path, 'w') as z:
            for prefix in ('', 'base/'):
                z.writestr(prefix + 'assets/plektra-sbom.cdx.json', sbom)
            z.writestr('lib/arm64-v8a/test.so', b'x')
            z.writestr('base/lib/arm64-v8a/test.so', b'x')
            z.writestr('BUNDLE-METADATA/com.android.tools/r8.json', '{"version":"8.11.18"}')
        archive.check(path, '26.12', '26120000', False)
        with self.assertRaisesRegex(ValueError, 'SBOM'):
            archive.check(path, '26.12', '1', False)
        archive.check(path, '26.12', '26120000', True)
        xml = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="test"
            android:versionCode="26120000" android:versionName="26.12"><application>
            <service android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"/></application></manifest>"""
        with patch('sys.stdin', io.StringIO(xml)):
            archive.check(path, '26.12', '26120000', False, 'test')
        for metric in ('buildTimeNs', 'numberOfThreads'):
            unstable = self.root / f'{metric}.aab'
            with zipfile.ZipFile(path) as src, zipfile.ZipFile(unstable, 'w') as dst:
                for name in src.namelist():
                    data = json.dumps({'compilation': {metric: 42}}) if name.endswith('/r8.json') else src.read(name)
                    dst.writestr(name, data)
            with patch('sys.stdin', io.StringIO(xml)), self.assertRaisesRegex(ValueError, 'R8 compilation'):
                archive.check(unstable, '26.12', '26120000', False, 'test')
        with patch('sys.stdin', io.StringIO(xml.replace('BIND_ACCESSIBILITY_SERVICE', 'OTHER'))):
            with self.assertRaisesRegex(ValueError, 'Full'):
                archive.check(path, '26.12', '26120000', False, 'test')
        with zipfile.ZipFile(path, 'a') as z:
            z.writestr('lib/x86_64/test.so', b'x')
        with self.assertRaisesRegex(ValueError, 'arm64'):
            archive.check(path, '26.12', '26120000', False)
        with zipfile.ZipFile(path, 'a') as z:
            z.writestr('assets/extra.onnx', b'x')
        with self.assertRaisesRegex(ValueError, 'language model'):
            archive.check(path, '26.12', '26120000', True)
        with zipfile.ZipFile(path, 'a') as z:
            z.writestr('META-INF/test.SF', b'x')
        with self.assertRaisesRegex(ValueError, 'signature'):
            archive.check(path, '26.12', '26120000', False)
