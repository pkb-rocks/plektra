import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


catalog = module('ci_tests', SCRIPTS / 'ci-tests.py')
lint = module('check_lint', SCRIPTS / 'check-lint.py')
onnx = module('ci_onnx_jni', SCRIPTS / 'ci-onnx-jni.py')


class OnnxJniGuardTest(unittest.TestCase):
    def test_requires_defined_jni_overloads_after_minification(self):
        constructors = [
            'M d 1\t1\t51\tai.onnxruntime.OnnxTensor <init>(long,long,ai.onnxruntime.TensorInfo)',
            'M d 1\t1\t127\tai.onnxruntime.TensorInfo <init>(long[],java.lang.String[],int)',
            'M d 1\t1\t48\tai.onnxruntime.OrtException <init>(int,java.lang.String)',
        ]
        onnx.check_constructors(constructors)
        for missing in constructors:
            stripped = [
                'C d 10\t10\t2022\tai.onnxruntime.OnnxTensor',
                'M d 1\t1\t55\tai.onnxruntime.OnnxTensor <init>(long,long,ai.onnxruntime.TensorInfo,java.nio.Buffer,boolean)',
                missing.replace('M d ', 'M r '),
            ] + [line for line in constructors if line != missing]
            with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, 'Missing ONNX'):
                onnx.check_constructors(stripped)


class CatalogGuardTest(unittest.TestCase):
    def test_duplicate_stale_and_reserved_assignments_fail(self):
        found = {'unit': {'example.SampleTest': 'test'}, 'instrumented': {}}
        for topics in ({'editing': []},
                       {'unsorted': ['example.SampleTest']},
                       {'editing': ['example.SampleTest'], 'ui': ['example.SampleTest']},
                       {'editing': ['example.SampleTest', 'example.RemovedTest']}):
            with self.subTest(topics=topics), self.assertRaises(ValueError):
                catalog.validate({'unit': topics, 'instrumented': {}}, found)

    def test_new_classes_run_once_in_unsorted_until_maintainer_assigns_them(self):
        found = {'unit': {'example.SampleTest': 'test', 'example.NewTest': 'testDebug'},
                 'instrumented': {'example.DeviceTest': 'androidTest'}}
        curated = {'unit': {'editing': ['example.SampleTest']}, 'instrumented': {}}
        catalog.validate(curated, found)
        self.assertEqual(['example.NewTest'], catalog.resolved_topics(curated, found)['unsorted'])
        self.assertEqual(['example.DeviceTest'],
                         catalog.resolved_topics(curated, found, 'instrumented')['unsorted'])
        curated['unit']['editing'].append('example.NewTest')
        catalog.validate(curated, found)
        self.assertEqual([], catalog.resolved_topics(curated, found)['unsorted'])

    def test_unsorted_cli_selects_only_new_tests_and_propagates_failures(self):
        found = {'unit': {'example.SampleTest': 'test', 'example.NewTest': 'testDebug'},
                 'instrumented': {}}
        curated = {'unit': {'editing': ['example.SampleTest']}, 'instrumented': {}}
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(catalog, 'ROOT', Path(tmp)), \
                patch.object(catalog, 'discover', return_value=found), \
                patch.object(catalog.json, 'loads', return_value=curated), \
                patch.object(catalog.subprocess, 'run') as run, \
                patch('sys.argv', ['ci-tests.py', 'run', '--topic', 'unsorted']):
            def execute(command, **kwargs):
                self.assertEqual(['example.NewTest'],
                                 [command[i + 1] for i, arg in enumerate(command) if arg == '--tests'])
                directory = Path(tmp) / 'app/build/test-results/testStableDebugUnitTest'
                directory.mkdir(parents=True)
                (directory / 'TEST-new.xml').write_text(
                    '<testsuite name="example.NewTest" tests="1" failures="1"/>')
                return type('Result', (), {'returncode': 1})()
            run.side_effect = execute
            self.assertEqual(1, catalog.main())
            run.assert_called_once()
            # No Gradle invocation when the remainder is empty, including release filtering.
            curated['unit']['editing'].append('example.NewTest')
            run.reset_mock()
            self.assertEqual(0, catalog.main())
            run.assert_not_called()
            curated['unit']['editing'].pop()
            with patch('sys.argv', ['ci-tests.py', 'run', '--topic', 'unsorted',
                                    '--variant', 'StableRelease']):
                self.assertEqual(0, catalog.main())
                run.assert_not_called()

    def test_inherited_test_without_annotations_is_discovered(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'app/src/test/java/InheritedTest.kt'
            path.parent.mkdir(parents=True)
            path.write_text('package example\nclass InheritedTest : BaseChecks()\n')
            self.assertEqual({'example.InheritedTest': 'test'}, catalog.discover(Path(tmp))['unit'])

    def test_empty_partial_unexpected_and_failed_reports_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for xml in (None,
                        '<testsuite name="example.OtherTest" tests="1"/>',
                        '<testsuite name="example.SampleTest" tests="0"/>',
                        '<testsuite name="example.SampleTest" tests="1" skipped="1"/>',
                        '<testsuite name="example.SampleTest" tests="1" failures="1"/>'):
                report = directory / 'TEST-example.SampleTest.xml'
                if xml:
                    report.write_text(xml)
                with self.subTest(xml=xml), self.assertRaises(ValueError):
                    catalog.verify_results(directory, ['example.SampleTest'])
            report.write_text('<testsuite name="example.SampleTest" tests="2" skipped="1"/>')
            self.assertIn('2 tests, 1 skipped', catalog.verify_results(directory, ['example.SampleTest']))

    def test_required_age_interop_cannot_hide_behind_passing_tests(self):
        cls, method = catalog.AGE_TEST
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', PLEKTRA_REQUIRE_AGE_CLI='true'):
            path = Path(tmp) / 'TEST-age.xml'
            path.write_text(f'<testsuite name="{cls}" tests="2" skipped="1"><testcase name="other"/>'
                            f'<testcase name="{method}"><skipped/></testcase></testsuite>')
            with self.assertRaisesRegex(ValueError, 'age CLI'):
                catalog.verify_results(path.parent, [cls])
            path.write_text(path.read_text().replace('<skipped/>', '').replace('skipped="1"', 'skipped="0"'))
            catalog.verify_results(path.parent, [cls])

    def test_require_v3_models_rejects_missing_or_skipped_model_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            expected = sorted({cls for cls, _ in catalog.V3_MODEL_TESTS})
            by_class = {}
            for cls, method in catalog.V3_MODEL_TESTS:
                by_class.setdefault(cls, []).append(method)
            for cls, methods in by_class.items():
                cases = ''.join(f'<testcase classname="{cls}" name="{m}"/>' for m in methods)
                (directory / f'TEST-{cls}.xml').write_text(
                    f'<testsuite name="{cls}" tests="{len(methods)}">{cases}</testsuite>')
            summary = catalog.verify_results(directory, expected, require_v3_models=True)
            self.assertIn('9 v3 model tests verified', summary)

            # Skipping any single v3 model test must fail closed.
            first_cls, first_method = catalog.V3_MODEL_TESTS[0]
            xml_path = directory / f'TEST-{first_cls}.xml'
            xml_path.write_text(
                f'<testsuite name="{first_cls}" tests="2" skipped="1">'
                f'<testcase classname="{first_cls}" name="otherTest"/>'
                f'<testcase classname="{first_cls}" name="{first_method}"><skipped/></testcase>'
                f'</testsuite>')
            with self.assertRaisesRegex(ValueError, first_method):
                catalog.verify_results(directory, expected, require_v3_models=True)

            # Requesting --require-v3-models without the v3 classes in selection must fail.
            other_dir = directory / 'other'
            other_dir.mkdir()
            (other_dir / 'TEST-example.OtherTest.xml').write_text('<testsuite name="example.OtherTest" tests="1"/>')
            with self.assertRaisesRegex(ValueError, 'not in selection'):
                catalog.verify_results(other_dir, ['example.OtherTest'], require_v3_models=True)

    def test_multi_topic_and_targeted_class_cli_invoke_gradle_once(self):
        found = {
            'unit': {
                'example.SpeechTest': 'test',
                'example.EditTest': 'test',
                'example.DebugOnlyTest': 'testDebug',
            },
            'instrumented': {},
        }
        curated = {
            'unit': {
                'speech': ['example.SpeechTest'],
                'editing': ['example.EditTest', 'example.DebugOnlyTest'],
            },
            'instrumented': {},
        }
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(catalog, 'ROOT', Path(tmp)), \
                patch.object(catalog, 'discover', return_value=found), \
                patch.object(catalog.json, 'loads', return_value=curated), \
                patch.object(catalog.subprocess, 'run') as run:
            def execute(command, **kwargs):
                selected = [command[i + 1] for i, arg in enumerate(command) if arg == '--tests']
                task = command[1].split(':')[-1]
                directory = Path(tmp) / 'app/build/test-results' / task
                directory.mkdir(parents=True)
                for cls in selected:
                    (directory / f'TEST-{cls}.xml').write_text(f'<testsuite name="{cls}" tests="1"/>')
                return type('Result', (), {'returncode': 0})()
            run.side_effect = execute
            with patch('sys.argv', ['ci-tests.py', 'run', '--topics', 'speech,editing,unsorted']):
                self.assertEqual(0, catalog.main())
            run.assert_called_once()
            cmd = run.call_args.args[0]
            self.assertEqual(
                ['example.SpeechTest', 'example.EditTest', 'example.DebugOnlyTest'],
                [cmd[i + 1] for i, arg in enumerate(cmd) if arg == '--tests'])

            run.reset_mock()
            with patch('sys.argv', ['ci-tests.py', 'run', '--variant', 'NightlyRelease',
                                    '--class', 'example.SpeechTest', '--class', 'example.DebugOnlyTest']):
                self.assertEqual(0, catalog.main())
            run.assert_called_once()
            cmd = run.call_args.args[0]
            self.assertEqual(':app:testNightlyReleaseUnitTest', cmd[1])
            self.assertEqual(['example.SpeechTest'],
                             [cmd[i + 1] for i, arg in enumerate(cmd) if arg == '--tests'])


class LintGuardTest(unittest.TestCase):
    def test_lint_paths_are_portable_and_source_changes_are_new_findings(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / 'lint.xml'
            def finding(path, source):
                report.write_text(f'<issues><issue id="Rule" severity="Error" message="Problem" errorLine1="{source}"><location file="{path}"/></issue></issues>')
                return lint.findings(report)
            before = finding('/Users/dev/project/app/src/main/Example.kt', 'oldCall()')
            self.assertEqual(before, finding('/home/runner/project/app/src/main/Example.kt', 'oldCall()'))
            self.assertEqual(1, sum((finding('/home/runner/project/app/src/main/Example.kt', 'newCall()') - before).values()))

    def test_line_moves_keep_identity_but_additional_errors_are_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / 'lint.xml'
            def findings(line, extra=''):
                report.write_text('<issues><issue id="MissingPermission" severity="Error" message="Permission required">'
                                  f'<location file="src/main/Example.kt" line="{line}"/></issue>{extra}</issues>')
                return lint.findings(report)
            before = findings(10)
            self.assertEqual(before, findings(20))
            duplicate = '<issue id="MissingPermission" severity="Error" message="Permission required"><location file="src/main/Example.kt" line="30"/></issue>'
            self.assertEqual(1, sum((findings(20, duplicate) - before).values()))
            changed = '<issue id="NewIssue" severity="Fatal" message="New failure"><location file="src/main/New.kt"/></issue>'
            self.assertEqual(1, sum((findings(20, changed) - before).values()))


paths = module('ci_paths', SCRIPTS / 'ci-paths.py')
variants = module('ci_variants', SCRIPTS / 'ci-variants.py')
lm_bundles = module('ci_lm_bundles', SCRIPTS / 'ci-lm-bundles.py')
workflows = module('ci_workflows', SCRIPTS / 'ci-workflows.py')


class PathSelectionTest(unittest.TestCase):
    def test_only_clear_documentation_skips_android(self):
        self.assertEqual((False, False), paths.selection(['README.md', 'docs/setup.md']))
        doc_plan = paths.plan(['README.md', 'docs/setup.md'], event='pull_request')
        self.assertFalse(doc_plan['android'])
        self.assertEqual([], doc_plan['shards'])
        for changed in ([], ['new/unknown.file'], ['app/src/main/README.md'], ['CMakeLists.txt'],
                        ['README.md', 'app/src/main/Example.kt']):
            with self.subTest(changed=changed):
                self.assertTrue(paths.selection(changed)[0])

    def test_release_sources_rules_dependencies_and_toolchain_build_minified_release(self):
        for changed in ('app/src/release/DebugShowcaseExport.kt', 'app/proguard-rules.pro',
                        'gradle/libs.versions.toml', 'app/build.gradle.kts', 'gradle.properties',
                        'gradle/wrapper/gradle-wrapper.properties', '.github/workflows/ci.yml',
                        'app/src/main/java/rocks/pkb/plektra/core/suggestions/OnnxLmReranker.kt'):
            with self.subTest(changed=changed):
                self.assertEqual((True, True), paths.selection([changed]))
        self.assertEqual((True, False), paths.selection(['app/src/main/Example.kt']))

    def test_focused_pr_selects_complete_affected_topics_without_full_suite(self):
        speech = paths.plan(['app/src/main/java/rocks/pkb/plektra/inputmethod/speech/SpeechApiClient.kt'],
                            event='pull_request')
        self.assertTrue(speech['android'])
        self.assertFalse(speech['full'])
        self.assertFalse(speech['v3_models'])
        self.assertEqual(['speech', 'unsorted'], speech['topics'])
        self.assertEqual(1, len(speech['shards']))
        self.assertEqual('speech,unsorted', speech['shards'][0]['topics'])

        backup = paths.plan(['app/src/main/java/rocks/pkb/plektra/backup/ZipHelper.kt'], event='pull_request')
        self.assertFalse(backup['full'])
        self.assertEqual(['data-backup', 'unsorted'], backup['topics'])
        self.assertTrue(backup['shards'][0]['needs_age'])

    def test_model_changes_require_v3_models_on_suggestions_shard(self):
        for changed in (
            ['app/src/main/assets/common/model_catalog.json'],
            ['app/src/main/java/rocks/pkb/plektra/inputmethod/suggestions/SuggestionButtonHandler.kt'],
            ['app/src/main/java/rocks/pkb/plektra/core/suggestions/ByteLevelBpeTokenizer.kt'],
            ['app/src/test/java/rocks/pkb/plektra/core/suggestions/StatelessWordScorerTest.kt'],
        ):
            with self.subTest(changed=changed):
                p = paths.plan(changed, event='pull_request')
                self.assertTrue(p['android'])
                self.assertTrue(p['v3_models'])
                self.assertIn('suggestions', p['topics'])
                v3_shards = [s for s in p['shards'] if s['v3_models']]
                self.assertEqual(1, len(v3_shards))
                self.assertIn('suggestions', v3_shards[0]['topics'].split(','))

    def test_shared_risks_unknown_paths_main_and_manual_dispatch_run_full_with_v3(self):
        for event, changed in (
            ('pull_request', ['app/src/main/java/rocks/pkb/plektra/backup/BackupManager.kt']),
            ('pull_request', ['app/src/main/java/rocks/pkb/plektra/backup/BackupContract.kt']),
            ('workflow_dispatch', ['README.md']),
            ('pull_request', ['app/src/main/java/rocks/pkb/plektra/SettingsManager.kt']),
            ('pull_request', ['app/src/main/java/rocks/pkb/plektra/inputmethod/PhysicalKeyboardInputMethodService.kt']),
            ('pull_request', ['app/src/main/res/values/strings.xml']),
            ('pull_request', ['new/unknown.file']),
            ('push', ['app/src/main/java/rocks/pkb/plektra/inputmethod/speech/SpeechApiClient.kt']),
            ('workflow_dispatch', ['app/src/main/java/rocks/pkb/plektra/inputmethod/speech/SpeechApiClient.kt']),
        ):
            with self.subTest(event=event, changed=changed):
                p = paths.plan(changed, event=event)
                self.assertTrue(p['full'])
                self.assertTrue(p['v3_models'])
                self.assertEqual(3, len(p['shards']))
                self.assertEqual(1, sum(1 for s in p['shards'] if s['v3_models']))


class LmBundlesGuardTest(unittest.TestCase):
    def _write_catalog(self, directory, payload=b'zip-bytes'):
        import hashlib, json
        digest = hashlib.sha256(payload).hexdigest()
        cat_path = directory / 'model_catalog.json'
        cat_path.write_text(json.dumps({
            'schemaVersion': 1,
            'releaseTag': 'v3',
            'items': [{
                'id': 'de_en',
                'filename': 'plektra_lm_de_en.zip',
                'url': 'https://example.invalid/v3/plektra_lm_de_en.zip',
                'bytes': len(payload),
                'sha256': digest,
            }],
        }), encoding='utf-8')
        return cat_path, digest

    def test_env_dir_verifies_offline_and_fails_closed_on_tampering(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = b'verified-model-bundle'
            cat_path, digest = self._write_catalog(root, payload)
            bundles = root / 'local-bundles'
            bundles.mkdir()
            (bundles / 'plektra_lm_de_en.zip').write_bytes(payload)
            (bundles / 'plektra_lm_de_en.zip.sha256').write_text(f'{digest}  plektra_lm_de_en.zip\n')
            resolved = lm_bundles.ensure_bundles(
                cat_path, env={'PLEKTRA_LM_BUNDLES_DIR': str(bundles)},
                opener=lambda *a, **kw: self.fail('must not access network'))
            self.assertEqual(bundles.resolve(), resolved)

            (bundles / 'plektra_lm_de_en.zip').write_bytes(b'X' * len(payload))
            with self.assertRaisesRegex(ValueError, 'Missing or invalid v3 model bundle'):
                lm_bundles.ensure_bundles(cat_path, env={'PLEKTRA_LM_BUNDLES_DIR': str(bundles)})

    def test_cache_download_verifies_sha256_and_reuses_cache(self):
        import io
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = b'downloaded-model-zip'
            cat_path, digest = self._write_catalog(root, payload)
            cache = root / 'cache'
            calls = []

            class FakeResponse(io.BytesIO):
                def __enter__(self): return self
                def __exit__(self, *args): self.close()

            def fake_open(req, timeout=120):
                calls.append(req.full_url)
                return FakeResponse(data_to_serve)

            data_to_serve = b'corrupt'
            with self.assertRaisesRegex(ValueError, 'Size mismatch'):
                lm_bundles.ensure_bundles(cat_path, cache_dir=cache, env={}, opener=fake_open)
            self.assertFalse((cache / 'plektra_lm_de_en.zip').exists())

            data_to_serve = b'X' * len(payload)
            with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                lm_bundles.ensure_bundles(cat_path, cache_dir=cache, env={}, opener=fake_open)
            self.assertFalse((cache / 'plektra_lm_de_en.zip').exists())

            calls.clear()
            data_to_serve = payload
            resolved = lm_bundles.ensure_bundles(cat_path, cache_dir=cache, env={}, opener=fake_open)
            self.assertEqual(cache.resolve(), resolved)
            self.assertEqual(1, len(calls))
            self.assertIn(digest, (cache / 'plektra_lm_de_en.zip.sha256').read_text())

            # Second call hits cache without network.
            resolved2 = lm_bundles.ensure_bundles(
                cat_path, cache_dir=cache, env={},
                opener=lambda *a, **kw: self.fail('expected cache hit'))
            self.assertEqual(cache.resolve(), resolved2)


class DuplicateReportTest(unittest.TestCase):
    def test_duplicate_suite_names_fail_even_with_different_file_names(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in ('first', 'second'):
                (directory / f'TEST-{name}.xml').write_text('<testsuite name="example.SampleTest" tests="1"/>')
            with self.assertRaisesRegex(ValueError, 'duplicate='):
                catalog.verify_results(directory, ['example.SampleTest'])


class WorkflowTopicTest(unittest.TestCase):
    def test_real_workflow_and_shard_coverage_validate(self):
        import json
        real_catalog = json.loads((SCRIPTS.parent / 'ci/test-topics.json').read_text())
        real_workflow = (SCRIPTS.parent / '.github/workflows/ci.yml').read_text()
        catalog.validate_workflow(real_catalog, real_workflow)
        for snippet in ('scripts/ci-paths.py', 'scripts/ci-lm-bundles.py', '--require-v3-models'):
            with self.subTest(removed=snippet), self.assertRaises(ValueError):
                catalog.validate_workflow(real_catalog, real_workflow.replace(snippet, ''))


class VariantContractTest(unittest.TestCase):
    def fixture(self):
        import xml.etree.ElementTree as ET
        config = {
            'APPLICATION_ID': 'rocks.pkb.plektra', 'BUILD_TYPE': 'release', 'FLAVOR': 'stable',
            'RELEASE_CHANNEL': 'stable', 'DISTRIBUTION_CHANNEL': 'direct',
            'IS_FDROID_BUILD': False, 'ENABLE_GITHUB_UPDATE_CHECKS': True,
            'ENABLE_ACCESSIBILITY_SERVICE': True, 'APK_VARIANT': 'full',
            'GITHUB_REPOSITORY': 'pkb-rocks/plektra', 'VERSION_NAME': '26.11', 'VERSION_CODE': 26110000,
        }
        manifest = ET.fromstring('''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="rocks.pkb.plektra" android:versionName="26.11" android:versionCode="26110000">
            <application android:label="Plektra" android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher_round">
            <service android:name="rocks.pkb.plektra.inputmethod.PhysicalKeyboardInputMethodService"
                android:permission="android.permission.BIND_INPUT_METHOD" android:label="Plektra"/>
            <service android:name="rocks.pkb.plektra.inputmethod.ClicksLauncherButtonAccessibilityService"/>
            </application></manifest>''')
        for name, icon in [('OrangeLauncherAlias', 'ic_launcher'), ('OpenOrangeLauncherAlias', 'ic_launcher_open'),
                           ('BlueLauncherAlias', 'ic_launcher_nightly'), ('OpenBlueLauncherAlias', 'ic_launcher_nightly_open')]:
            ET.SubElement(manifest.find('application'), 'activity-alias', {
                variants.ANDROID + 'name': 'rocks.pkb.plektra.' + name,
                variants.ANDROID + 'enabled': str(name == 'OrangeLauncherAlias').lower(),
                variants.ANDROID + 'icon': '@mipmap/' + icon,
                variants.ANDROID + 'roundIcon': '@mipmap/' + icon + '_round',
                variants.ANDROID + 'targetActivity': 'rocks.pkb.plektra.MainActivity'})
        return config, manifest

    def test_configuration_manifest_and_overlay_regressions_fail(self):
        config, manifest = self.fixture()
        variants.check_contract(config, manifest, 'stable', 'release')
        for field, value in [('ENABLE_GITHUB_UPDATE_CHECKS', False), ('APPLICATION_ID', 'wrong'),
                             ('ENABLE_ACCESSIBILITY_SERVICE', False), ('IS_FDROID_BUILD', True)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                variants.check_contract(dict(config, **{field: value}), manifest, 'stable', 'release')
        for mutation in ('package', 'version', 'accessibility', 'alias'):
            config, manifest = self.fixture()
            if mutation == 'package':
                manifest.set('package', 'wrong')
            elif mutation == 'version':
                manifest.set(variants.ANDROID + 'versionCode', '1')
            elif mutation == 'accessibility':
                manifest.find('application').remove(manifest.findall('application/service')[1])
            else:
                manifest.find('application/activity-alias').set(variants.ANDROID + 'enabled', 'false')
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                variants.check_contract(config, manifest, 'stable', 'release')


class WorkflowSecurityGuardTest(unittest.TestCase):
    SHA = '3d3c42e5aac5ba805825da76410c181273ba90b1'

    def valid_workflow(self):
        return f'''name: Sample
permissions:
  contents: read
jobs:
  build:
    runs-on: ubuntu-latest
    # uses: actions/checkout@v4
    steps:
      - uses: actions/checkout@{self.SHA} # v7.0.1
      - uses: ./.github/actions/local-helper
      - name: Safe env handling
        env:
          TITLE: ${{{{ github.event.pull_request.title }}}}
          VERSION_NAME: ${{{{ inputs.version_name }}}}
        run: |
          echo "$TITLE"
          echo "version=$VERSION_NAME"
          cat <<'YAML'
          uses: actions/checkout@v4
          YAML
  publish:
    runs-on: ubuntu-latest
    permissions:
      contents: write
    steps:
      - run: echo "release ok"
'''

    def test_repository_workflows_satisfy_security_guards(self):
        checked = workflows.validate_workflows()
        self.assertGreaterEqual(len(checked), 4)

    def test_valid_workflow_with_safe_env_comments_and_local_action_passes(self):
        workflows.validate_workflow_text(self.valid_workflow(), source='valid.yml')
        flow_perm = self.valid_workflow().replace('permissions:\n  contents: read', 'permissions: { contents: read }', 1)
        workflows.validate_workflow_text(flow_perm, source='flow.yml')

    def test_missing_broad_or_writable_top_permissions_fail(self):
        base = self.valid_workflow()
        cases = [
            ('missing_top', base.replace('permissions:\n  contents: read\n', '', 1)),
            ('top_write_all', base.replace('permissions:\n  contents: read', 'permissions: write-all', 1)),
            ('top_contents_write', base.replace('  contents: read', '  contents: write', 1)),
            ('empty_perm', base.replace('  contents: read\n', '', 1)),
            ('job_write_all', base.replace('    permissions:\n      contents: write', '    permissions: write-all', 1)),
        ]
        for label, text in cases:
            with self.subTest(case=label), self.assertRaises(ValueError):
                workflows.validate_workflow_text(text, source=f'{label}.yml')

    def test_unpinned_external_and_reusable_uses_fail(self):
        cases = [
            f'      - uses: actions/checkout@v4',
            f'      - uses: actions/checkout@main',
            f'      - uses: actions/checkout@{self.SHA[:7]}',
            f'      - uses: "actions/checkout@v4" # pinned tag is invalid',
            f'      - uses: docker://alpine:3.20',
            f'    uses: org/repo/.github/workflows/reuse.yml@v1',
        ]
        base = self.valid_workflow()
        for line in cases:
            text = base.replace(f'      - uses: actions/checkout@{self.SHA} # v7.0.1', line, 1)
            with self.subTest(uses=line.strip()), self.assertRaises(ValueError):
                workflows.validate_workflow_text(text, source='unpinned.yml')

    def test_template_injection_in_run_steps_fail(self):
        base = self.valid_workflow()
        cases = [
            '      - run: echo "${{ inputs.version_name }}"',
            '      - run: echo ${{ github.event.pull_request.title }}',
            '      - name: Inline ref\n        run: echo "${{ github.head_ref }}"',
            '      - name: Wrapped\n        run: |\n          echo "${{ format(\'{0}\', inputs.version_name) }}"',
            '      - name: Plain scalar\n        run:\n          echo "${{ github.event.comment.body }}"',
            '      - run:\n        echo "${{ inputs.version_name }}"',
            '      - name: Unindented continuation\n        run: echo hello\n          ${{ inputs.version_name }}',
            '      - name: Multiline double quoted\n        run: "echo hello\n          ${{ inputs.version_name }}"',
            "      - name: Multiline single quoted\n        run: 'echo hello\n          ${{ inputs.version_name }}'",
        ]
        for snippet in cases:
            text = base.replace('      - run: echo "release ok"', snippet, 1)
            with self.subTest(snippet=snippet), self.assertRaises(ValueError):
                workflows.validate_workflow_text(text, source='injection.yml')

    def test_multiline_quoted_run_without_expressions_passes(self):
        base = self.valid_workflow()
        safe = (
            '      - name: Multiline safe quoted\n'
            '        env:\n'
            '          VERSION_NAME: ${{ inputs.version_name }}\n'
            '        run: "echo hello\n'
            '          $VERSION_NAME"'
        )
        workflows.validate_workflow_text(
            base.replace('      - run: echo "release ok"', safe, 1),
            source='safe-multiline.yml',
        )

    def test_flow_syntax_and_yaml_aliases_fail_closed(self):
        base = self.valid_workflow()
        cases = [
            ('flow_step', base.replace('      - run: echo "release ok"', '      - { run: "echo ${{ inputs.version_name }}" }', 1)),
            ('flow_steps_key', base.replace('    steps:\n      - run: echo "release ok"', '    steps: [{ uses: actions/checkout@v4 }]', 1)),
            ('flow_jobs_key', 'name: Flow\npermissions: { contents: read }\njobs: { build: { runs-on: ubuntu-latest } }\n'),
            ('job_flow_mapping', 'name: FlowJob\npermissions:\n  contents: read\njobs:\n  build: { runs-on: x, permissions: write-all, steps: [ {uses: actions/checkout@v4}, {run: "echo ${{ github.head_ref }}"} ] }\n'),
            ('steps_flow_next_line', base.replace('    steps:\n      - run: echo "release ok"', '    steps:\n      [ { run: "echo ${{ github.head_ref }}" } ]', 1)),
            ('dash_alone_then_flow', base.replace('      - run: echo "release ok"', '      -\n        { run: "echo ${{ github.head_ref }}" }', 1)),
            ('perm_alias', base.replace('    permissions:\n      contents: write', '    permissions: *shared_perms', 1)),
            ('perm_anchor_key', base.replace('    permissions:\n      contents: write', '    &p permissions: write-all', 1)),
            ('perm_block_scalar', base.replace('    permissions:\n      contents: write', '    permissions: >-\n      write-all', 1)),
            ('uses_anchor', base.replace(f'      - uses: actions/checkout@{self.SHA} # v7.0.1', '      - uses: &chk actions/checkout@v4', 1)),
            ('uses_tag_key', base.replace(f'      - uses: actions/checkout@{self.SHA} # v7.0.1', '      - !!str uses: actions/checkout@v4', 1)),
            ('uses_block_scalar', base.replace(f'      - uses: actions/checkout@{self.SHA} # v7.0.1', '      - uses: >-\n          actions/checkout@v4', 1)),
            ('job_uses_block_scalar', 'name: Reuse\npermissions:\n  contents: read\njobs:\n  call:\n    uses: >-\n      org/repo/.github/workflows/ci.yml@v4\n'),
            ('run_alias', base.replace('      - run: echo "release ok"', '      - run: *shared_cmd', 1)),
            ('run_anchor_key', base.replace('      - run: echo "release ok"', '      - &k run: echo ${{ github.head_ref }}', 1)),
            ('run_tag_key', base.replace('      - run: echo "release ok"', '      - !!str run: echo ${{ github.head_ref }}', 1)),
            ('tagged_block_run', base.replace('      - run: echo "release ok"', '      - run: !!str |\n          echo a: ${{ github.head_ref }}', 1)),
            ('step_alias_list_item', base.replace('      - run: echo "release ok"', '      - *s', 1)),
            ('plain_cont_dash', base.replace('      - run: echo "release ok"', '      - run: echo hi\n          - ${{ github.head_ref }}', 1)),
            ('dq_hex_escape', base.replace('      - run: echo "release ok"', r'      - run: "echo \x24{{ github.head_ref }}"', 1)),
            ('dq_unicode_escape', base.replace('      - run: echo "release ok"', r'      - run: "echo \u0024{{ github.head_ref }}"', 1)),
            ('dq_escaped_eol_break', base.replace('      - run: echo "release ok"', '      - run: "echo $\\\n          {{ github.head_ref }}"', 1)),
            ('dash_empty_block_other_key', base.replace('      - run: echo "release ok"', '      - name: |\n        run: echo ${{ github.head_ref }}', 1)),
            ('explicit_question_key', base.replace('      - run: echo "release ok"', '      - ? run\n        : echo ${{ github.head_ref }}', 1)),
            ('escaped_dq_run_key', base.replace('      - run: echo "release ok"', r'      - "r\x75n": echo ${{ github.head_ref }}', 1)),
            ('escaped_dq_uses_key', base.replace(f'      - uses: actions/checkout@{self.SHA} # v7.0.1', r'      - "\x75ses": actions/checkout@v4', 1)),
            ('escaped_dq_perm_key', base.replace('    permissions:\n      contents: write', '    "p\\x65rmissions": write-all', 1)),
        ]
        for label, text in cases:
            with self.subTest(case=label), self.assertRaises(ValueError):
                workflows.validate_workflow_text(text, source=f'{label}.yml')

    def test_explicit_dash_indent_and_literal_backslash_do_not_false_positive(self):
        base = self.valid_workflow()
        workflow = base.replace(
            '      - run: echo "release ok"',
            (
                '      - run: |2\n'
                '          echo "indented block"\n'
                '        env:\n'
                '          X: ${{ inputs.version_name }}\n'
                '      - run: "echo \\\\\\\\x24"'
            ),
            1,
        )
        workflows.validate_workflow_text(workflow, source='explicit-indent.yml')


if __name__ == '__main__':
    unittest.main()
