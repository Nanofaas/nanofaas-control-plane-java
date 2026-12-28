#!/usr/bin/env python3
"""Compare what control planes expose on /actuator/prometheus.

capture DIR LABEL -- COMMAND...
    Start COMMAND once per metrics profile, send each the same small load and save
    DIR/LABEL-PROFILE.prom. COMMAND may carry settings of its own.
diff DIR BEFORE AFTER [--ignore REGEX]
    Compare families, types and labels in every profile. Values do not count, nor do
    ports, run directories and object identities inside labels. Lists each difference
    and exits with 1 when there is one. Whether jvm_gc_concurrent_phase_time appears
    depends on when the collector runs: ignore it.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PROFILES = ("basic", "advanced", "soak")
LABEL = re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')
START_SECONDS = 120
# The control loops publish their first decision after one 5 s poll.
SETTLE_SECONDS = 6


def stable(value: str) -> str:
    """Drop what changes at every start from a label value."""
    if re.fullmatch(r"[0-9]{6,}", value):
        return "ID"
    return re.sub(r"^/.*/\.$", "DIRECTORY", re.sub(r":[0-9]+$", ":PORT", value))


def parse(text: str) -> tuple[dict[str, str], set[str]]:
    """Return the type of each family and every series, without its value."""
    types, series = {}, set()
    for line in text.splitlines():
        if line.startswith("# TYPE "):
            _, _, name, kind = line.split(" ", 3)
            types[name] = kind
        elif line and not line.startswith("#"):
            name = re.split(r"[{ ]", line, maxsplit=1)[0]
            labels = sorted(LABEL.findall(line[len(name):])) if line[len(name)] == "{" else []
            series.add(name + "{" + ",".join(
                f'{key}="{stable(value)}"' for key, value in labels) + "}")
    return types, series


def differences(before: str, after: str, ignore: str | None) -> list[str]:
    (old_types, old), (new_types, new) = parse(before), parse(after)
    found = [f"~ {name} {old_types[name]} -> {new_types[name]}"
             for name in sorted(old_types.keys() & new_types.keys())
             if old_types[name] != new_types[name]]
    found += [f"- {item}" for item in sorted(old - new)]
    found += [f"+ {item}" for item in sorted(new - old)]
    return [item for item in found if not (ignore and re.match(ignore, item[2:]))]


def diff(args: argparse.Namespace) -> int:
    failed = False
    for profile in PROFILES:
        before, after = ((args.dir / f"{label}-{profile}.prom").read_text()
                         for label in (args.before, args.after))
        found = differences(before, after, args.ignore)
        failed |= bool(found)
        print(f"{profile}: {len(parse(before)[1])} and {len(parse(after)[1])} series, "
              f"{len(found)} differences")
        for item in found:
            print(f"{profile} {item}")
    return int(failed)


class Function(BaseHTTPRequestHandler):
    def do_POST(self) -> None:  # noqa: N802
        self.rfile.read(int(self.headers.get("content-length") or 0))
        time.sleep(0.01)
        body = b'{"ok":true}'
        self.send_response(200)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_: object) -> None:
        pass


def free_port() -> int:
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def call(url: str, body: object = None, timeout: float = 10) -> tuple[int, str]:
    request = urllib.request.Request(
        url, None if body is None else json.dumps(body).encode(), {"content-type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as answer:
            return answer.status, answer.read().decode()
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode()


def expect(status: int, url: str, body: object = None, timeout: float = 10) -> str:
    actual, text = call(url, body, timeout)
    if actual != status:
        raise RuntimeError(f"{url} answered {actual}, expected {status}: {text[:300]}")
    return text


def wait_until_ready(process: subprocess.Popen, management: str) -> None:
    deadline = time.monotonic() + START_SECONDS
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"control plane exited with {process.returncode}")
        try:
            if call(f"{management}/actuator/health/readiness")[0] == 200:
                return
        except OSError:
            pass
        time.sleep(0.25)
    raise RuntimeError("control plane not ready")


def capture_profile(args: argparse.Namespace, profile: str, function_url: str) -> str:
    directory = args.dir / f"{args.label}-{profile}"
    directory.mkdir(parents=True, exist_ok=True)
    api, management = free_port(), free_port()
    environment = dict(os.environ, NANOFAAS_METRICS_PROFILE=profile, SERVER_PORT=str(api),
                       MANAGEMENT_SERVER_PORT=str(management))
    with (directory / "server.log").open("w") as log:
        process = subprocess.Popen(args.command, cwd=directory, env=environment, stdout=log, stderr=log)
        try:
            management_url = f"http://127.0.0.1:{management}"
            wait_until_ready(process, management_url)
            functions = f"http://127.0.0.1:{api}/v1/functions"
            expect(201, functions, {
                "name": "probe", "image": "none", "executionMode": "EXTERNAL",
                "endpointUrl": function_url, "concurrency": 4, "queueSize": 50, "timeoutMs": 5000})
            for index in range(20):
                expect(200, f"{functions}/probe:invoke", {"input": {"n": index}})
            for index in range(5):
                expect(202, f"{functions}/probe:enqueue", {"input": {"n": index}})
            time.sleep(SETTLE_SECONDS)
            text = expect(200, f"{management_url}/actuator/prometheus")
        finally:
            process.terminate()
            try:
                process.wait(15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
    (args.dir / f"{args.label}-{profile}.prom").write_text(text)
    return f"{profile}: {len(parse(text)[1])} series"


def capture(args: argparse.Namespace) -> int:
    args.dir = args.dir.resolve()
    for profile in PROFILES:  # an older capture would bring its functions, or pass for this one
        (args.dir / f"{args.label}-{profile}.prom").unlink(missing_ok=True)
        shutil.rmtree(args.dir / f"{args.label}-{profile}" / "build", ignore_errors=True)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Function)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        with ThreadPoolExecutor(len(PROFILES)) as pool:
            for line in pool.map(
                    lambda profile: capture_profile(
                        args, profile, f"http://127.0.0.1:{server.server_address[1]}/"), PROFILES):
                print(line)
    finally:
        server.shutdown()
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    capturing = commands.add_parser("capture")
    capturing.add_argument("dir", type=Path)
    capturing.add_argument("label")
    capturing.add_argument("command", nargs="+")
    capturing.set_defaults(run=capture)
    comparing = commands.add_parser("diff")
    comparing.add_argument("dir", type=Path)
    comparing.add_argument("before")
    comparing.add_argument("after")
    comparing.add_argument("--ignore", help="regular expression matched from the start of a name")
    comparing.set_defaults(run=diff)
    args = parser.parse_args()
    return args.run(args)


if __name__ == "__main__":
    sys.exit(main())
