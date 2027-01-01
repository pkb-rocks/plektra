#!/usr/bin/env python3
"""Render one F-Droid build from a verified upstream tag, or check a local candidate."""
import argparse
from datetime import datetime
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = "https://github.com/pkb-rocks/plektra.git"
MONTH = r"[0-9]{2}\.(?:0[1-9]|1[0-2])"


def version_for(channel, tag):
    if channel == "stable":
        if not re.fullmatch(rf"v{MONTH}", tag):
            raise ValueError("expected vYY.MM (correction releases require a reviewed code)")
        version = tag[1:]
        return version, int(version.replace(".", "")) * 10000

    match = re.fullmatch(rf"nightly/v({MONTH})-nightly\.([0-9]{{2}})\.([0-9]{{6}})Z", tag)
    if not match:
        raise ValueError("expected nightly/vYY.MM-nightly.DD.HHmmssZ")
    base, day, time = match.groups()
    stamp = "20" + base.replace(".", "") + day + "." + time
    datetime.strptime(stamp, "%Y%m%d.%H%M%S")
    info = subprocess.check_output(
        [ROOT / "scripts/nightly-version.sh", base], text=True,
        env={**os.environ, "PLEKTRA_NIGHTLY_TIMESTAMP": stamp},
    )
    fields = dict(line.split("=", 1) for line in info.splitlines())
    if fields["tag_name"] != tag:
        raise ValueError("nightly-version.sh returned a different tag")
    return fields["full_version"], int(fields["version_code"])


def verify_tag(tag, commit):
    ref = "refs/tags/" + tag
    refs = subprocess.check_output(
        ["git", "ls-remote", "--tags", UPSTREAM, ref, ref + "^{}"], text=True
    )
    hashes = {name: sha for sha, name in (line.split() for line in refs.splitlines())}
    if hashes.get(ref + "^{}", hashes.get(ref)) != commit:
        raise ValueError("public tag missing or resolves to a different commit")


VERSION_FILE = "gradle/release.properties"
TAG_PATTERNS = {
    "stable": r"^v[0-9]{2}\.[0-9]{2}$",
    "nightly": r"^nightly/v[0-9]{2}\.[0-9]{2}-nightly\.[0-9]{2}\.[0-9]{6}Z$",
}


def release_properties(releases):
    stable, code, _ = releases["stable"]
    nightly, nightly_code, _ = releases["nightly"]
    return (f"PLEKTRA_VERSION_NAME={stable}\n"
            f"PLEKTRA_VERSION_CODE={code}\n"
            f"PLEKTRA_NIGHTLY_VERSION_SUFFIX={nightly.removeprefix(stable)}\n"
            f"PLEKTRA_NIGHTLY_VERSION_CODE={nightly_code}\n")


# SHA-256 of DER certificates in the verified v1 lineage order. Changes require review.
SIGNING_KEYS = {
    "stable": (
        "b28ac03130088bb27a356e1dd704b35f2701268474a386c348d07ed92f3ef71a",
        "0af4f6b9f964886eef11400926a388904388b1f6608d88eeba90d539f74d9099",
        "c9207e47369e421ae69d0e64ba1ba3e67e9a739d94e444a4ba83c1085cc09a56",
    ),
    "nightly": (
        "9866536b5a6da5152b0ba30b12b3cffae54990c5200647f352f40edb0f04f51e",
        "fe1d6f5c377843ef8875d598169c71afdb2913193681428d1446b261db678213",
        "6b0b93663a562cd575b2696d5905a80d4ab68420b28d06980fa703d6e572ede1",
    ),
}


def signing_keys(channel):
    verifier = (ROOT / f"scripts/verify-plektra-{channel}-rotation-apk.sh").read_text()
    active, = re.findall(rf"^{channel}_a_sha256=([0-9a-f]{{64}})$", verifier, re.M)
    keys = SIGNING_KEYS[channel]
    if len(set(keys)) != 3 or len(keys) != 3 or keys[0] != active:
        raise ValueError(f"Unexpected {channel} signing keys or active signer")
    return "AllowedAPKSigningKeys:\n" + "".join(f"  - {key}\n" for key in keys)


def automated_recipe(source, channel, version, code, commit):
    # The bot copies gradleprops verbatim. Version values must come from the tagged file.
    tagged = subprocess.check_output(["git", "show", f"{commit}:{VERSION_FILE}"], cwd=ROOT, text=True)
    props = dict(line.split("=", 1) for line in tagged.splitlines())
    nightly = channel == "nightly"
    key = "PLEKTRA_NIGHTLY_VERSION_CODE" if nightly else "PLEKTRA_VERSION_CODE"
    name = props.get("PLEKTRA_VERSION_NAME", "")
    if nightly:
        name += props.get("PLEKTRA_NIGHTLY_VERSION_SUFFIX", "")
    if name != version or props.get(key) != str(code):
        raise ValueError(f"{VERSION_FILE} at {commit} does not match the tag")
    if "AllowedAPKSigningKeys:" in source or source.count("AutoUpdateMode: None\nUpdateCheckMode: None") != 1:
        raise ValueError("Unexpected signing or update policy in reference recipe")
    prefix = "nightly/v" if nightly else "v"
    binary = f"https://github.com/pkb-rocks/plektra/releases/download/{prefix}%v/Plektra-%v-fdroid.apk"
    source = source.replace(f"Repo: {UPSTREAM}\n", f"Repo: {UPSTREAM}\nBinaries: {binary}\n")
    source = re.sub(r"^      - PLEKTRA_(?:NIGHTLY_)?VERSION_.*\n", "", source, flags=re.M)
    source = source.replace("      - PLEKTRA_UNSIGNED_RELEASE_BUILD=true\n",
                            "      - PLEKTRA_UNSIGNED_RELEASE_BUILD=true\n      - PLEKTRA_GIT_DIRTY=false\n")
    return source.replace("AutoUpdateMode: None\nUpdateCheckMode: None",
                          f"{signing_keys(channel)}\n"
                          f"AutoUpdateMode: Version\nUpdateCheckMode: Tags {TAG_PATTERNS[channel]}\n"
                          f"UpdateCheckData: {VERSION_FILE}|{key}=([0-9]+)||^{prefix}(.+)$")


def render(channel, tag, commit, candidate=False):
    version, code = version_for(channel, tag)
    if not re.fullmatch("[0-9a-f]{40}", commit) or not 0 < code <= 2_100_000_000:
        raise ValueError("expected a full SHA and a valid Android version code")
    if candidate:
        subprocess.run(["git", "cat-file", "-e", commit + "^{commit}"], cwd=ROOT, check=True)
    else:
        verify_tag(tag, commit)

    nightly = channel == "nightly"
    appid = "rocks.pkb.plektra" + (".nightly" if nightly else "")
    source = (ROOT / "fdroiddata/metadata" / (appid + ".yml")).read_text()
    if f"    gradle:\n      - {channel}\n" not in source or f"Repo: {UPSTREAM}\n" not in source:
        raise ValueError("unexpected flavor or repository")
    previous = int(source.split("CurrentVersionCode: ")[1].splitlines()[0])
    if code < previous:
        raise ValueError("refusing a version code downgrade")
    if code == previous and f"    commit: {commit}\n" not in source:
        raise ValueError("refusing to reuse a version code for a different commit")
    quoted = version if nightly else f"'{version}'"
    fields = {
        "  - versionName: ": quoted, "    versionCode: ": code, "    commit: ": commit,
        "CurrentVersion: ": quoted, "CurrentVersionCode: ": code,
    }
    # The reference builds predate the machine-readable version file.
    if code > previous:
        source = automated_recipe(source, channel, version, code, commit)
    for prefix, value in fields.items():
        source, count = re.subn("^" + re.escape(prefix) + ".*$", prefix + str(value), source, flags=re.M)
        if count != 1:
            raise ValueError(f"expected exactly one {prefix.strip()}")
    if candidate:
        source = "# Local candidate only. Public tag not checked. Do not submit.\n" + source
    return source


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("channel", choices=("stable", "nightly"))
    parser.add_argument("tag")
    parser.add_argument("commit")
    parser.add_argument("--candidate", action="store_true", help="local QA only, skip public tag lookup")
    try:
        sys.stdout.write(render(**vars(parser.parse_args())))
    except (ValueError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
