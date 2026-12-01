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
workflows = module('ci_workflows', SCRIPTS / 'ci-workflows.py')


class PathSelectionTest(unittest.TestCase):
    def test_only_clear_documentation_skips_android(self):
        self.assertEqual((False, False), paths.selection(['README.md', 'docs/setup.md']))
        for changed in ([], ['new/unknown.file'], ['app/src/main/README.md'], ['CMakeLists.txt'],
                        ['README.md', 'app/src/main/Example.kt']):
            with self.subTest(changed=changed):
                self.assertTrue(paths.selection(changed)[0])

    def test_release_sources_rules_dependencies_and_toolchain_build_minified_release(self):
        for changed in ('app/src/release/DebugShowcaseExport.kt', 'app/proguard-rules.pro',
                        'gradle/libs.versions.toml', 'app/build.gradle.kts', 'gradle.properties',
                        'gradle/wrapper/gradle-wrapper.properties', '.github/workflows/ci.yml'):
            with self.subTest(changed=changed):
                self.assertEqual((True, True), paths.selection([changed]))
        self.assertEqual((True, False), paths.selection(['app/src/main/Example.kt']))


class DuplicateReportTest(unittest.TestCase):
    def test_duplicate_suite_names_fail_even_with_different_file_names(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in ('first', 'second'):
                (directory / f'TEST-{name}.xml').write_text('<testsuite name="example.SampleTest" tests="1"/>')
            with self.assertRaisesRegex(ValueError, 'duplicate='):
                catalog.verify_results(directory, ['example.SampleTest'])


class WorkflowTopicTest(unittest.TestCase):
    def test_missing_extra_and_duplicate_steps_fail(self):
        topics = {'unit': {'editing': ['example.SampleTest']}}
        editing = '        run: python3 scripts/ci-tests.py run --topic editing\n'
        unsorted = '        run: python3 scripts/ci-tests.py run --topic unsorted\n'
        valid = editing + unsorted
        catalog.validate_workflow(topics, valid)
        for workflow in ('', editing, unsorted + editing, valid + valid,
                         valid + valid.replace('editing', 'speech')):
            with self.subTest(workflow=workflow), self.assertRaises(ValueError):
                catalog.validate_workflow(topics, workflow)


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
