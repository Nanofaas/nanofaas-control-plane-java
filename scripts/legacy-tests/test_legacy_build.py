"""Commands still used by NanoLab with a monorepo checkout."""
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[2]


def test_explicit_legacy_tasks():
    tasks = [":functions:java:word-stats:bootJar", ":services:java:warm-echo:bootJar"]
    output = subprocess.check_output(["./gradlew", "--console=plain", "--dry-run", *tasks],
                                     cwd=ROOT, text=True)
    for task in tasks:
        assert task in output
