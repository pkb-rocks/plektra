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
        "      - PLEKTRA_VERSION_NAME=": version.split("-")[0],
    }
    if nightly:
        fields["      - PLEKTRA_NIGHTLY_VERSION_CODE="] = code
        fields["      - PLEKTRA_NIGHTLY_VERSION_SUFFIX="] = version.removeprefix(version.split("-")[0])
    else:
        fields["      - PLEKTRA_VERSION_CODE="] = code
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
