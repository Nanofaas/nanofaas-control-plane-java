import math
import re
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]


def test_raw_manifest_io_worker_count_matches_its_cpu_limit():
    """deploy/k8s is static, so its loop count must track its own limit by the chart's rule."""
    manifest = (REPO_ROOT / "deploy" / "k8s" / "control-plane-deployment.yaml").read_text()
    cpu = re.search(r"limits:\n\s+cpu: \"?([0-9.]+m?)\"?", manifest).group(1)
    cores = float(cpu[:-1]) / 1000 if cpu.endswith("m") else float(cpu)
    expected = f"-Dreactor.netty.ioWorkerCount={max(1, math.ceil(cores))}"
    assert re.search(r"args:\n\s+- \"" + re.escape(expected) + "\"", manifest), expected
    assert re.search(r"name: JAVA_TOOL_OPTIONS\n\s+value: \"" + re.escape(expected) + "\"", manifest), expected


def test_control_plane_may_watch_endpointslices():
    """The control plane picks the pod of every invocation from the function Service's EndpointSlices."""
    import yaml

    def rules(text):
        for document in yaml.safe_load_all(text):
            if document and document.get("kind") == "Role":
                yield from document.get("rules", [])

    def grants_endpointslice_watch(text):
        return any(
            "discovery.k8s.io" in rule.get("apiGroups", [])
            and "endpointslices" in rule.get("resources", [])
            and {"get", "list", "watch"} <= set(rule.get("verbs", []))
            for rule in rules(text)
        )

    assert grants_endpointslice_watch((REPO_ROOT / "deploy" / "k8s" / "rbac.yaml").read_text())
