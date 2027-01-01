#!/usr/bin/env python3
"""Run the test catalog and retain one report directory per selection."""
import argparse
from collections import Counter
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
UNSORTED = 'unsorted'
CATALOG = ROOT / 'ci/test-topics.json'
SOURCES = {'unit': ('test', 'testDebug'), 'instrumented': ('androidTest',)}
VARIANTS = ('StableDebug', 'StableRelease', 'NightlyDebug', 'NightlyRelease',
            'PlayStableDebug', 'PlayNightlyDebug',
            'StableNoAccessibilityDebug', 'NightlyNoAccessibilityDebug')

# Slow real-dictionary tests are opt-in. Run them directly with
# -Pplektra.eval.realDictionary=true.
REAL_DICTIONARY_TESTS = {
    'rocks.pkb.plektra.core.suggestions.eval.AutoCorrectLiteRealDictionaryTest',
    'rocks.pkb.plektra.core.suggestions.eval.AutocorrectEvalRealDictionaryTest',
}
AGE_TEST = ('rocks.pkb.plektra.training.AgeEncryptorTest',
            'referenceAgeCliDecryptsEmptySingleAndMultiChunkPayloads')
V3_MODEL_TESTS = (
    ('rocks.pkb.plektra.core.suggestions.OnnxBundleContractTest',
     'installAllBundlesAndExerciseRealPredictionsCorrectionsAndEviction'),
    ('rocks.pkb.plektra.core.suggestions.MultiLanguageOnnxLmRerankerTest',
     'endToEndRealItalianZipBundleInstallAndOnnxInference'),
    ('rocks.pkb.plektra.core.suggestions.MultiLanguageOnnxLmRerankerTest',
     'endToEndRealRussianCyrillicZipBundleInstallAndOnnxInference'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'realMultiTokenRankingMatchesSerialIncludingConfidenceVetoSingleAndTail'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'completedSingleCandidateUsesRemainingBudgetButLateBatchIsDiscarded'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'onlyThreeConsecutiveSlowFullBatchesPauseForExactlyFiveSeconds'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'nextWordChecksClosureImmediatelyBeforeStatelessRun'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'nextWordDiscardsResultsWhenClosedDuringInference'),
    ('rocks.pkb.plektra.core.suggestions.StatelessWordScorerTest',
     'closeDoesNotWaitForWorkersOrPublishTheirResults'),
)


def _load_ci_paths():
    path = Path(__file__).resolve().parent / 'ci-paths.py'
    spec = importlib.util.spec_from_file_location('ci_paths_runtime', path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def discover(root=ROOT):
    found = {kind: {} for kind in SOURCES}
    for kind, source_sets in SOURCES.items():
        for source_set in source_sets:
            base = root / 'app/src' / source_set
            if not base.is_dir():
                continue
            for path in base.rglob('*'):
                if path.suffix not in ('.kt', '.java'):
                    continue
                text = path.read_text()
                package = re.search(r'^package\s+([\w.]+)', text, re.M)
                # Include inherited tests too, even when the subclass has no @Test method.
                classes = re.findall(r'^\s*(?:public\s+|internal\s+|open\s+|final\s+)*class\s+(\w*Test)\b', text, re.M)
                if re.search(r'@Test\b', text) and not classes:
                    raise ValueError(f'Unrecognized test class declaration: {path}')
                for name in classes:
                    if not package:
                        raise ValueError(f'Missing package: {path}')
                    full_name = f'{package[1]}.{name}'
                    if full_name in found[kind]:
                        raise ValueError(f'Duplicate test class: {full_name}')
                    found[kind][full_name] = source_set
    return found


def validate(catalog, found):
    for kind in SOURCES:
        assignments = [name for names in catalog[kind].values() for name in names]
        duplicate = sorted(name for name, count in Counter(assignments).items() if count != 1)
        stale = sorted(set(assignments) - set(found[kind]))
        if duplicate or stale:
            raise ValueError(f'{kind}: duplicate={duplicate}, missing classes={stale}')
        if UNSORTED in catalog[kind]:
            raise ValueError(f'{kind}: {UNSORTED} is automatic and must not be assigned')
        if any(not names for names in catalog[kind].values()):
            raise ValueError(f'{kind}: empty topic')


def resolved_topics(catalog, found, kind='unit'):
    topics = dict(catalog[kind])
    assigned = {name for names in topics.values() for name in names}
    topics[UNSORTED] = sorted(set(found[kind]) - assigned)
    return topics


def validate_workflow(catalog, workflow):
    # Validate full-mode shard partition covers every curated topic plus unsorted exactly once.
    ci_paths = _load_ci_paths()
    full_plan = ci_paths.plan([], event='push', catalog=catalog)
    shard_topics = [
        t for shard in full_plan['shards'] for t in shard['topics'].split(',') if t
    ]
    expected_topics = [*catalog['unit'], UNSORTED]
    if Counter(shard_topics) != Counter(expected_topics):
        raise ValueError(
            f'Full-mode shards differ from catalog: shards={shard_topics}, expected={sorted(expected_topics)}')
    if 'suggestions' in catalog['unit']:
        v3_shards = [s for s in full_plan['shards'] if s['v3_models']]
        if not v3_shards or not any('suggestions' in s['topics'].split(',') for s in v3_shards):
            raise ValueError('Full-mode shards must enable v3_models on the suggestions shard')

    required_snippets = (
        'scripts/ci-paths.py',
        'scripts/ci-lm-bundles.py',
        'scripts/ci-tests.py run',
        '--topics',
        '--require-v3-models',
    )
    missing = [snippet for snippet in required_snippets if snippet not in workflow]
    if missing:
        raise ValueError(f'CI workflow is missing required test runner wiring: {missing}')


def verify_results(directory, expected, require_v3_models=False):
    suites = [ET.parse(path).getroot() for path in directory.glob('TEST-*.xml')]
    actual = {suite.get('name') for suite in suites}
    duplicate = sorted(name for name, count in Counter(s.get('name') for s in suites).items() if count != 1)
    missing = set(expected) - actual
    unexpected = actual - set(expected)
    empty = [suite.get('name') for suite in suites if int(suite.get('tests', 0)) <= int(suite.get('skipped', 0))]
    failures = sum(int(s.get('failures', 0)) + int(s.get('errors', 0)) for s in suites)
    skipped = sum(int(s.get('skipped', 0)) for s in suites)
    tests = sum(int(s.get('tests', 0)) for s in suites)
    if missing or unexpected or duplicate or empty or failures or not tests:
        raise ValueError(f'Invalid results: missing={sorted(missing)}, unexpected={sorted(unexpected)}, '
                         f'duplicate={duplicate}, empty={empty}, failures={failures}')

    if require_v3_models:
        missing_classes = sorted({cls for cls, _ in V3_MODEL_TESTS} - set(expected))
        if missing_classes:
            raise ValueError(f'Required v3 model test classes not in selection: {missing_classes}')
    passed = {
        (case.get('classname') or suite.get('name'), case.get('name'))
        for suite in suites for case in suite.findall('testcase')
        if all(case.find(tag) is None for tag in ('skipped', 'failure', 'error'))
    }
    if require_v3_models and (missing_v3 := set(V3_MODEL_TESTS) - passed):
        raise ValueError(f'Required v3 model tests missing or skipped: {sorted(missing_v3)}')
    if os.getenv('PLEKTRA_REQUIRE_AGE_CLI') == 'true' and AGE_TEST[0] in expected and AGE_TEST not in passed:
        raise ValueError('Required age CLI test missing or skipped')

    v3_note = f', {len(V3_MODEL_TESTS)} v3 model tests verified' if require_v3_models else ''
    return f'{len(actual)} classes, {tests} tests, {skipped} skipped{v3_note}'


def parse_topic_args(topic_list, topics_csv):
    selected = []
    for item in topic_list or []:
        if item and item not in selected:
            selected.append(item)
    if topics_csv:
        for item in topics_csv.split(','):
            item = item.strip()
            if item and item not in selected:
                selected.append(item)
    return selected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('check', 'topics', 'run'))
    parser.add_argument('--topic', action='append', default=[])
    parser.add_argument('--topics', help='Comma-separated list of topics to run in one Gradle invocation.')
    parser.add_argument('--class', dest='classes', action='append', default=[],
                        help='Specific unit test class FQCN to run (repeatable).')
    parser.add_argument('--variant', choices=VARIANTS, default='StableDebug')
    parser.add_argument('--fdroid', action='store_true')
    parser.add_argument('--require-v3-models', action='store_true',
                        help='Require PLEKTRA_LM_BUNDLES_DIR and verify all 9 model tests across the bundled catalog.')
    parser.add_argument('--report-name', help='Override report subdirectory name under app/build/ci-reports.')
    parser.add_argument('--gradle-arg', action='append', default=[])
    args = parser.parse_args()
    catalog = json.loads(CATALOG.read_text())
    found = discover()
    validate(catalog, found)
    topics = resolved_topics(catalog, found)
    if args.command == 'check':
        validate_workflow(catalog, (ROOT / '.github/workflows/ci.yml').read_text())
        for kind in SOURCES:
            unassigned = resolved_topics(catalog, found, kind)[UNSORTED]
            print(f'{kind}: {len(unassigned)} unassigned test classes (Aufräumbedarf).')
            for name in unassigned:
                print(f'  {name}')
        print('Every unit test class runs in one topic, including the automatic unsorted topic.')
        return 0
    if args.command == 'topics':
        print(json.dumps([*sorted(catalog['unit']), UNSORTED]))
        return 0

    selected_topics = parse_topic_args(args.topic, args.topics)
    if args.classes and selected_topics:
        parser.error('Use either --topic/--topics or --class, not both')
    for name in selected_topics:
        if name not in topics:
            parser.error(f'Unknown topic: {name}')
    for cls in args.classes:
        if cls not in found['unit']:
            parser.error(f'Unknown unit test class: {cls}')

    if args.classes:
        names = list(dict.fromkeys(args.classes))
        label = args.report_name or 'smoke'
        filtered = True
    elif selected_topics:
        names = []
        for topic_name in selected_topics:
            if topic_name == UNSORTED and topics[UNSORTED]:
                print(f'Running {len(topics[UNSORTED])} unassigned test classes.', flush=True)
            for cls in topics[topic_name]:
                if cls not in names:
                    names.append(cls)
        label = args.report_name or '+'.join(selected_topics)
        filtered = True
    else:
        names = list(found['unit'])
        label = args.report_name or 'all'
        filtered = False

    expected = [name for name in names if args.variant.endswith('Debug') or found['unit'][name] != 'testDebug']
    excluded_optional = set()
    if '-Pplektra.eval.realDictionary=true' not in args.gradle_arg:
        excluded_optional = set(expected) & REAL_DICTIONARY_TESTS
        expected = [name for name in expected if name not in excluded_optional]
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_+.-]*', label):
        parser.error('Invalid report name')
    if filtered and not expected and not args.require_v3_models:
        print(f'{args.variant}/{label}: no test classes; skipped.')
        return 0

    if args.require_v3_models:
        required_classes = {cls for cls, _ in V3_MODEL_TESTS}
        missing_v3_classes = sorted(required_classes - set(expected))
        if missing_v3_classes:
            raise ValueError(f'Required v3 model test classes not in selection: {missing_v3_classes}')
        bundles_dir = os.environ.get('PLEKTRA_LM_BUNDLES_DIR', '').strip()
        if not bundles_dir or not Path(bundles_dir).is_dir():
            raise ValueError(
                'PLEKTRA_LM_BUNDLES_DIR must point to a verified bundle directory when --require-v3-models is set')

    task = f'test{args.variant}UnitTest'
    result_dir = ROOT / 'app/build/test-results' / task
    # A failed compilation must not pass on XML left by an earlier run.
    if result_dir.exists():
        shutil.rmtree(result_dir)
    command = [str(ROOT / 'gradlew'), f':app:{task}', '--console=plain', '--max-workers=2']
    if filtered or excluded_optional:
        for name in expected:
            command.extend(('--tests', name))
    if args.fdroid:
        command.append('-PPLEKTRA_FDROID_BUILD=true')
    command.extend(args.gradle_arg)
    result = subprocess.run(command, cwd=ROOT)
    selection = f'{args.variant}{"-fdroid" if args.fdroid else ""}/{label}'
    archive = ROOT / 'app/build/ci-reports' / selection
    if archive.exists():
        shutil.rmtree(archive)
    archive.mkdir(parents=True)
    for name, source in [('xml', result_dir), ('html', ROOT / 'app/build/reports/tests' / task)]:
        if source.exists() and result_dir.exists():
            shutil.copytree(source, archive / name)
    try:
        summary = verify_results(result_dir, expected, require_v3_models=args.require_v3_models)
    except ValueError as error:
        print(error, file=sys.stderr)
        return result.returncode or 1
    print(f'{selection}: {summary}')
    return result.returncode


if __name__ == '__main__':
    try:
        sys.exit(main())
    except ValueError as error:
        sys.exit(str(error))
