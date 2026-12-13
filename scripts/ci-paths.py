#!/usr/bin/env python3
"""Conservatively select Android topics, parallel shards, v3 model checks and release checks."""
import argparse
import json
from pathlib import Path, PurePosixPath
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent
CATALOG = ROOT / 'ci/test-topics.json'
UNSORTED = 'unsorted'
FULL_EVENTS = ('push', 'workflow_dispatch')

# Runtime-balanced parallel shards matching ci/test-topics.json curated topics.
SHARD_LAYOUT = (
    ('ime', ('ime-integration',)),
    ('ui-suggestions', ('ui-settings', 'suggestions')),
    ('core', ('keys-modifiers', 'app-distribution', 'speech', 'editing',
              'devices-layouts', 'data-backup')),
)

JAVA_ROOT = 'app/src/main/java/rocks/pkb/plektra/'
ASSETS_ROOT = 'app/src/main/assets/'

PACKAGE_TOPICS = (
    (JAVA_ROOT + 'inputmethod/speech/', ('speech',)),
    (JAVA_ROOT + 'core/suggestions/', ('suggestions', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/suggestions/', ('suggestions', 'ui-settings', 'ime-integration')),
    (JAVA_ROOT + 'dictionaries/', ('suggestions', 'data-backup')),
    (JAVA_ROOT + 'backup/', ('data-backup',)),
    (JAVA_ROOT + 'clipboard/', ('data-backup', 'ui-settings')),
    (JAVA_ROOT + 'share/', ('data-backup', 'ui-settings')),
    (JAVA_ROOT + 'training/', ('data-backup', 'editing', 'app-distribution', 'ime-integration')),
    (JAVA_ROOT + 'backlight/', ('devices-layouts',)),
    (JAVA_ROOT + 'commands/', ('devices-layouts',)),
    (JAVA_ROOT + 'data/layout/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'data/mappings/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'data/variation/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'layout/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/trackpad/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/subtype/', ('devices-layouts', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/aospkeyboard/', ('devices-layouts', 'ui-settings', 'editing', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/expansion/', ('editing', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/telex/', ('editing', 'ime-integration')),
    (JAVA_ROOT + 'ui/', ('ui-settings', 'ime-integration')),
    (JAVA_ROOT + 'settings/', ('ui-settings', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/ui/', ('ui-settings', 'ime-integration')),
    (JAVA_ROOT + 'inputmethod/statusbar/', ('ui-settings', 'ime-integration')),
    (JAVA_ROOT + 'data/emoji/', ('ui-settings',)),
    (JAVA_ROOT + 'data/search/', ('ui-settings',)),
    (JAVA_ROOT + 'data/symbols/', ('ui-settings',)),
    (JAVA_ROOT + 'update/', ('app-distribution',)),
)

ASSET_TOPICS = (
    (ASSETS_ROOT + 'common/model_catalog.json', ('suggestions', 'data-backup')),
    (ASSETS_ROOT + 'common/dictionaries/', ('suggestions', 'ime-integration')),
    (ASSETS_ROOT + 'common/dictionaries_serialized/', ('suggestions', 'ime-integration')),
    (ASSETS_ROOT + 'common/autocorrect/', ('suggestions', 'ime-integration')),
    (ASSETS_ROOT + 'typing-training/', ('data-backup', 'editing')),
    (ASSETS_ROOT + 'devices/', ('devices-layouts',)),
    (ASSETS_ROOT + 'common/layouts/', ('devices-layouts',)),
    (ASSETS_ROOT + 'common/variations/', ('devices-layouts',)),
    (ASSETS_ROOT + 'common/ctrl/', ('devices-layouts',)),
    (ASSETS_ROOT + 'common/emoji/', ('ui-settings',)),
    (ASSETS_ROOT + 'common/emoji_search/', ('ui-settings',)),
    (ASSETS_ROOT + 'common/kaomoji/', ('ui-settings',)),
    (ASSETS_ROOT + 'common/symbols/', ('ui-settings',)),
    (ASSETS_ROOT + 'common/symbol_search/', ('ui-settings',)),
    (ASSETS_ROOT + 'common/sym/', ('ui-settings',)),
    (ASSETS_ROOT + 'fonts/', ('ui-settings',)),
)

ONNX_JNI_PATHS = frozenset({
    JAVA_ROOT + 'core/suggestions/OnnxLmReranker.kt',
    JAVA_ROOT + 'core/suggestions/MultiLanguageOnnxLmReranker.kt',
    JAVA_ROOT + 'core/suggestions/ImeOnnxLmReranker.kt',
    JAVA_ROOT + 'core/suggestions/StatelessWordScorer.kt',
})

V3_MODEL_TEST_NAMES = frozenset({
    'OnnxBundleContractTest',
    'MultiLanguageOnnxLmRerankerTest',
    'StatelessWordScorerTest',
    'Phase2OnnxAndMultiWordTest',
    'ModelRepositoryManagerTest',
    'LanguagePackTest',
    'LanguagePackProfileTest',
})


def is_docs(path: str) -> bool:
    p = PurePosixPath(path)
    return p.suffix.lower() in ('.md', '.rst') and (
        len(p.parts) == 1 or p.parts[0] == 'docs')


def is_release_path(path: str) -> bool:
    p = PurePosixPath(path)
    return (path.startswith(('app/src/release/', 'buildSrc/', 'build-logic/', 'gradle/'))
            or p.name in ('build.gradle.kts', 'build.gradle', 'settings.gradle.kts',
                          'settings.gradle', 'gradle.properties', 'gradlew', 'gradlew.bat')
            or 'proguard' in p.name.lower() or p.suffix == '.pro'
            or path.startswith(('.github/workflows/', '.github/actions/', 'scripts/ci-'))
            or path in ONNX_JNI_PATHS)


def is_model_path(path: str) -> bool:
    if path == ASSETS_ROOT + 'common/model_catalog.json':
        return True
    if path.startswith((JAVA_ROOT + 'core/suggestions/', JAVA_ROOT + 'inputmethod/suggestions/')):
        return True
    if path in (
        JAVA_ROOT + 'dictionaries/ModelRepositoryManager.kt',
        JAVA_ROOT + 'dictionaries/LanguagePackList.kt',
        JAVA_ROOT + 'dictionaries/LanguagePacksViewModel.kt',
    ):
        return True
    p = PurePosixPath(path)
    return p.stem in V3_MODEL_TEST_NAMES


def selection(paths):
    """Return (android, release) booleans for the changed paths."""
    paths = list(paths)
    android = not paths or not all(is_docs(path) for path in paths)
    return android, android and (not paths or any(is_release_path(path) for path in paths))


def _load_catalog(catalog=None, root: Path = ROOT):
    if catalog is not None:
        return catalog
    return json.loads((root / 'ci/test-topics.json').read_text(encoding='utf-8'))


def _topics_for_test_file(path: str, class_to_topic: dict, root: Path):
    if not path.startswith(('app/src/test/', 'app/src/testDebug/')):
        return None
    p = PurePosixPath(path)
    if p.suffix not in ('.kt', '.java'):
        return None
    full_path = root / path
    if full_path.is_file():
        text = full_path.read_text(encoding='utf-8')
        package = re.search(r'^package\s+([\w.]+)', text, re.M)
        classes = re.findall(r'^\s*(?:public\s+|internal\s+|open\s+|final\s+)*class\s+(\w*Test)\b', text, re.M)
        if not package or not classes:
            return None
        topics = set()
        for name in classes:
            topic = class_to_topic.get(f'{package[1]}.{name}')
            if topic is None:
                return None
            topics.add(topic)
        return topics
    # Fallback for tests where the file isn't on disk (e.g. synthetic unit tests).
    matches = {topic for fqcn, topic in class_to_topic.items() if fqcn.rsplit('.', 1)[-1] == p.stem}
    return matches if len(matches) == 1 else None


def _topics_for_path(path: str, class_to_topic: dict, root: Path):
    if is_docs(path):
        return set()
    if is_release_path(path) or path in (JAVA_ROOT + 'backup/BackupContract.kt', JAVA_ROOT + 'backup/BackupManager.kt'):
        return None
    test_topics = _topics_for_test_file(path, class_to_topic, root)
    if test_topics is not None:
        return test_topics
    for prefix, topics in PACKAGE_TOPICS:
        if path.startswith(prefix):
            return set(topics)
    for prefix, topics in ASSET_TOPICS:
        if path == prefix or (prefix.endswith('/') and path.startswith(prefix)):
            return set(topics)
    return None


def build_shards(selected_topics, all_curated_topics, v3_models: bool):
    selected = set(selected_topics)
    curated_in_layout = {t for _, group in SHARD_LAYOUT for t in group}
    extra_curated = sorted(set(all_curated_topics) - curated_in_layout)

    buckets = []
    for name, group in SHARD_LAYOUT:
        members = list(group)
        if name == 'core':
            members.extend(extra_curated)
        chosen = [t for t in members if t in selected]
        if chosen:
            buckets.append([name, chosen])

    if UNSORTED in selected:
        # Attach unsorted to core if present, else to the smallest active shard so we never spin up an empty runner.
        target = next((b for b in buckets if b[0] == 'core'), None)
        if target is None:
            if buckets:
                target = min(buckets, key=lambda b: len(b[1]))
            else:
                target = ['core', []]
                buckets.append(target)
        target[1].append(UNSORTED)

    shards = []
    for name, topics in buckets:
        shards.append({
            'name': name,
            'topics': ','.join(topics),
            'v3_models': bool(v3_models and 'suggestions' in topics),
            'needs_age': 'data-backup' in topics,
        })
    return shards


def plan(paths, event: str = 'pull_request', catalog=None, root: Path = ROOT):
    paths = [p for p in paths if p]
    cat = _load_catalog(catalog, root)
    curated = list(cat['unit'].keys())
    class_to_topic = {cls: topic for topic, classes in cat['unit'].items() for cls in classes}
    android, release = selection(paths)
    if event == 'workflow_dispatch':
        android, release = True, True
    if not android:
        return {
            'android': False,
            'release': False,
            'full': False,
            'v3_models': False,
            'topics': [],
            'shards': [],
        }

    full = event in FULL_EVENTS or not paths or release
    selected = set()
    model_touched = any(is_model_path(p) for p in paths)
    if not full:
        for path in paths:
            mapped = _topics_for_path(path, class_to_topic, root)
            if mapped is None:
                full = True
                break
            selected.update(mapped)

    if full:
        v3_models = True
        ordered_topics = [*curated, UNSORTED]
    else:
        v3_models = model_touched
        if v3_models:
            selected.add('suggestions')
        ordered_topics = [t for t in curated if t in selected] + [UNSORTED]

    shards = build_shards(ordered_topics, curated, v3_models)
    return {
        'android': True,
        'release': release,
        'full': full,
        'v3_models': v3_models,
        'topics': ordered_topics,
        'shards': shards,
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', nargs='?')
    parser.add_argument('--event', default='pull_request',
                        help='Trigger event name (pull_request, push, workflow_dispatch).')
    parser.add_argument('--paths', nargs='*',
                        help='Explicit changed paths instead of running git diff.')
    parser.add_argument('--json', action='store_true', dest='as_json',
                        help='Print the full plan as JSON.')
    args = parser.parse_args(argv)

    if args.paths is not None:
        changed = args.paths
    elif args.base:
        changed = subprocess.check_output(
            ['git', 'diff', '--no-renames', '--name-only', '-z', args.base, 'HEAD'],
            cwd=ROOT, text=True).split('\0')
    else:
        parser.error('Provide a base commit or --paths')

    result = plan(changed, event=args.event)
    if args.as_json:
        print(json.dumps(result, indent=2))
        return 0
    print(f"android={str(result['android']).lower()}")
    print(f"release={str(result['release']).lower()}")
    print(f"full={str(result['full']).lower()}")
    print(f"v3_models={str(result['v3_models']).lower()}")
    print(f"topics={json.dumps(result['topics'], separators=(',', ':'))}")
    print(f"shards={json.dumps(result['shards'], separators=(',', ':'))}")
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
