"""Simulate GitHub at the gh process boundary. No network or checkout operations."""
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.parse import urlparse, parse_qs

from scripts import github_drafts as gh, release


class DraftTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.commit = 'a' * 40
        self.drafts = []
        self.remote = {}
        self.assets = {}
        self.writes = []
        self.interrupt = None
        self.tags = {}
        for channel, tag in [('stable', 'v26.12'), ('nightly', 'nightly/v26.12-nightly.12.120000Z')]:
            self.tags[tag] = self.commit
            folder = self.root / channel
            folder.mkdir()
            notes = folder / 'notes.md'
            notes.write_text(channel + ' notes')
            paths = [folder / name for name in ('full.apk', 'no-accessibility.apk', 'source.tar.gz',
                                                 'full.cdx.json', 'no-accessibility.cdx.json')]
            for path in paths:
                path.write_bytes(path.name.encode())
            sums = release.sums(paths, folder).encode()
            (folder / 'SHA256SUMS.txt').write_bytes(sums)
            self.drafts.append(gh.Draft(channel, tag, self.commit, notes, paths, sums))
        self.out = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(contextlib.redirect_stderr(io.StringIO()))
        gh.prepare_drafts(self.drafts)
        self.preview = json.loads(self.out.getvalue())
        self.approval = self.preview['approval']
        self.out.seek(0)
        self.out.truncate()
        self.calls = self.enterContext(patch.object(subprocess, 'check_output', side_effect=self.request))

    def request(self, command, input=None):
        self.assertEqual(command[:4], ['gh', 'api', '--hostname', 'github.com'])
        url = urlparse(command[-1])
        self.assertTrue(url.path.startswith(gh.REPO + '/'))
        path = url.path[len(gh.REPO):]
        if '-X' in command:
            self.assertEqual(command[command.index('-X') + 1], 'POST')
            self.writes.append(path)
            if path == '/releases':
                self.assertEqual(url.hostname, 'api.github.com')
                data = json.loads(input)
                self.assertIs(data['draft'], True)
                self.assertEqual(data['target_commitish'], self.commit)
                rid = len(self.remote) + 1
                upload = f'https://uploads.github.com{gh.RELEASES}/{rid}/assets{{?name,label}}'
                self.remote[rid] = dict(data, id=rid, upload_url=upload, published_at=None)
                self.assets[rid] = []
                return json.dumps(self.remote[rid])
            self.assertEqual(url.hostname, 'uploads.github.com')
            self.assertRegex(path, r'^/releases/[12]/assets$')
            rid = int(path.split('/')[2])
            self.assertIs(self.remote[rid]['draft'], True)
            asset = Path(command[command.index('--input') + 1])
            self.assertEqual(parse_qs(url.query), {'name': [asset.name]})
            self.assertNotIn(asset.name, [row['name'] for row in self.assets[rid]])
            row = dict(id=len(self.assets[rid])+1, created_at='2026-12-12T12:00:00Z',
                       name=asset.name, size=asset.stat().st_size, state='uploaded',
                       digest='sha256:' + hashlib.sha256(asset.read_bytes()).hexdigest())
            self.assets[rid].append(row)
            if self.interrupt == asset.name:
                self.interrupt = None
                raise subprocess.CalledProcessError(1, command)
            return json.dumps(row)
        self.assertEqual(url.hostname, 'api.github.com')
        if path.startswith('/git/ref/tags/'):
            tag = path.removeprefix('/git/ref/tags/')
            sha = self.tags[tag]
            obj = dict(type='tag', sha='b' * 40) if tag.startswith('nightly/') else dict(type='commit', sha=sha)
            return json.dumps(dict(ref='refs/tags/' + tag, object=obj))
        if path == '/git/tags/' + 'b' * 40:
            return json.dumps(dict(object=dict(type='commit', sha=self.tags[self.drafts[1].tag])))
        if path == '/releases' or path.endswith('/assets'):
            self.assertIn('--paginate', command)
            self.assertIn('--slurp', command)
            rows = list(self.remote.values()) if path == '/releases' else self.assets[int(path.split('/')[2])]
            return json.dumps([[], rows])
        self.assertRegex(path, '^/releases/[12]$')
        return json.dumps(self.remote[int(path.split('/')[2])])

    def test_preview_never_connects_and_execution_requires_both_notes(self):
        gh.prepare_drafts(self.drafts)
        for args in (['drafts', '--execute'], ['prepare', '--execute'],
                     ['drafts', '--stable-notes', 'one.md']):
            with patch.object(sys, 'argv', ['release', *args, '26.12', '--timestamp', '20261212.120000']), \
                    contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                release.main()
        self.calls.assert_not_called()

    def test_pair_approval_covers_notes_commit_and_ordered_assets(self):
        plans = self.preview['plans']
        self.assertEqual(self.approval, hashlib.sha256(json.dumps(plans, sort_keys=True).encode()).hexdigest())
        self.assertEqual(plans['nightly']['release']['body'], 'nightly notes')
        self.assertEqual(plans['stable']['assets'][0]['name'], 'full.apk')
        for change in ('notes', 'commit', 'assets'):
            with self.subTest(change=change):
                changed = []
                for draft in self.drafts:
                    paths = [draft.folder / name for name in draft.hashes if name != 'SHA256SUMS.txt']
                    notes = draft.folder / 'notes.md'
                    if draft.channel == 'nightly' and change == 'notes':
                        notes = draft.folder / 'edited.md'
                        notes.write_text('nightly notes\n')
                    if draft.channel == 'nightly' and change == 'assets':
                        paths[-1].write_bytes(b'changed')
                    checksums = release.sums(paths, draft.folder).encode()
                    (draft.folder / 'SHA256SUMS.txt').write_bytes(checksums)
                    commit = 'c' * 40 if change == 'commit' else draft.commit
                    changed.append(gh.Draft(draft.channel, draft.tag, commit, notes, paths, checksums))
                with self.assertRaisesRegex(ValueError, 'plan changed'):
                    gh.prepare_drafts(changed, self.approval)
        self.calls.assert_not_called()

    def test_second_channel_changed_after_plan_blocks_first_write(self):
        (self.drafts[1].folder / 'full.apk').write_bytes(b'changed after preview')
        with self.assertRaisesRegex(ValueError, 'Local asset changed'):
            gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)

    def test_both_tags_checked_before_any_writes(self):
        self.tags[self.drafts[1].tag] = 'c' * 40
        with self.assertRaisesRegex(ValueError, 'does not point'):
            gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)

    def test_resume_after_lost_upload_response_and_repeat(self):
        self.interrupt = 'no-accessibility.apk'
        with self.assertRaises(subprocess.CalledProcessError):
            gh.prepare_drafts(self.drafts, self.approval)
        gh.prepare_drafts(self.drafts, self.approval)
        self.assertEqual(len(self.writes), 14)
        self.out.seek(0)
        self.out.truncate()
        for rid, channel in [(1, 'stable'), (2, 'nightly')]:
            self.assertEqual(self.remote[rid]['body'], channel + ' notes')
            self.assertEqual(self.remote[rid]['prerelease'], rid == 2)
            self.assertEqual([a['name'] for a in self.assets[rid]], list(self.drafts[rid-1].hashes))
        self.writes.clear()
        gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)
        self.assertEqual(json.loads(self.out.getvalue()), self.preview)

    def test_listing_order_is_independent_of_upload_order(self):
        gh.prepare_drafts(self.drafts, self.approval)
        self.writes.clear()
        self.assets[1].reverse()
        gh.prepare_drafts(self.drafts, self.approval)
        full = next(row for row in self.assets[1] if row['name'] == 'full.apk')
        for change in ({'id': 42}, {'id': None}, {'created_at': '2026-12-12T12:00:01Z'}):
            with patch.dict(full, change), self.assertRaises(ValueError):
                gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)

    def test_missing_asset_is_reconciled_without_replacing_others(self):
        gh.prepare_drafts(self.drafts, self.approval)
        self.assets[2].pop()
        self.writes.clear()
        gh.prepare_drafts(self.drafts, self.approval)
        self.assertEqual(self.writes, ['/releases/2/assets'])
        self.assertEqual(self.assets[2][-1]['name'], 'SHA256SUMS.txt')

    def test_changed_plan_does_not_resume(self):
        gh.prepare_drafts(self.drafts, self.approval)
        self.writes.clear()
        self.drafts[1].plan = 'changed'
        with self.assertRaisesRegex(ValueError, 'Changed plan'):
            gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)

    def test_foreign_draft_is_never_claimed(self):
        self.remote[8] = dict(self.drafts[1].payload, id=8)
        with self.assertRaisesRegex(ValueError, 'without a local'):
            gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)

    def test_conflicts_stop_before_mutation(self):
        gh.prepare_drafts(self.drafts, self.approval)
        self.writes.clear()
        for item, changes in [(self.remote[1], {'draft': False}), (self.remote[2], {'prerelease': False}),
                              (self.remote[1], {'published_at': '2026-12-09T01:00:00Z'}),
                              (self.remote[2], {'tag_name': 'nightly/vother'}), (self.remote[2], {'body': 'other'}),
                              (self.assets[1][0], {'state': 'starter'}), (self.assets[1][0], {'digest': None}),
                              (self.assets[1][0], {'name': 'unknown.apk'})]:
            with patch.dict(item, changes), self.assertRaises(ValueError):
                gh.prepare_drafts(self.drafts, self.approval)
        self.assertFalse(self.writes)
