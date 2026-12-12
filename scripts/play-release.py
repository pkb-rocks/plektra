#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.12"
# dependencies = ["google-auth", "google-api-python-client"]
# ///
"""Inspect a Plektra Play channel and prepare an uncommitted test-release upload."""

import argparse
import contextlib
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import tempfile
import sys
import zipfile

PROJECT = "pkb-rocks-plektra-play"
CHANNELS = {
    "nightly": "rocks.pkb.plektra.unsovereign.nightly",
    "stable": "rocks.pkb.plektra.unsovereign",
}
KEY_DIR = Path.home() / ".config/pkb-rocks/google-play"
STATE_DIR = Path.home() / ".local/state/pkb-rocks/google-play"
SCOPE = "https://www.googleapis.com/auth/androidpublisher"


def client(key_file, channel):
    from google.oauth2 import service_account
    from googleapiclient.discovery import build

    if key_file.is_symlink() or not key_file.is_file():
        raise ValueError(f"Service-account key is missing or is a symlink: {key_file}")
    for path in (key_file.parent, key_file):
        info = path.stat()
        if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
            raise ValueError(f"Only the current user may access {path}")
    data = json.loads(key_file.read_text())
    account = f"plektra-{channel}-release@{PROJECT}.iam.gserviceaccount.com"
    if data.get("type") != "service_account" or data.get("project_id") != PROJECT or data.get("client_email") != account:
        raise ValueError(f"The key does not belong to the Plektra {channel} release service account")
    if data.get("token_uri") != "https://oauth2.googleapis.com/token":
        raise ValueError("Unexpected OAuth token endpoint")
    credentials = service_account.Credentials.from_service_account_info(data, scopes=[SCOPE])
    return build("androidpublisher", "v3", credentials=credentials, cache_discovery=False)


def upload_plan(channel, base, timestamp, notes_file, track, *, artifacts=None):
    from release import verified_play_bundles

    if track not in ("alpha", "internal"):
        raise ValueError("Choose a test track")
    artifact = (verified_play_bundles(base, timestamp) if artifacts is None else artifacts)[channel]
    bundle = artifact["path"]
    name = artifact["version"]
    package = CHANNELS[channel]
    if bundle.suffix.lower() != ".aab" or not bundle.is_file():
        raise ValueError("Expected an existing .aab file")
    with zipfile.ZipFile(bundle) as archive:
        if not {"BundleConfig.pb", "base/manifest/AndroidManifest.xml"}.issubset(archive.namelist()):
            raise ValueError("The file is not an Android App Bundle")
    if not name.strip() or len(name) > 50:
        raise ValueError("Release name must contain 1–50 characters")
    notes = json.loads(notes_file.read_text())
    if not isinstance(notes, dict) or not notes:
        raise ValueError("Notes must be a JSON object mapping language codes to text")
    for language, text in notes.items():
        if not isinstance(language, str) or not language or not isinstance(text, str) or not text.strip() or len(text) > 500:
            raise ValueError("Each release note needs a language code and 1–500 characters")
    with bundle.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if digest != artifact["sha256"]:
        raise ValueError("Bundle differs from signed release")
    return {"package": package, "track": track, "name": name, "bundle": str(bundle.resolve()),
            "code": int(artifact["code"]), "commit": artifact["commit"],
            "sha256": digest, "releaseNotes": [{"language": k, "text": v} for k, v in sorted(notes.items())],
            "status": "draft", "committed": False}


def write_record(path, data, create=False):
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        staged = Path(tmp) / path.name
        with os.fdopen(os.open(staged, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "w") as stream:
            json.dump(data, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
        if create:
            os.link(staged, path)
        else:
            staged.replace(path)


@contextlib.contextmanager
def edit_lock(package):
    directory = STATE_DIR / package
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    info = directory.stat()
    if directory.is_symlink() or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
        raise ValueError(f"State directory must be private: {directory}")
    with (directory / ".edit.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def pending_edit(service, package):
    # A new edit invalidates the previous one. Reconcile only locally tracked edits.
    pending = []
    for path in (STATE_DIR / package).glob("edit-*.json"):
        record = json.loads(path.read_text())
        if record.get("phase") not in ("created", "uploaded", "draft-prepared", "validated"):
            continue
        if record.get("package") != package:
            raise ValueError(f"Unexpected package in {path}")
        edit_id = record["edit"]["id"]
        try:
            live = service.edits().get(packageName=package, editId=edit_id).execute(num_retries=0)
        except Exception as error:
            if getattr(getattr(error, "resp", None), "status", None) not in (404, 410):
                raise
            record["phase"] = "no-longer-available"
            write_record(path, record)
            continue
        if live.get("id") != edit_id:
            raise ValueError("Unexpected edit ID")
        record["edit"] = live
        pending.append((path, record))
    if len(pending) > 1:
        raise ValueError(f"Multiple pending edits for {package}")
    return pending[0] if pending else None


def show_status(service, package):
    pending = pending_edit(service, package)
    edit = pending[1]["edit"] if pending else service.edits().insert(packageName=package, body={}).execute(num_retries=0)
    try:
        args = dict(packageName=package, editId=edit["id"])
        tracks = service.edits().tracks().list(**args).execute(num_retries=0)
        bundles = service.edits().bundles().list(**args).execute(num_retries=0)
        print(json.dumps({"package": package, "tracks": tracks.get("tracks", []),
                          "bundles": bundles.get("bundles", []),
                          "pending": pending[1]["phase"] if pending else None,
                          "expiryTimeSeconds": edit.get("expiryTimeSeconds") if pending else None},
                         ensure_ascii=False, indent=2))
    finally:
        if not pending:
            service.edits().delete(packageName=package, editId=edit["id"]).execute(num_retries=0)


def verify_bundle(bundle, plan):
    if (str(bundle.get("versionCode")) != str(plan["code"])
            or bundle.get("sha256", "").lower() != plan["sha256"]):
        raise ValueError("Google bundle digest or version code differs from the signed release")


def send_bundle(service, args, data):
    from googleapiclient.http import MediaIoBaseUpload

    media = MediaIoBaseUpload(io.BytesIO(data), mimetype="application/octet-stream",
                              chunksize=8 * 1024 * 1024, resumable=True)
    request = service.edits().bundles().upload(**args, media_body=media)
    response = None
    while response is None:
        progress, response = request.next_chunk(num_retries=0)
        if progress:
            print(f"Upload: {int(progress.progress() * 100)}%", flush=True)
    return response


def release_set(releases):
    # Play may reorder notes, version codes or releases. Preserve duplicates and other fields.
    def canonical(release):
        value = {**release, "releaseNotes": sorted(release.get("releaseNotes", []), key=lambda n: n["language"])}
        if "versionCodes" in value:
            value["versionCodes"] = sorted(value["versionCodes"])
        return json.dumps(value, sort_keys=True)

    return sorted(canonical(release) for release in releases)


def upload(service, plan):
    package = plan["package"]
    data = Path(plan["bundle"]).read_bytes()
    if hashlib.sha256(data).hexdigest() != plan["sha256"]:
        raise ValueError("The bundle changed after verification")
    pending = pending_edit(service, package)
    if pending:
        record, result = pending
        if any(result.get(key) != value for key, value in plan.items()):
            raise ValueError(f"Pending edit belongs to another plan. Inspect {record} before proceeding.")
        edit = result["edit"]
    else:
        edit = service.edits().insert(packageName=package, body={}).execute(num_retries=0)
        record = STATE_DIR / package / f"edit-{edit['id']}.json"
        result = {**plan, "edit": edit, "phase": "created"}
        write_record(record, result, create=True)
    print(f"Edit record: {record}", flush=True)
    args = dict(packageName=package, editId=edit["id"])
    current = service.edits().tracks().get(**args, track=plan["track"]).execute(num_retries=0)
    if current.get("track") != plan["track"]:
        raise ValueError("Unexpected Play track")
    releases = current.get("releases", [])
    previous = [r for r in releases if r.get("status") != "draft"]
    if "previousReleases" in result and release_set(result["previousReleases"]) != release_set(previous):
        raise ValueError("Existing Play releases changed during this edit")
    drafts = [r for r in releases if r.get("status") == "draft"]
    release = {"name": plan["name"], "versionCodes": [str(plan["code"])],
               "status": "draft", "releaseNotes": plan["releaseNotes"]}
    attached = release_set(drafts) == release_set([release])
    if drafts and not attached and drafts != [{"status": "draft"}]:
        raise ValueError("Test track contains a different draft. Existing releases are preserved.")
    if not attached and result["phase"] in ("draft-prepared", "validated"):
        raise ValueError("Draft disappeared from the pending edit")
    if "previousReleases" not in result:
        result["previousReleases"] = previous
        write_record(record, result)
    bundles = service.edits().bundles().list(**args).execute(num_retries=0).get("bundles", [])
    matches = [b for b in bundles if str(b["versionCode"]) == str(plan["code"])]
    if not matches and (attached or result["phase"] != "created"):
        raise ValueError("Expected bundle missing from Play edit")
    response = matches[0] if matches else send_bundle(service, args, data)
    verify_bundle(response, plan)
    if not attached:
        result.update(phase="uploaded", bundleResponse=response)
        write_record(record, result)
        body = {"track": plan["track"], "releases": previous + [release]}
        updated = service.edits().tracks().update(**args, track=plan["track"], body=body).execute(num_retries=0)
        if (updated.get("track") != plan["track"] or
                release_set(updated.get("releases", [])) != release_set(previous + [release])):
            raise ValueError("Play did not return the expected track and all releases")
    result.update(phase="draft-prepared", release=release, bundleResponse=response)
    write_record(record, result)
    service.edits().validate(**args).execute(num_retries=0)
    result["phase"] = "validated"
    write_record(record, result)
    print(f"Validated uncommitted draft. Expiry (Unix seconds): {edit.get('expiryTimeSeconds', 'unknown')}.")


def paired_upload(args):
    from release import verified_play_bundles

    artifacts = verified_play_bundles(args.version, args.timestamp)
    targets = {
        "stable": (args.stable_notes, args.track),
        "nightly": (args.nightly_notes, args.nightly_track or args.track),
    }
    plans = {
        channel: upload_plan(channel, args.version, args.timestamp, notes, track, artifacts=artifacts)
        for channel, (notes, track) in targets.items()
    }
    if plans["stable"]["commit"] != plans["nightly"]["commit"]:
        raise ValueError("Both channels must use the same release commit")
    fingerprint = hashlib.sha256(json.dumps(plans, sort_keys=True).encode()).hexdigest()
    print(json.dumps({"plans": plans, "approval": fingerprint}, ensure_ascii=False, indent=2), flush=True)
    if args.execute is None:
        return
    if args.execute != fingerprint:
        raise ValueError("Release plan changed. Preview both channels again before execution.")
    results = dict.fromkeys(plans, "not started")
    with contextlib.ExitStack() as stack:
        services = {}
        for channel, plan in plans.items():
            stack.enter_context(edit_lock(plan["package"]))
            services[channel] = client(KEY_DIR / f"plektra-{channel}-service-account.json", channel)
            pending = pending_edit(services[channel], plan["package"])
            if pending and any(pending[1].get(key) != value for key, value in plan.items()):
                raise ValueError(f"{channel}: a pending edit belongs to another plan")
        try:
            for channel, plan in plans.items():
                results[channel] = "incomplete"
                upload(services[channel], plan)
                results[channel] = "validated, not committed"
        finally:
            print(json.dumps(results), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--channel", choices=tuple(CHANNELS))
    parser.add_argument("--credentials", type=Path)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("status", help="Inspect a pending edit or read tracks in a temporary edit")
    prepare = commands.add_parser("upload", help="Preview or resume an uncommitted test draft", allow_abbrev=False)
    prepare.add_argument("version", help="Stable base version YY.MM")
    prepare.add_argument("--timestamp", required=True, help="UTC build ID from release.py")
    prepare.add_argument("--track", choices=("alpha", "internal"), default="alpha")
    prepare.add_argument("--notes", type=Path, required=True, help="JSON language-to-text mapping")
    prepare.add_argument("--execute", action="store_true")
    pair = commands.add_parser("pair", help="Preview or resume both test drafts", allow_abbrev=False)
    pair.add_argument("version", help="Stable base version YY.MM")
    pair.add_argument("--timestamp", required=True)
    pair.add_argument("--track", choices=("alpha", "internal"), default="alpha")
    pair.add_argument("--nightly-track", choices=("alpha", "internal"),
                      help="Override --track for Nightly only")
    for channel in CHANNELS:
        pair.add_argument(f"--{channel}-notes", type=Path,
                          default=Path(__file__).resolve().parents[1] / f".github/release-templates/play-{channel}.json")
    pair.add_argument("--execute", metavar="APPROVAL", help="SHA-256 of both previewed plans")
    discard = commands.add_parser("discard", help="Discard a specific locally tracked edit", allow_abbrev=False)
    discard.add_argument("--id", required=True)
    discard.add_argument("--execute", action="store_true", required=True)
    args = parser.parse_args()
    if args.command == "pair":
        if args.credentials or args.channel:
            parser.error("pair uses both channels and their respective service accounts")
        paired_upload(args)
        return
    args.channel = args.channel or "nightly"
    package = CHANNELS[args.channel]
    key_file = args.credentials or KEY_DIR / f"plektra-{args.channel}-service-account.json"
    if args.command == "upload":
        plan = upload_plan(args.channel, args.version, args.timestamp, args.notes, args.track)
        print(json.dumps(plan, ensure_ascii=False, indent=2), flush=True)
        if not args.execute:
            return

    with edit_lock(package):
        service = client(key_file, args.channel)
        if args.command == "status":
            show_status(service, package)
        elif args.command == "discard":
            pending = pending_edit(service, package)
            if not pending or pending[1]["edit"]["id"] != args.id:
                raise ValueError("The ID must match this channel's locally tracked, active edit")
            service.edits().delete(packageName=package, editId=args.id).execute(num_retries=0)
            path, result = pending
            result["phase"] = "discarded"
            write_record(path, result)
        else:
            upload(service, plan)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"ERROR: {error}", file=sys.stderr)
        sys.exit(1)
