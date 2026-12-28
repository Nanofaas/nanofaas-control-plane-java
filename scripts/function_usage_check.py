#!/usr/bin/env python3
"""Check the CPU and memory a control plane reports for a function against its cgroup.

function_usage_check.py [--image IMAGE] [--runtime docker] -- CONTROL_PLANE_COMMAND...

Starts the control plane, deploys a function that burns a known share of a CPU and holds memory
and file cache, and compares GET /v1/metrics with the files of the cgroup (version 2), read at
the same moments. Then it changes the CPU limit and expects configurationChanged. It takes about
a minute. The control plane command carries the settings of its provider.

The function itself serves the files of its cgroup: a process started with "docker exec" would
count in them. --runtime is the command that finds the container and its port.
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
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from metrics_exposition import call, expect, free_port, wait_until_ready  # noqa: E402

TICK = 15
STEADY_ROWS = 2
CPU_TOLERANCE, MEMORY_TOLERANCE = 0.05, 0.10
NAME = f"usage-check-{os.getpid()}"  # two checks may share a Docker
CPU, MEMORY, MEASURED = ("function_cpu_seconds_total", "function_memory_working_set_bytes",
                         "function_replicas_measured")
KEPT = (CPU, MEMORY, MEASURED, "function_cpu_limit_cores", "function_success_total")

# Holds 40 MiB, reads a 60 MiB file so that its cache counts as used, and burns 50 ms for each call.
FUNCTION = """
import json, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
held = bytearray(b'x' * (40 << 20))
with open('/tmp/cached', 'wb') as f: f.write(b'x' * (60 << 20))
open('/tmp/cached', 'rb').read()
class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def answer(self, body):
        self.send_response(200)
        self.send_header('content-type', 'application/json')
        self.send_header('content-length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_GET(self):
        read = lambda name: open('/sys/fs/cgroup/' + name, 'rb').read()
        self.answer(read('cpu.stat') + read('memory.stat') + b'current ' + read('memory.current'))
    def do_POST(self):
        self.rfile.read(int(self.headers.get('content-length') or 0))
        end = time.thread_time() + 0.05
        while time.thread_time() < end: pass
        self.answer(b'{"ok":true}')
    def log_message(self, *_): pass
ThreadingHTTPServer(('', 8080), H).serve_forever()
"""


def cgroup(url: str) -> tuple[float, int]:
    """CPU seconds and bytes in use without the file cache the kernel can drop."""
    values = dict(line.split(" ", 1) for line in expect(200, url).splitlines())
    return int(values["usage_usec"]) / 1e6, int(values["current"]) - int(values["inactive_file"])


def function_url(runtime: str) -> str:
    def ask(*command: str) -> str:
        return subprocess.run([runtime, *command], check=True, stdout=subprocess.PIPE, text=True).stdout.strip()

    return f"http://{ask('port', ask('ps', '-q', '--filter', f'name={NAME}'), '8080').splitlines()[0]}/"


def compare(rows: list[dict], names: list[str], truth: dict[int, tuple[float, int]]) -> list[str]:
    """What differs too much between the rows and the cgroup, which is listed by second."""
    wrong = []
    for row in rows:
        start, end = (int(datetime.fromisoformat(row[side]).timestamp()) for side in ("from", "to"))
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


def sleep_until(second: int) -> None:
    time.sleep(max(0.0, second - time.time()))


def check(args: argparse.Namespace, api: str, management: str) -> list[str]:
    functions = f"{api}/v1/functions"
    expect(201, functions, {
        "name": NAME, "image": args.image, "command": ["python", "-c", FUNCTION], "executionMode": "DEPLOYMENT",
        "concurrency": 2, "queueSize": 50, "timeoutMs": 10000,
        "resources": {"limits": {"cpu": 1, "memoryMiB": 256}},
        "scalingConfig": {"strategy": "NONE", "minReplicas": 1, "maxReplicas": 1}})
    stop = threading.Event()

    def load() -> None:
        while not stop.is_set():
            call(f"{functions}/{NAME}:invoke", {"input": {}})
            stop.wait(0.1)

    caller = threading.Thread(target=load, daemon=True)
    caller.start()
    url = function_url(args.runtime)
    truth = {}
    first = (int(time.time()) // TICK + 1) * TICK
    try:
        for index in range(STEADY_ROWS + 1):
            sleep_until(first + index * TICK)
            truth[first + index * TICK] = cgroup(url)
        changed = max(truth) + TICK
        sleep_until(changed - TICK // 2)
        request = urllib.request.Request(f"{functions}/{NAME}/resources", b'{"limits":{"cpu":2}}',
                                         {"content-type": "application/json"}, method="PUT")
        urllib.request.urlopen(request, timeout=30).close()
        sleep_until(changed + 5)  # the reading itself may take four seconds
    finally:
        stop.set()
        caller.join(15)
    query = urllib.parse.urlencode([*(("name", name) for name in KEPT), ("function", NAME)])
    answer = json.loads(expect(200, f"{api}/v1/metrics?{query}"))
    rows, names = answer["rows"], answer["names"]
    print(json.dumps(rows[-1]))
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


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--image", default="python:3.12-alpine")
    parser.add_argument("--runtime", default="docker")
    parser.add_argument("command", nargs="+")
    args = parser.parse_args()
    api, management = free_port(), free_port()
    with tempfile.TemporaryDirectory() as directory:
        environment = dict(os.environ, SERVER_PORT=str(api), MANAGEMENT_SERVER_PORT=str(management),
                           NANOFAAS_METRICS_KEEP=",".join(KEPT),
                           NANOFAAS_REGISTRY_PATH=f"{directory}/functions.json")
        log_path = Path(directory) / "server.log"
        with log_path.open("w") as log:
            process = subprocess.Popen(args.command, cwd=directory, env=environment, stdout=log, stderr=log)
            urls = f"http://127.0.0.1:{api}", f"http://127.0.0.1:{management}"
            try:
                wait_until_ready(process, urls[1])
                try:
                    wrong = check(args, *urls)
                    if wrong:
                        print("".join(line for line in log_path.read_text().splitlines(True) if "metrics" in line))
                finally:
                    request = urllib.request.Request(f"{urls[0]}/v1/functions/{NAME}", method="DELETE")
                    urllib.request.urlopen(request, timeout=30).close()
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
    for item in wrong:
        print(f"WRONG {item}")
    print("function usage: " + ("wrong" if wrong else "ok"))
    return int(bool(wrong))


if __name__ == "__main__":
    sys.exit(main())
