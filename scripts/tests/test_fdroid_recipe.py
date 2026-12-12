import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / "fdroid-recipe.py"
SPEC = importlib.util.spec_from_file_location("fdroid_recipe", SCRIPT)
recipe = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(recipe)
SHA = "a" * 40


class FdroidRecipeTest(unittest.TestCase):
    def test_channels_are_disjoint(self):
        for channel, tag in [
            ("stable", "nightly/v26.12-nightly.09.233303Z"),
            ("nightly", "v26.12"),
            ("stable", "v26.13"),
            ("nightly", "nightly/v26.12-nightly.32.233303Z"),
            ("nightly", "nightly/v26.12-nightly.09.233303Z-rc1"),
        ]:
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                recipe.version_for(channel, tag)

    def test_release_versions(self):
        self.assertEqual(recipe.version_for("stable", "v26.12"), ("26.12", 26120000))
        self.assertEqual(
            recipe.version_for("nightly", "nightly/v27.01-nightly.01.000000Z"),
            ("27.01-nightly.01.000000Z", 1798761600),
        )

    def test_reject_retagged_build(self):
        source = (recipe.ROOT / "fdroiddata/metadata/rocks.pkb.plektra.yml").read_text()
        version = source.split("CurrentVersion: ")[1].splitlines()[0].strip("'")
        with patch.object(recipe, "verify_tag"), self.assertRaisesRegex(ValueError, "reuse"):
            recipe.render("stable", "v" + version, SHA)

    def test_resolve_remote_commit(self):
        ref = "refs/tags/v26.12"
        with patch.object(recipe.subprocess, "check_output") as remote:
            for answer in ["", f"{'b' * 40}\t{ref}\n", f"{SHA}\t{ref}\n{'b' * 40}\t{ref}^{{}}\n"]:
                remote.return_value = answer
                with self.assertRaises(ValueError):
                    recipe.verify_tag("v26.12", SHA)
            remote.return_value = f"{SHA}\t{ref}\n"
            recipe.verify_tag("v26.12", SHA)
            remote.return_value = f"{'b' * 40}\t{ref}\n{SHA}\t{ref}^{{}}\n"
            recipe.verify_tag("v26.12", SHA)

    def test_fdroid_build_contract(self):
        for name in ("rocks.pkb.plektra.yml", "rocks.pkb.plektra.nightly.yml"):
            path = recipe.ROOT / "fdroiddata/metadata" / name
            source = path.read_text()
            channel = "nightly" if ".nightly." in path.name else "stable"
            self.assertIn("    subdir: app\n    gradle:\n      - " + channel + "\n", source)
            self.assertIn("PLEKTRA_FDROID_BUILD=true", source)
            self.assertIn("PLEKTRA_UNSIGNED_RELEASE_BUILD=true", source)
            self.assertIn("AutoUpdateMode: None\nUpdateCheckMode: None", source)
            self.assertNotIn("scanignore:", source)
            if channel == "nightly":
                self.assertIn("plektra.typingTrainingUploadUrl=https://plektra.pkb.rocks", source)
            else:
                self.assertNotIn("PLEKTRA_NIGHTLY", source)
                self.assertNotIn("typingTrainingUploadUrl", source)
            version = source.split("CurrentVersion: ")[1].splitlines()[0].strip("'")
            tag = ("nightly/v" if channel == "nightly" else "v") + version
            commit = source.split("    commit: ")[1].splitlines()[0]
            with patch.object(recipe, "verify_tag") as verify:
                self.assertEqual(recipe.render(channel, tag, commit), source)
                verify.assert_called_once_with(tag, commit)
