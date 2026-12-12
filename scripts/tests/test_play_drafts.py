"""Simulated uncommitted Google Play edits. No account or network required."""
import argparse
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
import zipfile

from scripts import release


spec = importlib.util.spec_from_file_location('play', Path(__file__).parents[1] / 'play-release.py')
play = importlib.util.module_from_spec(spec)
spec.loader.exec_module(play)


class PlayDraftTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(patch.object(play, 'STATE_DIR', root / 'state'))
        self.enterContext(patch.dict(sys.modules, release=release))
        self.bundle = root / 'Plektra-test-play.aab'
        with zipfile.ZipFile(self.bundle, 'w') as archive:
            archive.writestr('BundleConfig.pb', b'bundle')
            archive.writestr('base/manifest/AndroidManifest.xml', b'manifest')
        self.notes = root / 'notes.json'
        self.notes.write_text('{"en-US": "English", "de-DE": "Deutsch"}')
        self.digest = hashlib.sha256(self.bundle.read_bytes()).hexdigest()
        self.verified = dict(path=self.bundle, version='26.12', code=26120000,
                             sha256=self.digest, commit='a' * 40)
        self.enterContext(patch.object(release, 'verified_play_bundles', return_value={'stable': self.verified}))
        self.plan = play.upload_plan('stable', '26.12', '20261212.170000', self.notes, 'alpha')
        self.package = play.CHANNELS['stable']
        self.enterContext(play.edit_lock(self.package))
        self.service = Mock()
        self.edits = self.service.edits.return_value
        self.edit = {'id': 'r1', 'expiryTimeSeconds': '2200000000'}
        self.edits.insert.return_value.execute.return_value = self.edit
        self.edits.get.return_value.execute.return_value = self.edit
        self.tracks = self.edits.tracks.return_value
        self.track = {'track': 'alpha', 'releases': [{'status': 'completed', 'versionCodes': ['4']}]}
        self.tracks.get.return_value.execute.return_value = self.track
        self.tracks.list.return_value.execute.return_value = {'tracks': [self.track]}
        self.tracks.update.side_effect = lambda **kw: Mock(execute=Mock(return_value=kw['body']))
        self.live = {'bundles': []}
        self.edits.bundles.return_value.list.return_value.execute.return_value = self.live
        self.response = {'versionCode': 26120000, 'sha256': self.digest}
        self.send = self.enterContext(patch.object(play, 'send_bundle', return_value=self.response))
        self.record = play.STATE_DIR / self.package / 'edit-r1.json'

    def tearDown(self):
        self.edits.commit.assert_not_called()

    def test_resume_after_validation_failure_does_not_duplicate_upload_or_modify_other_release(self):
        self.edits.validate.return_value.execute.side_effect = [OSError('offline'), {}]
        with self.assertRaises(OSError):
            play.upload(self.service, self.plan)
        self.assertEqual('draft-prepared', json.loads(self.record.read_text())['phase'])
        self.assertEqual(0o600, self.record.stat().st_mode & 0o777)
        updated = self.tracks.update.call_args.kwargs['body']
        self.assertEqual(self.track['releases'][0], updated['releases'][0])
        self.assertEqual('draft', updated['releases'][1]['status'])
        self.assertEqual(['26120000'], updated['releases'][1]['versionCodes'])
        self.tracks.get.return_value.execute.return_value = updated
        self.live['bundles'].append(self.response)
        play.show_status(self.service, self.package)
        self.edits.delete.assert_not_called()
        play.upload(self.service, self.plan)
        self.assertEqual('validated', json.loads(self.record.read_text())['phase'])
        self.edits.insert.assert_called_once()
        self.send.assert_called_once()
        self.tracks.update.assert_called_once()

    def test_only_the_expected_complete_track_can_be_validated(self):
        def modify(transform):
            return lambda **kw: Mock(execute=Mock(return_value=transform(kw['body'])))

        for transform in (
            lambda body: {**body, 'releases': body['releases'][1:]},
            lambda body: {**body, 'releases': body['releases'] + [body['releases'][-1]]},
            lambda body: {**body, 'track': 'production'},
            lambda body: {**body, 'releases': [{'status': 'completed', 'versionCodes': ['5']}, body['releases'][-1]]},
        ):
            self.tracks.update.side_effect = modify(transform)
            with self.assertRaisesRegex(ValueError, 'all releases'):
                play.upload(self.service, self.plan)
            self.live['bundles'] = [self.response]
            self.edits.validate.assert_not_called()
        self.tracks.update.side_effect = modify(lambda body: {**body, 'releases': body['releases'][::-1]})
        play.upload(self.service, self.plan)
        self.edits.validate.assert_called_once()
        self.send.assert_called_once()

    def test_resume_rejects_lost_existing_release_even_if_our_draft_is_present(self):
        self.tracks.update.side_effect = OSError("response lost")
        with self.assertRaises(OSError):
            play.upload(self.service, self.plan)
        updated = self.tracks.update.call_args.kwargs['body']
        self.tracks.get.return_value.execute.return_value = {**updated, 'releases': updated['releases'][1:]}
        self.live['bundles'] = [self.response]
        with self.assertRaisesRegex(ValueError, 'releases changed'):
            play.upload(self.service, self.plan)
        self.edits.validate.assert_not_called()
        self.tracks.update.assert_called_once()

    def test_foreign_draft_remains_intact_and_visible(self):
        self.track['releases'].append({'status': 'draft', 'name': 'other'})
        with self.assertRaisesRegex(ValueError, 'different draft'):
            play.upload(self.service, self.plan)
        play.show_status(self.service, self.package)
        self.edits.insert.assert_called_once()
        self.edits.delete.assert_not_called()
        self.send.assert_not_called()
        self.tracks.update.assert_not_called()

    def test_changed_plan_does_not_invalidate_pending_edit(self):
        self.send.side_effect = OSError('offline')
        with self.assertRaises(OSError):
            play.upload(self.service, self.plan)
        with self.assertRaisesRegex(ValueError, 'another plan'):
            play.upload(self.service, dict(self.plan, track='internal'))
        self.edits.insert.assert_called_once()
        self.tracks.update.assert_not_called()

    def test_completed_upload_is_discovered_after_lost_response(self):
        self.send.side_effect = OSError('timeout')
        with self.assertRaises(OSError):
            play.upload(self.service, self.plan)
        self.live['bundles'].append(self.response)
        play.upload(self.service, self.plan)
        self.send.assert_called_once()
        self.tracks.update.assert_called_once()

    def test_wrong_code_or_hash_blocks_track_update(self):
        for key in ('sha256', 'versionCode'):
            with self.subTest(key=key):
                self.send.return_value = {**self.response, key: 'wrong'}
                with self.assertRaisesRegex(ValueError, 'digest or version'):
                    play.upload(self.service, self.plan)
        self.tracks.update.assert_not_called()

    def test_expired_record_is_retained_and_permission_errors_do_not_clear_it(self):
        self.send.side_effect = OSError('timeout')
        with self.assertRaises(OSError):
            play.upload(self.service, self.plan)
        error = OSError()
        error.resp = Mock(status=403)
        self.edits.get.return_value.execute.side_effect = error
        with self.assertRaises(OSError):
            play.pending_edit(self.service, self.package)
        self.assertEqual('created', json.loads(self.record.read_text())['phase'])
        error.resp.status = 404
        self.assertIsNone(play.pending_edit(self.service, self.package))
        self.assertEqual('no-longer-available', json.loads(self.record.read_text())['phase'])
        self.edits.delete.assert_not_called()

    def test_changed_artifact_never_reaches_play(self):
        self.bundle.write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'changed'):
            play.upload(self.service, self.plan)
        self.service.edits.assert_not_called()

    def test_release_verifier_controls_upload_metadata(self):
        self.verified['sha256'] = 'f' * 64
        with self.assertRaisesRegex(ValueError, 'signed release'):
            play.upload_plan('stable', '26.12', '20261212.170000', self.notes, 'alpha')
        with self.assertRaisesRegex(ValueError, 'test track'):
            play.upload_plan('stable', '26.12', '20261212.170000', self.notes, 'production')

    def test_pair_resumes_only_missing_uploads_with_distinct_edits_and_services(self):
        self.check_pair_resume(nightly_track=None)

    def test_pair_resumes_internal_nightly_without_using_its_closed_track(self):
        self.check_pair_resume(nightly_track="internal")

    def check_pair_resume(self, nightly_track):
        args = argparse.Namespace(version="26.12", timestamp="20261212.170000", track="alpha",
                                  stable_notes=self.notes, nightly_notes=self.notes,
                                  nightly_track=nightly_track, execute=None)
        nightly = Mock()
        nightly_edits = nightly.edits.return_value
        other = {"id": "night-edit", "expiryTimeSeconds": "2200000000"}
        nightly_edits.insert.return_value.execute.return_value = other
        nightly_edits.get.return_value.execute.return_value = other
        tracks = nightly_edits.tracks.return_value
        tracks.get.return_value.execute.return_value = (
            {"track": "internal", "releases": [{"status": "draft"}]} if nightly_track else self.track
        )
        tracks.update.side_effect = lambda **kw: Mock(execute=Mock(return_value=kw["body"]))
        nightly_edits.bundles.return_value.list.return_value.execute.return_value = {"bundles": []}
        nightly_code = 1797094800
        nightly_bundle = self.bundle.with_name("nightly.aab")
        with zipfile.ZipFile(nightly_bundle, 'w') as archive:
            archive.writestr('BundleConfig.pb', b'nightly')
            archive.writestr('base/manifest/AndroidManifest.xml', b'other manifest')
        digest = hashlib.sha256(nightly_bundle.read_bytes()).hexdigest()
        release.verified_play_bundles.return_value["nightly"] = dict(
            self.verified, version="26.12-nightly.12.170000Z", code=nightly_code, path=nightly_bundle, sha256=digest)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            play.paired_upload(args)
        args.execute = json.loads(output.getvalue())["approval"]
        self.send.side_effect = [self.response, OSError("interrupted"), {"versionCode": nightly_code, "sha256": digest}]
        night_dir = play.STATE_DIR / play.CHANNELS["nightly"]
        night_dir.mkdir(mode=0o700)
        with patch.object(play, "client", side_effect=[self.service, nightly] * 2), \
                patch.object(play, "edit_lock", return_value=contextlib.nullcontext()):
            with self.assertRaisesRegex(OSError, "interrupted"):
                play.paired_upload(args)
            self.assertEqual("validated", json.loads(self.record.read_text())["phase"])
            self.tracks.get.return_value.execute.return_value = self.tracks.update.call_args.kwargs["body"]
            self.live["bundles"] = [self.response]
            play.paired_upload(args)
        self.assertEqual("validated", json.loads((night_dir / "edit-night-edit.json").read_text())["phase"])
        self.assertEqual(["r1", "night-edit", "night-edit"], [call.args[1]["editId"] for call in self.send.call_args_list])
        self.assertEqual([self.service, nightly, nightly], [call.args[0] for call in self.send.call_args_list])
        self.assertEqual(nightly_bundle.read_bytes(), self.send.call_args.args[2])
        self.assertEqual("alpha", self.tracks.update.call_args.kwargs["track"])
        self.assertEqual(nightly_track or "alpha", tracks.update.call_args.kwargs["track"])
        self.assertEqual(nightly_track or "alpha", tracks.update.call_args.kwargs["body"]["track"])
        for read in tracks.get.call_args_list:
            self.assertEqual(nightly_track or "alpha", read.kwargs["track"])
        for edits in [self.edits, nightly_edits]:
            edits.insert.assert_called_once()
            edits.tracks.return_value.update.assert_called_once()
            edits.commit.assert_not_called()

    def test_pair_cli_binds_the_nightly_track_before_account_access(self):
        release.verified_play_bundles.return_value["nightly"] = dict(
            self.verified, version="26.12-nightly.12.170000Z", code=1797094800)
        command = ["play-release.py", "pair", "26.12", "--timestamp", "20261212.170000",
                   "--stable-notes", str(self.notes), "--nightly-notes", str(self.notes)]
        output = io.StringIO()
        with patch.object(play, "client") as client:
            with patch.object(sys, "argv", command + ["--nightly-track", "internal"]), contextlib.redirect_stdout(output):
                play.main()
            preview = json.loads(output.getvalue())
            self.assertEqual("alpha", preview["plans"]["stable"]["track"])
            self.assertEqual("internal", preview["plans"]["nightly"]["track"])
            with patch.object(sys, "argv", command + ["--execute", preview["approval"]]):
                with self.assertRaisesRegex(ValueError, "plan changed"):
                    play.main()
            client.assert_not_called()

    def test_pair_preflights_both_channels_and_stops_on_first_failure(self):
        args = argparse.Namespace(version="26.12", timestamp="20261212.170000", track="alpha",
                                  stable_notes=self.notes, nightly_notes=self.notes, nightly_track=None, execute=None)
        release.verified_play_bundles.return_value["nightly"] = dict(
            self.verified, version="26.12-nightly.12.170000Z", code=1765501200)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            play.paired_upload(args)
        args.execute = json.loads(output.getvalue())["approval"]
        with patch.object(play, "client", return_value=self.service) as client, \
                patch.object(play, "edit_lock", return_value=contextlib.nullcontext()), \
                patch.object(play, "upload", side_effect=OSError("interrupted")) as upload:
            with self.assertRaisesRegex(OSError, "interrupted"):
                play.paired_upload(args)
            self.assertEqual(2, client.call_count)
            upload.assert_called_once_with(self.service, self.plan)
            client.reset_mock()
            args.nightly_notes = self.notes.with_name("changed.json")
            args.nightly_notes.write_text('{"en-US": "Changed text"}')
            with self.assertRaisesRegex(ValueError, "plan changed"):
                play.paired_upload(args)
            client.assert_not_called()
            args.nightly_notes.write_text('{}')
            with self.assertRaisesRegex(ValueError, "Notes"):
                play.paired_upload(args)
            client.assert_not_called()
