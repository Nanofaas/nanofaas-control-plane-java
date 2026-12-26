"""Check CLI capability fixtures without building the distributions."""

import runpy
from pathlib import Path

import yaml


def test_replica_and_resource_operations_require_a_managed_provider():
    verifier = runpy.run_path(str(Path(__file__).parents[1] / "verify-cli-api.py"))
    documents = verifier["load_documents"]()
    verifier["verify_route_matrix"](documents)
    for recipe in ("cli-core", "cli-admin", "cli-offload"):
        spec = yaml.safe_load(verifier["capability_document"](recipe, documents))
        for path in ("/v1/functions/{name}/replicas", "/v1/functions/{name}/resources"):
            if recipe == "cli-offload":
                assert {"get", "put"} <= spec["paths"][path].keys()
            else:
                assert path not in spec["paths"]
