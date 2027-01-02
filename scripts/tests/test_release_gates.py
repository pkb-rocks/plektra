"""Release-stage boundaries without external services or signing hardware."""

import contextlib
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

from scripts import release


def script(name):
    spec = importlib.util.spec_from_file_location(name, release.SCRIPTS / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class RebuildPolicyTest(unittest.TestCase):
    def test_require_known_prior_month_ancestor_and_safe_changes(self):
        answers = [b"false", b"a" * 40, b"", b"PLEKTRA_VERSION_NAME=26.12\n"]
        paths = b"app/src/main/java/a/Foo.kt\0gradle/release.properties\0docs/notes.md\0"
        with patch.object(subprocess, "check_output", side_effect=[*answers, paths]) as git:
            self.assertFalse(release.rebuild_all("27.01", "HEAD"))
            self.assertIn("refs/tags/v26.12^{commit}", git.call_args_list[1].args[0])
            self.assertIn("--no-renames", git.call_args.args[0])
        for extra in (
            b"scripts/release.py",
            b"gradle/libs.versions.toml",
            b"settings.gradle.kts",
            b"buildSrc/src/main/A.kt",
            b"app/proguard-rules.pro",
            b"app/build.gradle.kts",
            b".github/workflows/play.yml",
            b"unknown",
        ):
            with (
                self.subTest(extra=extra),
                patch.object(subprocess, "check_output", side_effect=[*answers, paths + extra + b"\0"]),
            ):
                self.assertTrue(release.rebuild_all("27.01", "HEAD"))
        error = subprocess.CalledProcessError(1, ["git"])
        for result in (
            [b"true"],
            [b"false", error],
            [*answers[:2], error],
            [*answers[:3], b"PLEKTRA_VERSION_NAME=26.11"],
            [*answers, error],
        ):
            with patch.object(subprocess, "check_output", side_effect=result):
                self.assertTrue(release.rebuild_all("27.01", "HEAD"))

    def test_coordinator_uses_distinct_slots_and_serializes_under_pressure(self):
        wrapper = script("release-gradle")
        with (
            tempfile.TemporaryDirectory() as tmp,
            patch.dict(
                os.environ,
                {
                    "PLEKTRA_GRADLE_COORDINATOR": "android-gradle",
                    "PLEKTRA_RELEASE_ADMISSION": str(Path(tmp) / "lock"),
                    "PLEKTRA_REBUILD": "true",
                },
            ),
            patch.object(sys, "argv", ["gradle", "--max-workers=2", "task"]),
        ):
            for slot, capacity in [("1", True), ("2", False)]:
                os.environ["PLEKTRA_RELEASE_SLOT"] = slot
                with (
                    patch.object(wrapper, "parallel_capacity", return_value=capacity),
                    patch.object(wrapper.fcntl, "flock") as lock,
                    patch.object(subprocess, "call", return_value=0) as call,
                    self.assertRaises(SystemExit),
                ):
                    wrapper.main()
                self.assertEqual(
                    lock.call_args.args[1],
                    wrapper.fcntl.LOCK_SH if capacity else wrapper.fcntl.LOCK_EX | wrapper.fcntl.LOCK_NB,
                )
                command = call.call_args.args[0]
                self.assertEqual(command[:3], ["android-gradle", "--slot", slot])
                self.assertIn("--no-build-cache", command)
                self.assertNotIn("--max-workers=2", command)
                if slot == "1":
                    self.assertIn("-Xmx6g", command[3])

    def test_short_memory_pressure_does_not_wait_for_the_whole_suite(self):
        wrapper = script("release-gradle")
        with (
            tempfile.TemporaryDirectory() as tmp,
            patch.dict(
                os.environ,
                {
                    "PLEKTRA_GRADLE_COORDINATOR": "android-gradle",
                    "PLEKTRA_RELEASE_SLOT": "1",
                    "PLEKTRA_RELEASE_ADMISSION": str(Path(tmp) / "lock"),
                },
            ),
            patch.object(wrapper, "parallel_capacity", side_effect=[False, True]),
            patch.object(wrapper.fcntl, "flock", side_effect=[BlockingIOError, None]) as lock,
            patch.object(wrapper.time, "sleep") as sleep,
            patch.object(subprocess, "call", return_value=0),
            self.assertRaises(SystemExit),
        ):
            wrapper.main()
        sleep.assert_called_once()
        self.assertEqual(lock.call_args.args[1], wrapper.fcntl.LOCK_SH)


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(patch.dict(os.environ, PLEKTRA_GRADLE_COORDINATOR=sys.executable))
        self.enterContext(patch.object(release, "ROOT", self.root))
        self.enterContext(patch.object(release, "revision", return_value="abc"))
        self.releases = release.versions("27.01", "20270101.000000")
        self.folder = self.root / "release" / self.releases["nightly"][0]
        self.folder.mkdir(parents=True)
        self.jobs = dict(release.builds("27.01", "20270101.000000", self.releases, self.folder))
        self.record = self.folder / "release.json"
        self.record.write_text('{"rebuild":"fdroid"}')
        self.expected = release.sums([self.record], self.folder).encode()
        self.prepared = self.enterContext(
            patch.object(release, "prepared", return_value=("abc", [self.record], {}, self.expected))
        )
        self.enterContext(patch.object(release, "version_stamp"))

    def test_resume_only_missing_rebuilds_and_reject_stale_evidence(self):
        qa, checks = release.proofs(self.folder, self.jobs, self.expected)
        self.assertEqual(list(checks), [p for p in self.jobs if p.parent.name == "fdroid"])
        release.require_proof(*qa, create=True)
        first, second = checks
        release.require_proof(*checks[first], create=True)
        with patch.object(release, "reproduce") as rebuild:
            release.verify_rebuilds(self.folder, "abc", self.jobs, self.expected)
            self.assertEqual(list(rebuild.call_args.args[1]), [second])
            rebuild.call_args.args[3](second)
        release.require_delivery(self.folder, self.jobs, self.expected)
        with self.assertRaisesRegex(ValueError, "proof"):
            release.require_delivery(self.folder, self.jobs, self.expected + b"changed")
        checks[first][0].unlink()
        checks[first][0].symlink_to(checks[second][0])
        with self.assertRaisesRegex(ValueError, "symlink"):
            release.require_delivery(self.folder, self.jobs, self.expected)

    def test_github_and_play_block_before_any_external_call(self):
        play = script("play-release")
        notes = self.root / "notes"
        notes.write_text("notes")
        other = self.root / "nightly"
        other.write_text("nightly")
        cli = ["27.01", "--timestamp", "20270101.000000"]
        commands = [
            (
                release.main,
                [
                    "release.py",
                    "drafts",
                    *cli,
                    "--stable-notes",
                    str(notes),
                    "--nightly-notes",
                    str(other),
                    "--execute",
                    "approval",
                ],
            ),
            (
                play.main,
                [
                    "play-release.py",
                    "pair",
                    *cli,
                    "--stable-notes",
                    str(notes),
                    "--nightly-notes",
                    str(other),
                    "--execute",
                    "approval",
                ],
            ),
            (play.main, ["play-release.py", "upload", *cli, "--notes", str(notes), "--execute"]),
        ]
        with (
            patch.dict(sys.modules, release=release),
            patch.object(play, "client") as client,
            patch("scripts.github_drafts.api") as api,
            patch.object(release, "sign_or_verify") as verify,
        ):
            for main, args in commands:
                with (
                    self.subTest(args=args),
                    patch.object(sys, "argv", args),
                    self.assertRaisesRegex(ValueError, "proof"),
                ):
                    main()
            client.assert_not_called()
            api.assert_not_called()
            verify.assert_not_called()

    def test_failed_qa_does_not_create_delivery_proof_or_prevent_packaging(self):
        started = threading.Event()
        packaged = threading.Event()

        def package(*args):
            args[-1]()
            self.assertTrue(started.wait(5))
            packaged.set()
            return self.prepared.return_value

        def failed_qa(*args):
            started.set()
            self.assertTrue(packaged.wait(5))
            raise ValueError("failed QA")

        self.prepared.side_effect = package
        with (
            patch.object(release, "run_qa", side_effect=failed_qa),
            patch.object(release, "verify_rebuilds"),
            self.assertRaisesRegex(ValueError, "failed QA"),
        ):
            release.pipeline(self.folder, self.releases, self.jobs, "prepare")
        self.assertTrue(packaged.is_set())
        self.assertFalse((self.folder / ".verified/qa").exists())
