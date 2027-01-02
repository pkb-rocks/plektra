#!/usr/bin/env python3
"""Build a small, release-specific PIV client and handle its fixed SSH protocol."""

import argparse
from contextlib import contextmanager, ExitStack
import fcntl
import io
import json
import os
from pathlib import Path
import runpy
import shlex
import shutil
import subprocess as sp
import sys
import tempfile
import zipfile

import release as R
from signing.mobile_client import decode, digest, encode, message, need, request_id, send

HERE = Path(__file__).resolve()
SIGNING = HERE.parent / "signing"


def sha(path):
    return R.sums([path], path.parent).split()[0]


def compile_bridge(classes):
    sdk = Path(R._qa_env()["ANDROID_HOME"])
    jar = sdk / "build-tools/36.0.0/lib/apksigner.jar"
    sp.run(
        ["javac", "-cp", jar, "-d", classes, SIGNING / "SignPlayBundle.java", SIGNING / "MobileBridge.java"],
        check=True,
        stdout=sys.stderr,
    )
    provider = Path(classes) / "META-INF/services/com.android.apksig.kms.KmsSignerEngineProvider"
    provider.parent.mkdir(parents=True)
    provider.write_text("MobileBridge\n")
    return ["java", "-Xmx256m", "-cp", os.pathsep.join(map(str, (classes, jar))), "MobileBridge"]


@contextmanager
def bridge(cli, src, out, cert):
    with sp.Popen([*cli, src, out, cert], stdin=sp.PIPE, stdout=sp.PIPE) as p:
        try:
            line = p.stdout.readline(6000)
            need(line.endswith(b"\n"), "Missing signing request")
            yield decode(line.strip().decode("ascii")), p
        finally:
            if p.poll() is None:
                p.kill()


def answer(p, sig):
    rest, _ = p.communicate(encode(sig).encode() + b"\n", timeout=90)
    need(p.returncode == 0 and not rest, "Failed to assemble signed output")


class Batch:
    def __init__(self):
        base, stamp = R.stamped_version()
        self.versions = R.versions(base, stamp)
        R.version_stamp(self.versions)
        self.folder = R.ROOT / "release" / self.versions["nightly"][0]
        self.jobs = dict(R.builds(base, stamp, self.versions, self.folder))
        self.commit, self.files, self.assets, self.raw = R.prepared(self.folder, self.versions, self.jobs)
        self.approved = R.approved_hashes(self.folder, self.raw)
        self.state = self.folder / ".verified"
        need(not self.state.is_symlink(), "Redirected verification directory")
        self.state.mkdir(exist_ok=True, mode=0o700)
        self.pending = self.state / "mobile-pending"
        need(not self.pending.is_symlink(), "Redirected pending directory")
        self.pending.mkdir(exist_ok=True, mode=0o700)
        self.plan = self.state / "mobile.json"
        self.play = {channel: R.play_identity(channel) for channel in self.versions}
        need(len({p["device"] for p in self.play.values()}) == 1, "Expected a single YK1")
        self.keys = runpy.run_path(str(R.SCRIPTS / "fdroid-recipe.py"))["SIGNING_KEYS"]

    def certificate(self, path):
        channel = path.parents[1].name
        if path.suffix == ".apk":
            return R.ROOT / "signing/lineages" / f"plektra-{channel}-v1.lineage"
        return Path(self.play[channel]["certificate"])

    def record(self, path, request):
        channel = path.parents[1].name
        play = self.play[channel]
        version, code, _ = self.versions[channel]
        return dict(
            name=path.name,
            channel=channel,
            version=version,
            code=int(code),
            sha256=self.approved[path],
            request=request,
            certfile=sha(self.certificate(path)),
            fingerprint=self.keys[channel][0] if path.suffix == ".apk" else play["fingerprint"],
            device=play["device"],
        )

    def unchanged(self):
        need(
            R.revision() == self.commit and R.sums(self.files, self.folder).encode() == self.raw,
            "Source or signing inputs changed",
        )

    def make_plan(self, cli):
        items = []
        for path in self.jobs:
            with tempfile.TemporaryDirectory(dir=self.state) as tmp:
                with bridge(cli, path, Path(tmp) / "output", self.certificate(path)) as (data, _):
                    items.append(self.record(path, request_id(path.name, data)))
        need(len(items) == 8, "Incomplete package set")
        self.unchanged()
        raw = json.dumps(
            dict(commit=self.commit, inputs=digest(self.raw), items=items),
            separators=(",", ":"),
            sort_keys=True,
        ).encode()
        R.require_proof(self.plan, raw, create=True)
        return raw

    def load(self, expected):
        need(not self.plan.is_symlink() and sha(self.plan) == expected, "Wrong signing plan")
        raw = self.plan.read_bytes()
        plan = json.loads(raw)
        need(
            digest(raw) == expected and plan["commit"] == self.commit and plan["inputs"] == digest(self.raw),
            "Plan or release changed",
        )
        need(len(plan["items"]) == len(self.jobs) == 8, "Incomplete signing plan")
        for path, item in zip(self.jobs, plan["items"], strict=True):
            need(self.record(path, item["request"]) == item, "Changed signing identity or input")
        return plan

    def existing(self, path):
        dest = R.signed_path(path)
        staged = self.pending / dest.name
        need(not dest.is_symlink() and not staged.is_symlink(), "Redirected output")
        if not (dest.exists() or staged.exists()):
            return None
        R.signing_approval(self.folder, self.jobs, self.raw)
        if dest.exists() and staged.exists():
            need(dest.samefile(staged), "Competing output")
        current = dest if dest.exists() else staged
        need(sha(path) == self.approved[path], "Source changed")
        checksum = R.verify_signed(path, path, current, self.versions, self.approved, record=True)
        if not dest.exists():
            os.link(current, dest)
        need(R.sums([dest], dest.parent).encode() == checksum, "Output changed")
        if path.suffix == ".aab":
            R.bundle_sidecar(dest, checksum, True)
        return checksum.decode().split()[0]

    def finish(self):
        for path in self.jobs:
            need(self.existing(path), "Missing signature")
        self.unchanged()
        for paths in self.assets.values():
            folder = paths[0].parent
            R.require_proof(folder / "SHA256SUMS.txt", R.sums(paths, folder).encode(), create=True)
        R.signed_batch(self.folder, self.jobs, self.raw, create=True)
        print("All eight signed packages verified for", self.commit, flush=True)

    def serve(self, cli, plan, expected, mode, reader, writer, finish):
        # Keep each JDK signing session open. Its CMS signingTime changes on restart.
        with ExitStack() as stack:
            pending = []
            messages = []
            for index, (path, item) in enumerate(zip(self.jobs, plan["items"], strict=True)):
                done = self.existing(path) if mode == "sign" else None
                if done:
                    messages.append(dict(index=index, verified=done))
                    continue
                work = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=self.state)))
                source = work / path.name
                shutil.copyfile(path, source)
                source.chmod(0o400)
                need(sha(source) == self.approved[path], "Changed signing input")
                signed = work / R.signed_path(path).name
                data, process = stack.enter_context(bridge(cli, source, signed, self.certificate(path)))
                need(request_id(path.name, data) == item["request"], "Changed signing request")
                messages.append(dict(index=index, data=encode(data)))
                pending.append((index, process, signed, data))
            self.unchanged()
            send(writer, dict(mode=mode, plan=expected))
            for msg in messages:
                send(writer, msg)
            send(writer, dict(ready=expected))
            if mode == "sign":
                for index, process, signed, data in pending:
                    reply = message(reader)
                    need(
                        set(reply) == {"index", "id", "signature"}
                        and reply["index"] == index
                        and reply["id"] == digest(data),
                        "Wrong signature response",
                    )
                    R.signing_approval(self.folder, self.jobs, self.raw, True)
                    answer(process, decode(reply["signature"]))
                    os.link(signed, self.pending / signed.name)
                finish()
            send(writer, dict(done=mode, commit=self.commit))


def start_command(target, host, run_as):
    # The pinned digest travels in the trusted command, independently of the SSH download.
    remote = (["sudo", "-n", "-u", run_as, "--"] if run_as else []) + ["cat", str(target)]
    ssh = shlex.join(
        [
            "ssh",
            "-T",
            "-o",
            "ForwardAgent=no",
            "-o",
            "ClearAllForwardings=yes",
            "-o",
            "BatchMode=yes",
            "--",
            host,
            shlex.join(remote),
        ]
    )
    command = f"""set -eu
umask 077
file=$(mktemp)
trap 'rm -f -- "$file"' EXIT
{ssh} > "$file"
test "$(shasum -a 256 "$file" | cut -d' ' -f1)" = {sha(target)}
bash "$file" "$@"
"""
    return shlex.join(["bash", "-c", command, "mobile"])


def starter(raw, host, run_as):
    need(host and not host.startswith("-") and not any(c.isspace() for c in host), "Invalid SSH target")
    command = [
        "env",
        "PATH=" + os.environ["PATH"],
        "ANDROID_HOME=" + R._qa_env()["ANDROID_HOME"],
        "PLEKTRA_YKMAN_PYTHON=" + os.environ.get("PLEKTRA_YKMAN_PYTHON", sys.executable),
        sys.executable,
        "-B",
        str(HERE),
        "serve",
    ]
    if run_as:
        command = ["sudo", "-n", "-u", run_as, "--", *command]
    files = {
        "__main__.py": (SIGNING / "mobile_client.py").read_bytes(),
        "plan.json": raw,
        "command.json": json.dumps(dict(host=host, remote=shlex.join(command))).encode(),
    }
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as archive:
        for name, data in files.items():
            archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)
    return (SIGNING / "mobile-starter.in").read_text().replace("@APP@", encode(buf.getvalue())).encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare")
    prepare.add_argument("--ssh-target", required=True)
    prepare.add_argument("--run-as")
    serve = commands.add_parser("serve")
    serve.add_argument("mode", choices=("check", "sign"))
    serve.add_argument("digest")
    complete = commands.add_parser("finish")
    complete.add_argument("digest")
    args = parser.parse_args()
    batch = Batch()
    if args.command == "finish":
        batch.load(args.digest)
        batch.finish()
        return
    with (
        os.fdopen(
            os.open(batch.state / "mobile.lock", os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600), "w"
        ) as lock,
        tempfile.TemporaryDirectory() as classes,
    ):
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        cli = compile_bridge(classes)
        if args.command == "prepare":
            raw = batch.make_plan(cli)
            target = batch.state / "Start-Mobil.sh"
            R.require_proof(target, starter(raw, args.ssh_target, args.run_as), create=True)
            print(sha(target), target, target.stat().st_size, "bytes")
            print("Inputs:", digest(batch.raw), "Commit:", batch.commit)
            print(start_command(target, args.ssh_target, args.run_as))
            return
        plan = batch.load(args.digest)

        def finish():
            # Inherit the session lock until verification finishes, without keeping SSH open.
            fd = os.open(
                batch.state / "mobile-verification.log",
                os.O_APPEND | os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW,
                0o600,
            )
            with os.fdopen(fd, "a") as log:
                sp.Popen(
                    [sys.executable, "-B", HERE, "finish", args.digest],
                    cwd=R.ROOT,
                    start_new_session=True,
                    pass_fds=(lock.fileno(),),
                    stdin=sp.DEVNULL,
                    stdout=log,
                    stderr=log,
                )

        batch.serve(cli, plan, args.digest, args.mode, sys.stdin.buffer, sys.stdout.buffer, finish)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (ValueError, OSError, sp.SubprocessError) as error:
        sys.exit(f"Mobile signing stopped: {error}")
