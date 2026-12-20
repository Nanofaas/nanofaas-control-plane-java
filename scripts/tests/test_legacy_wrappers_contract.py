from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[2]


def test_scripts_lib_has_no_shell_backends() -> None:
    lib = ROOT / "scripts/lib"
    assert not [path for path in lib.glob("*") if path.name != "__pycache__"]


@pytest.mark.parametrize("path", [
    "python-runtime",
    "tooling",
    "scripts/control-plane-build.sh",
    "scripts/controlplane-tool.sh",
    "scripts/e2e.sh",
    "scripts/e2e-all.sh",
    "scripts/e2e-buildpack.sh",
    "scripts/e2e-container-local.sh",
    "scripts/e2e-k3s-junit-curl.sh",
    "scripts/e2e-k3s-helm.sh",
    "scripts/e2e-cli.sh",
    "scripts/e2e-cli-host-platform.sh",
    "scripts/e2e-cli-deploy-host.sh",
    "scripts/e2e-loadtest.sh",
    "experiments/e2e-loadtest.sh",
    "experiments/e2e-loadtest-registry.sh",
])
def test_retired_tooling_is_absent(path: str) -> None:
    assert not (ROOT / path).exists()
