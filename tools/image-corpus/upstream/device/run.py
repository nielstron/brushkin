"""Run fetched, in-scope fixtures through an installed Brushkin APK in resumable batches."""

import argparse
from collections import Counter
from contextlib import contextmanager
import csv
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import subprocess
import tempfile
from uuid import uuid4
import zipfile


def json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


def write_jsonl(path, rows):
    with path.open("wb") as dst:
        for row in rows:
            dst.write(json_bytes(row))


def read_jsonl(path):
    with path.open() as src:
        return [json.loads(line) for line in src if line.strip()]


def fingerprint(path):
    with path.open("rb") as inp:
        return hashlib.file_digest(inp, "sha256").hexdigest()


def inventory(path):
    mapped = {}
    rows = []
    with path.open() as src:
        for row in csv.DictReader(src, delimiter="\t"):
            if row["disposition"] != "test":
                continue
            oid = row["oid"]
            if not re.fullmatch("[0-9a-f]{40}", oid) or not re.fullmatch(
                "[0-9a-f]{64}", row["sha256"]
            ):
                raise ValueError(
                    f"Invalid digests for {row['id']}; use the verified fetched manifest"
                )
            name = PurePosixPath(row["path"]).name
            suffix = PurePosixPath(name).suffix.lower()
            # The Android file opening action dispatches these containers by name, all others by bytes.
            dispatch = suffix[1:] if suffix in (".ora", ".xcf") else "image"
            key = oid if dispatch == "image" else f"{oid}-{dispatch}"
            source = Path(row["local"])
            if key in mapped and mapped[key]["sha256"] != row["sha256"]:
                raise ValueError(f"OID {oid} has conflicting input checksums")
            mapped.setdefault(
                key,
                {
                    "id": key,
                    "oid": oid,
                    "filename": name,
                    "format": row["format"],
                    "local": source,
                    "sha256": row["sha256"],
                    "size": int(row["size"]),
                },
            )
            rows.append(
                {
                    "id": row["id"],
                    "revision": row["revision"],
                    "result": key,
                    "oid": oid,
                    "sha256": row["sha256"],
                    "format": row["format"],
                }
            )
    return mapped, rows


class Device:
    def __init__(self, args):
        self.adb = [args.adb, "-s", args.serial]

    def call(self, *args, capture=False, check=True, timeout=None):
        return subprocess.run(
            [*self.adb, *map(str, args)],
            check=check,
            timeout=timeout,
            stdout=subprocess.PIPE if capture else None,
            stderr=subprocess.STDOUT if capture else None,
            text=capture,
        )

    def shell(self, *args, capture=False, check=True, timeout=None):
        return self.call(
            "shell", shlex.join(list(args)), capture=capture, check=check, timeout=timeout
        )

    def package(self, package):
        paths = self.shell("pm", "path", package, capture=True).stdout.splitlines()
        paths = [
            line.removeprefix("package:").strip() for line in paths if line.startswith("package:")
        ]
        base = [s for s in paths if s.endswith("/base.apk")]
        if len(paths) != 1 or len(base) != 1:
            raise RuntimeError(
                f"Standalone installed APK required, got {len(paths)} package paths for {package}"
            )
        return base[0]


@contextmanager
def hold_device(lockpath):
    with lockpath.open("a+") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise RuntimeError("Another full-corpus run owns this device") from exc
        yield


def bind_build(dev, args, out, apk, runner, runner_info):
    info = {
        "package": args.package,
        "apkSha256": dev.shell("sha256sum", apk, capture=True).stdout.strip().split()[0],
        "runnerSha256": fingerprint(runner),
        **runner_info,
        "fingerprint": dev.shell("getprop", "ro.build.fingerprint", capture=True).stdout.strip(),
        "sdk": dev.shell("getprop", "ro.build.version.sdk", capture=True).stdout.strip(),
        "abi": dev.shell("getprop", "ro.product.cpu.abi", capture=True).stdout.strip(),
    }
    if args.expected_apk and args.expected_apk.lower() != info["apkSha256"]:
        raise RuntimeError(f"Unexpected installed APK digest {info['apkSha256']}")
    path = out / "build.json"
    if path.exists() and info != json.loads(path.read_text()):
        raise RuntimeError(
            "Installed build or runner differs from this phase; choose a distinct phase name"
        )
    tmp = out / ".build.json.tmp"
    tmp.write_text(json.dumps(info, indent=2) + "\n")
    tmp.replace(path)
    return info


def restore(out):
    complete = set()
    temp = out / ".results.jsonl.tmp"
    with temp.open("wb") as aggregate:
        for batch in sorted((out / "batches").glob("[0-9]*")):
            if not (batch / "complete.json").is_file():
                raise RuntimeError(f"Incomplete committed directory {batch}")
            results = batch / "results.jsonl"
            with results.open("rb") as src:
                for line in src:
                    item = json.loads(line)
                    if item["id"] in complete:
                        raise ValueError(f"Duplicated committed fixture {item['id']}")
                    complete.add(item["id"])
                    aggregate.write(line if line.endswith(b"\n") else line + b"\n")
    temp.replace(out / "results.jsonl")
    return complete


def stage_input(items, host):
    fixtures = host / "fixtures"
    fixtures.mkdir()
    wire = []
    for item in items:
        inp = item["local"]
        if inp.stat().st_size != item["size"] or fingerprint(inp) != item["sha256"]:
            raise ValueError(f"Input changed after fetch: {item['filename']} {item['oid']}")
        dst = fixtures / item["oid"]
        if not dst.exists():
            try:
                os.link(inp, dst)
            except OSError:
                shutil.copyfile(inp, dst)
        wire.append(
            {
                "id": item["id"],
                "filename": item["filename"],
                "format": item["format"],
                "file": item["oid"],
            }
        )
    write_jsonl(host / "inputs.jsonl", wire)


def signing_digest(apk):
    cmd = shutil.which("apksigner")
    if cmd is None:
        sdk = Path(
            os.environ.get("ANDROID_HOME")
            or os.environ.get("ANDROID_SDK_ROOT")
            or Path.home() / "Library/Android/sdk"
        )
        candidates = sorted((sdk / "build-tools").glob("*/apksigner"), reverse=True)
        if not candidates:
            raise RuntimeError(
                "Set ANDROID_HOME or add apksigner to PATH to verify the test-only APK"
            )
        cmd = str(candidates[0])
    out = subprocess.run(
        [cmd, "verify", "--print-certs", str(apk)], capture_output=True, text=True, check=True
    )
    certs = re.findall(
        r"^.*Signer[^\n]*?certificate SHA-256 digest: ([0-9a-fA-F]{64})$", out.stdout, re.M
    )
    if not certs:
        raise ValueError("Could not determine test APK signing certificate")
    return certs


def install_runner(dev, apk, component):
    digests = signing_digest(apk)
    dev.call("install", "-r", "-t", apk)
    helper_path = dev.package(component.split("/")[0])
    installed = dev.shell("sha256sum", helper_path, capture=True).stdout.strip().split()[0]
    if fingerprint(apk) != installed:
        raise RuntimeError("Installed instrumentation APK differs from requested runner")
    return {
        "runnerMode": "instrumentation",
        "component": component,
        "runnerInstalledSha256": installed,
        "runnerSigningCertSha256": digests,
    }


def receive_file(dev, package, remote, path, timeout):
    cmd = [*dev.adb, "exec-out", shlex.join(["run-as", package, "cat", remote])]
    with path.open("wb") as dst:
        subprocess.run(cmd, stdout=dst, check=True, timeout=timeout)


def instrument_batch(dev, args, stage, nonce):
    rel = "cache/" + nonce
    dev.shell("run-as", args.package, "mkdir", "-p", rel)
    try:
        with zipfile.ZipFile(stage / "inputs.zip", "w", compression=zipfile.ZIP_STORED) as pack:
            pack.write(stage / "inputs.jsonl", "inputs.jsonl")
            for path in sorted((stage / "fixtures").iterdir()):
                pack.write(path, "fixtures/" + path.name)
        shutil.rmtree(stage / "fixtures")
        command = shlex.join(["run-as", args.package, "sh", "-c", f"cat > {rel}/inputs.zip"])
        with (stage / "inputs.zip").open("rb") as inp:
            subprocess.run(
                [*dev.adb, "shell", "-T", command],
                stdin=inp,
                check=True,
                timeout=args.batch_timeout,
            )
        (stage / "inputs.zip").unlink()
        result = dev.shell(
            "am",
            "instrument",
            "-w",
            "-e",
            "batch",
            nonce,
            args.instrumentation_component,
            capture=True,
            check=False,
            timeout=args.batch_timeout,
        )
        (stage / "device.log").write_text(result.stdout)
        lines = result.stdout.splitlines()
        if (
            result.returncode
            or "INSTRUMENTATION_RESULT: complete=true" not in lines
            or "INSTRUMENTATION_CODE: -1" not in lines
        ):
            raise RuntimeError(
                f"Instrumentation did not confirm completion; inspect {stage}/device.log"
            )
        for name in ("results.jsonl", "rgba.zip"):
            receive_file(dev, args.package, rel + "/" + name, stage / name, args.batch_timeout)
    finally:
        dev.shell("run-as", args.package, "rm", "-rf", rel, capture=True, check=False, timeout=20)


def run_batch(dev, scratch, out, number, items, args):
    batches = out / "batches"
    stage = Path(tempfile.mkdtemp(prefix=".incoming-", dir=batches))
    try:
        stage_input(items, stage)
        with (stage / "inputs.jsonl").open("rb") as inp:
            tag = hashlib.file_digest(inp, "sha256").hexdigest()[:12]
        final = batches / f"{number:04d}-{tag}"
        instrument_batch(dev, args, stage, f"{scratch}-{number}")
        rows = read_jsonl(stage / "results.jsonl")
        expected = [it["id"] for it in items]
        returned = [it["id"] for it in rows]
        if len(returned) != len(expected) or set(returned) != set(expected):
            raise ValueError(f"Device results do not cover input batch, check {stage}/device.log")
        with zipfile.ZipFile(stage / "rgba.zip") as archive:
            names = archive.namelist()
            if len(names) != len(set(names)):
                raise ValueError("RGBA archive contains duplicate entries")
            for info in archive.infolist():
                if info.filename.split("/")[0] not in expected:
                    raise ValueError("RGBA archive contains a case outside its batch")
        states = Counter(row["status"] for row in rows)
        (stage / "complete.json").write_text(
            json.dumps({"count": len(rows), "statuses": states}) + "\n"
        )
        stage.rename(final)
        with (
            (out / "results.jsonl").open("ab") as aggregate,
            (final / "results.jsonl").open("rb") as src,
        ):
            shutil.copyfileobj(src, aggregate)
        return states
    except BaseException:
        print(f"Incomplete batch retained at {stage}", flush=True)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "phase", help="separate immutable result directory (e.g. baseline or final)"
    )
    parser.add_argument(
        "--root", required=True, type=Path, help="work directory created by fetch.py"
    )
    parser.add_argument(
        "--manifest", type=Path, help="verified fetched TSV; defaults to ROOT/fetched.tsv"
    )
    parser.add_argument(
        "--instrumentation-apk",
        type=Path,
        help="test-only APK; defaults to ROOT/device/full-instrumentation.apk",
    )
    parser.add_argument(
        "--instrumentation-component",
        default="de.nielstron.brushkin.fullcorpus/test.brushkin.corpus.FullCorpusInstrumentation",
    )
    parser.add_argument(
        "--serial",
        default=os.environ.get("ANDROID_SERIAL"),
        help="adb serial when several devices are connected",
    )
    parser.add_argument("--package", default="de.nielstron.brushkin.opencl")
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    parser.add_argument("--expected-apk", help="require this installed APK SHA-256")
    parser.add_argument(
        "--batch-size", type=int, default=40, help="inputs per instrumentation session"
    )
    parser.add_argument("--batch-timeout", type=int, default=180)
    parser.add_argument("--limit", type=int, help="maximum unique new inputs this invocation")
    parser.add_argument(
        "--ids", nargs="+", help="select blob OIDs, full inventory ids or their result keys"
    )
    parser.add_argument(
        "--pause-file", type=Path, help="stop at a batch boundary while file exists"
    )
    parser.add_argument("--list", action="store_true", help="list selected inputs without adb")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9][\w.-]*", args.phase):
        parser.error("Invalid phase name")
    if args.batch_size < 1 or args.batch_timeout < 1 or (args.limit is not None and args.limit < 0):
        parser.error("Batch size and timeout must be positive; limit must be nonnegative")
    base = args.root.resolve() / "device"
    base.mkdir(parents=True, exist_ok=True)
    cases, aliases = inventory(args.manifest or args.root / "fetched.tsv")
    if args.ids:
        selectors = set(args.ids)
        known = {v for row in aliases for v in (row["id"], row["result"], row["oid"])}
        if selectors - known:
            parser.error(f"Unknown IDs in this manifest: {sorted(selectors - known)}")
        keys = {
            r["result"] for r in aliases if selectors.intersection((r["id"], r["result"], r["oid"]))
        }
        cases = {k: v for k, v in cases.items() if k in keys}
    if args.list:
        for case in list(cases.values())[: args.limit]:
            print(case["id"], case["format"], case["filename"], sep="\t")
        return
    if not args.serial:
        args.serial = subprocess.check_output([args.adb, "get-serialno"], text=True).strip()
    out = base / args.phase
    (out / "batches").mkdir(parents=True, exist_ok=True)
    pause = args.pause_file or base / "PAUSE"
    lock = base / (".device-" + hashlib.sha256(args.serial.encode()).hexdigest()[:16] + ".lock")
    with hold_device(lock):
        completed = restore(out)
        pending = [v for k, v in cases.items() if k not in completed][: args.limit]
        aliasfile = out / "aliases.jsonl"
        previous = {r["id"]: r for r in read_jsonl(aliasfile)} if aliasfile.exists() else {}
        for row in aliases:
            old = previous.get(row["id"])
            if old is not None and old != row:
                raise ValueError(f"Manifest changed for {row['id']}; use a new phase")
            previous[row["id"]] = row
        tempmap = out / ".aliases.tmp"
        write_jsonl(tempmap, previous.values())
        tempmap.replace(aliasfile)
        print(
            f"{args.phase}: {len(completed)} completed, {len(pending)} fetched unique inputs scheduled; output {out}",
            flush=True,
        )
        if pause.exists():
            print(f"Paused while {pause} exists", flush=True)
            return
        runner = (args.instrumentation_apk or base / "full-instrumentation.apk").resolve(
            strict=True
        )
        dev = Device(args)
        apk = dev.package(args.package)
        runner_info = install_runner(dev, runner, args.instrumentation_component)
        bound = bind_build(dev, args, out, apk, runner, runner_info)
        print(
            f"Using {args.serial}, API {bound['sdk']} {bound['abi']}, APK {bound['apkSha256']}",
            flush=True,
        )
        scratch = f"full-corpus-{uuid4().hex}"
        checked = 0
        start = len(list((out / "batches").glob("[0-9]*"))) + 1
        for offset in range(0, len(pending), args.batch_size):
            if pause.exists():
                print(f"Paused before next batch at {checked}/{len(pending)}", flush=True)
                break
            if dev.package(args.package) != apk:
                raise RuntimeError(
                    "Installed package changed during run; previous batch results remain intact"
                )
            group = pending[offset : offset + args.batch_size]
            number = start + offset // args.batch_size
            print(
                f"Batch {number}: {len(group)} inputs, progress {checked}/{len(pending)}",
                flush=True,
            )
            states = run_batch(dev, scratch, out, number, group, args)
            checked += len(group)
            print(
                f"Finished batch {number}: {dict(states)}, progress {checked}/{len(pending)}",
                flush=True,
            )
        print(
            f"Completed {checked} additional fixtures; total {len(completed) + checked}. Output {out / 'results.jsonl'}",
            flush=True,
        )


if __name__ == "__main__":
    main()
