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

    def test_updater_copies_a_version_independent_recipe_for_each_channel(self):
        releases = {
            "stable": ("27.01", "27010000", "v27.01"),
            "nightly": ("27.01-nightly.01.000000Z", "1798761600", "nightly/v27.01-nightly.01.000000Z"),
        }
        stamp = recipe.release_properties(releases)
        read = recipe.subprocess.check_output

        def from_tag(command, **kwargs):
            if command[0] != "git":
                return read(command, **kwargs)
            self.assertEqual(["git", "show", f"{SHA}:gradle/release.properties"], command)
            return stamp

        for channel, (version, code, tag) in releases.items():
            with self.subTest(channel=channel), patch.object(recipe, "verify_tag"), \
                    patch.object(recipe.subprocess, "check_output", side_effect=from_tag):
                text = recipe.render(channel, tag, SHA)
                self.assertIn("AutoUpdateMode: Version\n", text)
                pattern = text.split("UpdateCheckMode: Tags ")[1].splitlines()[0]
                self.assertRegex(tag, pattern)
                for other in ("v27.01.1", "nightly/v27.01", releases["nightly" if channel == "stable" else "stable"][2]):
                    self.assertNotRegex(other, pattern)
                props = text.split("    gradleprops:\n")[1].split("\n\n")[0]
                self.assertNotIn("VERSION_", props)
                self.assertIn("PLEKTRA_GIT_DIRTY=false", props)
                self.assertEqual(text.count("AllowedAPKSigningKeys:"), 1)
                keys = text.split("AllowedAPKSigningKeys:\n")[1].split("\n\n")[0]
                public = (recipe.ROOT / f"docs/{channel}-signing-key-attestation.md").read_text()
                rows = recipe.re.findall(r"^([ABC]) +\w+ +([0-9a-f]{64})$", public, recipe.re.M)
                self.assertEqual([label for label, _ in rows], list("ABC"))
                self.assertEqual(keys.splitlines(), ["  - " + key for _, key in rows])
                binary = text.split("Binaries: ")[1].splitlines()[0].replace("%v", version)
                self.assertEqual(f"https://github.com/pkb-rocks/plektra/releases/download/{tag}/Plektra-{version}-fdroid.apk",
                                 binary)
                source, code_rx, name_source, name_rx = text.split("UpdateCheckData: ")[1].splitlines()[0].split("|")
                self.assertEqual((source, name_source), ("gradle/release.properties", ""))
                self.assertEqual(recipe.re.search(code_rx, stamp)[1], code)
                self.assertEqual(recipe.re.search(name_rx, tag)[1], version)
                with self.assertRaisesRegex(ValueError, "does not match"):
                    recipe.automated_recipe("", channel, version, int(code) + 1, SHA)

    def test_invalid_key_sets_and_ambiguous_template(self):
        stable = recipe.SIGNING_KEYS["stable"]
        nightly = recipe.SIGNING_KEYS["nightly"]
        self.assertTrue(set(stable).isdisjoint(nightly))
        for keys in (stable[:2], stable[::-1], nightly, (stable[0], stable[1], stable[1])):
            with patch.dict(recipe.SIGNING_KEYS, stable=keys), self.assertRaises(ValueError):
                recipe.signing_keys("stable")
        with patch.object(recipe.subprocess, "check_output",
                          return_value="PLEKTRA_VERSION_NAME=27.01\nPLEKTRA_VERSION_CODE=27010000\n"):
            with self.assertRaisesRegex(ValueError, "policy"):
                recipe.automated_recipe("AllowedAPKSigningKeys: other\nAutoUpdateMode: None\nUpdateCheckMode: None",
                                        "stable", "27.01", 27010000, SHA)
