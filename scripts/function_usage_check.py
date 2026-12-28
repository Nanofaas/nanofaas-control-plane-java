#!/usr/bin/env python3
"""Check the CPU and memory a control plane reports for a function against its cgroup.

function_usage_check.py [--image IMAGE] -- CONTROL_PLANE_COMMAND...
function_usage_check.py [--image IMAGE] --running API_URL MANAGEMENT_URL

Starts the control plane, deploys a function that burns a known share of a CPU and holds memory
and file cache, and compares GET /v1/metrics with the files of the cgroup (version 2), read at
the same moments. Then it changes the CPU limit and expects configurationChanged. It takes one or
two minutes. The control plane command carries the settings of its provider; one that already runs,
such as in a pod, needs NANOFAAS_METRICS_KEEP with the names in KEPT.

The function itself answers with the files of its cgroup, so this works with every provider and
nothing else runs in the container. The containers of the Rust control plane on containerd do not
see those files: there this program reads them, and must run where the control plane does.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterator
from contextlib import contextmanager, nullcontext
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from metrics_exposition import call, expect, free_port, wait_until_ready  # noqa: E402

TICK = 15
STEADY_ROWS = 2
ROWS_WITHIN = 60  # a kubelet measures every 20 seconds at worst: a row and a new container wait for it
CPU_TOLERANCE, MEMORY_TOLERANCE = 0.05, 0.10
NAME = f"usage-check-{os.getpid()}"  # two checks may share a Docker
CPU, MEMORY, MEASURED = ("function_cpu_seconds_total", "function_memory_working_set_bytes",
                         "function_replicas_measured")
KEPT = (CPU, MEMORY, MEASURED, "function_cpu_limit_cores", "function_success_total")

FILES = "cpu.stat", "memory.stat", "memory.current"

# Holds 40 MiB, reads a 60 MiB file so that its cache counts as used, and burns 50 ms for each call.
FUNCTION = """
import json, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
held = bytearray(b'x' * (40 << 20))
with open('/tmp/cached', 'wb') as f: f.write(b'x' * (60 << 20))
open('/tmp/cached', 'rb').read()
path = open('/proc/self/cgroup').read().strip().split('::')[1]
class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def answer(self, body):
        self.send_response(200)
        self.send_header('content-type', 'application/json')
        self.send_header('content-length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_GET(self):
        self.answer(b'{}')
    def do_POST(self):
        self.rfile.read(int(self.headers.get('content-length') or 0))
        try:
            files = {name: open(f'/sys/fs/cgroup{path}/{name}').read() for name in FILES}
        except FileNotFoundError: files = {'path': path}
        end = time.thread_time() + 0.05
        while time.thread_time() < end: pass
        self.answer(json.dumps(files).encode())
    def log_message(self, *_): pass
ThreadingHTTPServer(('', 8080), H).serve_forever()
""".replace("FILES", repr(FILES))


def cgroup(files: dict[str, str], root: Path = Path("/sys/fs/cgroup")) -> tuple[float, int]:
    """CPU seconds and bytes in use without the file cache the kernel can drop.

    A container that does not see its cgroup gives the path, for this process to read it."""
    if "path" in files:
        own = root / files["path"].lstrip("/")
        files = {name: (own / name).read_text() for name in FILES}
    values = dict(line.split(" ", 1) for name in ("cpu.stat", "memory.stat") for line in files[name].splitlines())
    return int(values["usage_usec"]) / 1e6, int(files["memory.current"]) - int(values["inactive_file"])


def compare(rows: list[dict], names: list[str], truth: dict[int, tuple[float, int]]) -> list[str]:
    """What differs too much between the rows and the cgroup, which is listed by second."""
    wrong = []
    for row in rows:
        start, end = seconds(row["from"]), seconds(row["to"])
        if start not in truth or end not in truth:
            continue
        values = dict(zip(names, row["values"], strict=True))
        burnt, held = truth[end][0] - truth[start][0], truth[end][1]
        for name, expected, tolerance in ((CPU, burnt, CPU_TOLERANCE), (MEMORY, held, MEMORY_TOLERANCE)):
            value = values[name]
            print(f"{row['from']} {name}: reported {value}, cgroup {expected:.6g}")
            if value is None or abs(value - expected) > tolerance * expected:
                wrong.append(f"{row['from']} {name}: reported {value}, cgroup {expected}")
    return wrong


def seconds(moment: str) -> int:
    return int(datetime.fromisoformat(moment).timestamp())


def sleep_until(second: int) -> None:
    time.sleep(max(0.0, second - time.time()))


def check(args: argparse.Namespace, api: str, management: str) -> list[str]:
    functions = f"{api}/v1/functions"
    expect(201, functions, {
        "name": NAME, "image": args.image, "command": ["python", "-c", FUNCTION], "executionMode": "DEPLOYMENT",
        "concurrency": 2, "queueSize": 50, "timeoutMs": 10000,
        "resources": {"limits": {"cpu": 1, "memoryMiB": 256}},
        "scalingConfig": {"strategy": "NONE", "minReplicas": 1, "maxReplicas": 1}},
        timeout=180)  # it may pull the image
    stop = threading.Event()

    invocation = f"{functions}/{NAME}:invoke", {"input": {}}

    def load() -> None:
        while not stop.is_set():
            call(*invocation)
            stop.wait(0.1)

    caller = threading.Thread(target=load, daemon=True)
    caller.start()
    truth = {}
    query = urllib.parse.urlencode([*(("name", name) for name in KEPT), ("function", NAME)])

    def rows_when(ready: Callable[[dict, dict], bool], deadline: float) -> tuple[list[dict], list[str]]:
        while True:
            status, text = call(f"{api}/v1/metrics?{query}")  # 404 before the first reading
            if status == 200:
                rows, names = (json.loads(text)[key] for key in ("rows", "names"))
                if rows and ready(rows[-1], dict(zip(names, rows[-1]["values"], strict=True))):
                    return rows, names
            if time.time() > deadline:
                raise RuntimeError(f"not in {ROWS_WITHIN} seconds: {status} {text[-300:]}")
            time.sleep(1)

    try:
        rows_when(lambda _, values: values[MEMORY] is not None, time.time() + ROWS_WITHIN)
        first = (int(time.time()) // TICK + 1) * TICK
        for index in range(STEADY_ROWS + 1):
            sleep_until(first + index * TICK)
            truth[first + index * TICK] = cgroup(json.loads(expect(200, *invocation))["output"])
        changed = max(truth) + TICK
        sleep_until(changed - TICK // 2)
        request = urllib.request.Request(f"{functions}/{NAME}/resources", b'{"limits":{"cpu":2}}',
                                         {"content-type": "application/json"}, method="PUT")
        urllib.request.urlopen(request, timeout=30).close()
        rows, names = rows_when(lambda row, _: seconds(row["to"]) >= changed, changed + ROWS_WITHIN)
        print(f"the last row came {time.time() - changed:.0f} seconds after its end: {json.dumps(rows[-1])}")
    finally:
        stop.set()
        caller.join(15)
    wrong = compare(rows, names, truth)
    if len(rows) < STEADY_ROWS + 1:
        wrong.append(f"{len(rows)} rows, expected at least {STEADY_ROWS + 1}")
    if [row["configurationChanged"] for row in rows[-2:]] != [False, True]:
        wrong.append("only the last row should say that the configuration changed")
    last = dict(zip(names, rows[-1]["values"], strict=True))
    if last["function_cpu_limit_cores"] != 2 or last[MEASURED] != 1 or not last["function_success_total"]:
        wrong.append(f"unexpected last row: {last}")
    if any(name in expect(200, f"{management}/actuator/prometheus") for name in (CPU, MEMORY)):
        wrong.append("the basic profile shows the usage of functions")
    return wrong


@contextmanager
def started(command: list[str]) -> Iterator[tuple[str, str]]:
    """A control plane of its own, which prints its log when something fails."""
    api, management = free_port(), free_port()
    with tempfile.TemporaryDirectory() as directory:
        environment = dict(os.environ, SERVER_PORT=str(api), MANAGEMENT_SERVER_PORT=str(management),
                           NANOFAAS_METRICS_KEEP=",".join(KEPT),
                           NANOFAAS_REGISTRY_PATH=f"{directory}/functions.json")
        log_path = Path(directory) / "server.log"
        with log_path.open("w") as log:
            process = subprocess.Popen(command, cwd=directory, env=environment, stdout=log, stderr=log)
            try:
                wait_until_ready(process, f"http://127.0.0.1:{management}")
                yield f"http://127.0.0.1:{api}", f"http://127.0.0.1:{management}"
                print("".join(line for line in log_path.read_text().splitlines(True) if "CPU and memory" in line), end="")
            except BaseException:
                print(log_path.read_text()[-3000:], file=sys.stderr)
                raise
            finally:
                process.terminate()
                try:
                    process.wait(30)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--image", default="python:3.12-alpine")
    parser.add_argument("--running", nargs=2, metavar=("API_URL", "MANAGEMENT_URL"))
    parser.add_argument("command", nargs="*")
    args = parser.parse_args()
    if bool(args.running) == bool(args.command):
        parser.error("give either a command or --running")
    with nullcontext(args.running) if args.running else started(args.command) as (api, management):
        try:
            wrong = check(args, api, management)
        finally:
            request = urllib.request.Request(f"{api}/v1/functions/{NAME}", method="DELETE")
            urllib.request.urlopen(request, timeout=30).close()
    for item in wrong:
        print(f"WRONG {item}")
    print("function usage: " + ("wrong" if wrong else "ok"))
    return int(bool(wrong))


if __name__ == "__main__":
    sys.exit(main())
