# Copyright 2024-2026 the original author or authors.
# Licensed under the Apache License, Version 2.0.
"""Durable per-execution sandbox journal. Control RPCs never run a long tool inline."""
import base64
import codecs
import errno
import gzip
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time


def atomic(path, value):
    tmp = path.with_name(path.name + "." + str(os.getpid()) + ".tmp")
    with tmp.open("w") as out:
        json.dump(value, out)
        out.flush()
        os.fsync(out.fileno())
    os.replace(tmp, path)
    sync_directory(path.parent)


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def identity(pid):
    try:
        stat = Path("/proc/" + str(pid) + "/stat").read_text().split(")", 1)[1].split()
        return [stat[19], Path("/proc/sys/kernel/random/boot_id").read_text().strip()]
    except (FileNotFoundError, ProcessLookupError):
        birth = subprocess.run(["ps", "-p", str(pid), "-o", "lstart="], capture_output=True, text=True).stdout.strip()
        return [birth, "portable-process"] if birth else None


def process_namespace():
    try:
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        return boot + ":" + os.readlink("/proc/self/ns/pid")
    except OSError:
        return None


def alive(owner):
    return owner.get("identity") is not None and identity(owner["pid"]) == owner["identity"]


def job_path(root, execution):
    if not execution or len(execution) > 256 or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-" for c in execution):
        raise ValueError("Invalid stable execution ID")
    return root / ".durable-executions" / execution


def file_path(root, value):
    path = Path(value)
    path = (path if path.is_absolute() else root / path).resolve()
    if not path.is_relative_to(root):
        raise ValueError("File transfer is outside the sandbox workspace")
    if path == root / ".durable-sandbox-identity" or path == root / ".durable-executions" or (root / ".durable-executions") in path.parents:
        raise ValueError("The execution journal is private")
    return path


def perform(root, job, request, timing):
    tool, args = request["tool"], request["arguments"]
    if tool == "artifact.publish":
        target = file_path(root, args["path"])
        if ".durable-executions" in target.relative_to(root).parts:
            raise ValueError("Private runtime files cannot be published")
        if not target.is_file():
            raise ValueError("Artifact must be a regular file")
        with target.open("rb") as source:
            before = os.fstat(source.fileno())
            content = source.read(16 * 1024 * 1024 + 1)
            after = os.fstat(source.fileno())
        if len(content) > 16 * 1024 * 1024:
            raise ValueError("Artifact exceeds 16 MiB")
        if (before.st_ino, before.st_size, before.st_mtime_ns) != (after.st_ino, after.st_size, after.st_mtime_ns):
            raise ValueError("Artifact changed during export")
        return "SUCCEEDED", {"content": base64.b64encode(content).decode(), "size": len(content), "sha256": hashlib.sha256(content).hexdigest()}
    if tool == "fs.upload":
        target = file_path(root, args["path"])
        data = base64.b64decode(args["content"], validate=True)
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_name(target.name + ".durable-" + request["execution"])
        with tmp.open("wb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(tmp, target)
        return "SUCCEEDED", {"path": args["path"], "error": None}
    if tool == "fs.download":
        target = file_path(root, args["path"])
        if not target.is_file():
            return "FAILED", {"path": args["path"], "content": None, "error": "file_not_found"}
        if target.stat().st_size > 64 * 1024 * 1024:
            raise ValueError("Download exceeds 64 MiB")
        return "SUCCEEDED", {"path": args["path"], "content": base64.b64encode(target.read_bytes()).decode(), "error": None}
    if tool != "sandbox.exec":
        raise ValueError("Unsupported Sandbox operation")
    timeout = int(args.get("timeout_seconds", 30))
    if timeout < 1 or timeout > 86400:
        raise ValueError("Tool timeout must be 1..86400 seconds")
    with (job / "output").open("wb") as output:
        process = subprocess.Popen(["sh", "-c", args["command"]], cwd=root, stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        atomic(job / "process.json", {"pid": process.pid, "identity": identity(process.pid)})
        deadline = time.monotonic() + timeout
        stopped = False
        heartbeat_due = 0
        while process.poll() is None:
            now = time.monotonic()
            if heartbeat_due <= now:
                pulse(job)
                heartbeat_due = now + 2
            if (job / "cancel").exists() or time.monotonic() >= deadline:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.wait()
                stopped = True
                break
            time.sleep(0.1)
        code = process.wait()
        timing["processExitObservedAt"] = time.time_ns() // 1_000_000
    with (job / "output").open("rb") as output:
        captured = output.read(1024 * 1024 + 1)
    result = {"output": captured[:1024 * 1024].decode(errors="replace"), "exitCode": code, "truncated": len(captured) > 1024 * 1024}
    return ("CANCELLED" if stopped and (job / "cancel").exists() else "FAILED" if stopped or code != 0 else "SUCCEEDED"), result


def pulse(job):
    try:
        atomic(job / "heartbeat.json", {"observedAt": time.time_ns() // 1_000_000})
    except OSError:
        # A missing heartbeat changes observer confidence, not the running tool's outcome.
        pass


def read_result(job):
    try:
        with (job / "result.json").open() as source:
            result = json.load(source)
            return result if "outputSize" in result else {}
    except FileNotFoundError:
        return {}


def runner(root, execution):
    job = job_path(root, execution)
    # Only the runner consuming this durable permit can perform the external effect.
    try:
        (job / "prepared").rename(job / "started")
    except FileNotFoundError:
        return
    sync_directory(job)
    atomic(job / "owner.json", {"pid": os.getpid(), "identity": identity(os.getpid()), "pidNamespace": process_namespace()})
    pulse(job)
    request = json.loads((job / "request.json").read_text())
    timing = {}
    try:
        if (job / "cancel").exists():
            state = "CANCELLED"
            result = ({"error": "cancelled", "message": "Cancelled before export"} if request["tool"] == "artifact.publish"
                      else {"path": request["arguments"].get("path"), "error": "cancelled"} if request["tool"].startswith("fs.")
                      else {"output": "Cancelled before execution", "exitCode": -1, "truncated": False})
        else:
            state, result = perform(root, job, request, timing)
    except Exception as error:
        state = "FAILED"
        if request["tool"] == "artifact.publish":
            result = {"error": "artifact_export_failed", "message": str(error)}
        elif request["tool"].startswith("fs."):
            result = {"path": request["arguments"].get("path"), "error": str(error), "content": None}
        else:
            result = {"output": str(error), "exitCode": -1, "truncated": False}
    output = job / "output"
    atomic(job / "result.json", {"state": state, "result": result, "outputSize": output.stat().st_size if output.exists() else 0, **timing})


def output_page(job, request, final):
    offset = request["offset"]
    if not isinstance(offset, int) or isinstance(offset, bool) or offset < 0:
        raise ValueError("Invalid output cursor")
    terminal = bool(final)
    output = job / "output"
    available = output.stat().st_size if output.exists() else 0
    size = max(offset, available, final.get("outputSize", available))
    page = {"offset": offset, "nextOffset": offset, "data": "", "size": size, "terminal": terminal, "gap": None}
    limit = 16 * 1024 * 1024
    if terminal and (available < size or offset >= limit) and size > offset:
        page.update(nextOffset=size, gap="output_limit" if offset >= limit else "source_unavailable")
        return page
    if available < offset:
        if terminal:
            page.update(gap="source_truncated")
        return page
    if offset >= limit or available == offset:
        return page
    with output.open("rb") as source:
        source.seek(offset)
        content = source.read(min(16 * 1024, limit - offset))
    # Hold incomplete UTF-8 tails until the next read. Raw bytes remain in the private source journal.
    decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
    decoder.decode(content, final=terminal and offset + len(content) == size)
    buffered = len(decoder.getstate()[0])
    if buffered:
        content = content[:-buffered]
    page.update(nextOffset=offset + len(content), data=base64.b64encode(content).decode())
    return page


def prepare(job, request):
    if job.exists():
        return
    job.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(dir=job.parent, prefix=".prepare-"))
    try:
        atomic(staging / "request.json", {key: request[key] for key in ("tool", "arguments", "execution")})
        (staging / "prepared").touch()
        sync_directory(staging)
        try:
            staging.rename(job)
        except OSError as error:
            if error.errno not in (errno.EEXIST, errno.ENOTEMPTY):
                raise
        sync_directory(job.parent)
    finally:
        if staging.exists():
            shutil.rmtree(staging)


def launch(root, job, request):
    if not (job / "prepared").exists():
        return
    code = base64.b64encode(gzip.compress(Path(__file__).read_bytes())).decode() if "__file__" in globals() else request["program"]
    command = ["python3", "-c", "import base64,gzip;exec(gzip.decompress(base64.b64decode('" + code + "')))", "run", str(root), request["execution"]]
    process = subprocess.Popen(command, cwd=root, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    atomic(job / "launcher.json", {"pid": process.pid, "identity": identity(process.pid), "pidNamespace": process_namespace()})


def control(request):
    root = Path.cwd().resolve()
    execution = request["execution"]
    job = job_path(root, execution)
    action = request["operation"]
    if action in ("prepare", "start"):
        prepare(job, request)
    if not job.exists():
        return {"state": "NOT_FOUND"}
    original = job / "request.json"
    if not original.exists():
        return {"state": "UNKNOWN", "error": "Incomplete original admission"}
    saved = json.loads(original.read_text())
    if saved["tool"] != request["tool"] or saved["arguments"] != request["arguments"]:
        raise ValueError("Stable execution ID reused for different content")
    if action == "prepare":
        return {"handle": execution}
    if action == "cancel":
        (job / "cancel").touch()
        sync_directory(job)
    if action in ("start", "recover", "cancel"):
        launch(root, job, request)
    if action == "start":
        return {"handle": execution}
    final = read_result(job)
    if action == "output":
        return output_page(job, request, final)
    if final:
        return {**final, "outputPage": output_page(job, request, final)} if action == "observe" else final
    response = ({"state": "PENDING"} if (job / "prepared").exists()
                else observe_runner(job, request.get("diagnostics")))
    if action == "observe":
        response["outputPage"] = output_page(job, request, {})
    return response


def observe_runner(job, diagnostics):
    observer_namespace = process_namespace()
    runner_namespace = None
    for name in ("owner.json", "launcher.json"):
        try:
            identity_record = json.loads((job / name).read_text())
        except FileNotFoundError:
            continue
        owner_namespace = identity_record.get("pidNamespace")
        if owner_namespace == observer_namespace and alive(identity_record):
            return {"state": "RUNNING"}
        runner_namespace = runner_namespace or owner_namespace
    if runner_namespace and runner_namespace != observer_namespace:
        try:
            age = time.time_ns() // 1_000_000 - json.loads((job / "heartbeat.json").read_text())["observedAt"]
            if -2000 <= age <= 8000:
                return {"state": "RUNNING"}
        except FileNotFoundError:
            pass
    # Without a fresh observation, never reuse UNKNOWN as permission to start again.
    response = {"state": "UNKNOWN"}
    if diagnostics:
        response["runnerPidNamespace"] = runner_namespace
        response["observerPidNamespace"] = observer_namespace
    return response


if len(sys.argv) > 1 and sys.argv[1] == "run":
    runner(Path(sys.argv[2]), sys.argv[3])
else:
    try:
        print(json.dumps(control(json.loads(base64.b64decode(sys.argv[1] if len(sys.argv) > 1 else sys.stdin.read())))))
    except Exception as error:
        print(json.dumps({"state": "UNKNOWN", "error": str(error)}))
