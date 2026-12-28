"""Check the comparison of two Prometheus expositions on small texts."""

import runpy
import subprocess
import sys
from pathlib import Path

SCRIPT = Path(__file__).parents[1] / "metrics_exposition.py"
PROFILES = ("basic", "advanced", "soak")
TEXT = """# HELP http_open Open connections.
# TYPE http_open gauge
http_open{address="127.0.0.1:4711",uri="http"} 3.0
# TYPE calls_total counter
calls_total{function="a",path="sync"} 20.0
"""


def compare(tmp_path, before, after, *options):
    for profile in PROFILES:
        (tmp_path / f"before-{profile}.prom").write_text(before)
        (tmp_path / f"after-{profile}.prom").write_text(after)
    return subprocess.run(
        [sys.executable, str(SCRIPT), "diff", str(tmp_path), "before", "after", *options],
        capture_output=True, text=True, check=False)


def test_values_ports_and_label_order_do_not_count(tmp_path):
    after = (TEXT.replace("4711", "5822").replace(" 20.0", " 21.0")
             .replace('function="a",path="sync"', 'path="sync",function="a"'))
    result = compare(tmp_path, TEXT, after)
    assert result.returncode == 0, result.stdout


def test_run_directories_and_object_ids_do_not_count_but_status_codes_do(tmp_path):
    before = TEXT + 'disk{path="/tmp/one/."} 1\nused{id="783705240"} 1\nanswers{status="200"} 1\n'
    after = before.replace("/tmp/one", "/srv/two").replace("783705240", "251458170")
    assert compare(tmp_path, before, after).returncode == 0
    result = compare(tmp_path, before, after.replace('"200"', '"404"'))
    assert 'basic + answers{status="404"}' in result.stdout


def test_a_new_and_a_missing_series_are_listed(tmp_path):
    after = TEXT.replace('path="sync"', 'path="async"')
    result = compare(tmp_path, TEXT, after)
    assert result.returncode == 1
    assert 'basic - calls_total{function="a",path="sync"}' in result.stdout
    assert 'soak + calls_total{function="a",path="async"}' in result.stdout


def test_a_changed_type_is_listed(tmp_path):
    result = compare(tmp_path, TEXT, TEXT.replace("calls_total counter", "calls_total gauge"))
    assert result.returncode == 1
    assert "advanced ~ calls_total counter -> gauge" in result.stdout


def test_an_ignored_family_does_not_count(tmp_path):
    after = TEXT + "# TYPE jvm_threads gauge\njvm_threads 4.0\n"
    assert compare(tmp_path, TEXT, after).returncode == 1
    assert compare(tmp_path, TEXT, after, "--ignore", "jvm_").returncode == 0


def test_escaped_label_values_stay_whole():
    series = runpy.run_path(str(SCRIPT))["parse"]('x{b="1,\\"2\\"",a="}"} 1\n')[1]
    assert series == {'x{a="}",b="1,\\"2\\""}'}


def test_a_capture_starts_without_what_the_same_label_left_behind(tmp_path):
    for profile in PROFILES:
        (tmp_path / f"new-{profile}.prom").write_text(TEXT)
        catalog = tmp_path / f"new-{profile}/build/nanofaas/functions.json"
        catalog.parent.mkdir(parents=True)
        catalog.write_text("{}")
    result = subprocess.run(
        [sys.executable, str(SCRIPT), "capture", str(tmp_path), "new", "--", "false"],
        capture_output=True, text=True, check=False)
    assert "control plane exited with 1" in result.stderr
    assert not list(tmp_path.glob("*.prom")), "a failed capture must not leave an older one to compare"
    assert not list(tmp_path.glob("**/functions.json"))
