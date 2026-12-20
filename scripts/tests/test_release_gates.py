"""The release gate must reject failed, skipped and cancelled required jobs."""
from pathlib import Path
import json
import os
import re
import subprocess

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]


def workflow():
    return yaml.safe_load((ROOT / '.github/workflows/gitops.yml').read_text())


def test_jvm_cluster_runs_in_parallel_and_blocks_release():
    jobs = workflow()['jobs']
    cluster = jobs['test-jvm-cluster']
    assert cluster['needs'] == jobs['test-java']['needs'] == 'plan'
    assert 'test-jvm-cluster' in jobs['release-gate']['needs']
    assert all('test-one-shot-ci.sh' not in step.get('run', '') and
               'one-shot-local-jvm.yaml' not in step.get('run', '') for step in jobs['test-java']['steps'])


def test_pinned_one_shot_workload():
    jobs = workflow()["jobs"]
    revisions = set()
    for job in ("test-java", "test-jvm-cluster", "test-native-artifact"):
        steps = jobs[job]["steps"]
        checkouts = [(i, s["with"]) for i, s in enumerate(steps)
                     if s.get("with", {}).get("repository") == "Nanofaas/nanofaas-functions"]
        assert len(checkouts) == 1, f"{job} must use the external functions catalog"
        checkout, source = checkouts[0]
        assert re.fullmatch(r"[a-f0-9]{40}", source["ref"])
        revisions.add(source["ref"])
        assert source["submodules"] is True
        assert source["persist-credentials"] is False
        root = Path(source["path"])
        prepare = next(i for i, s in enumerate(steps)
                       if "scripts/prepare.py one-shot-workload/rust" in s.get("run", ""))
        assert Path(steps[prepare]["working-directory"]) == root
        host = job == "test-java"
        build = next(i for i, s in enumerate(steps) if
                     ("NANOFAAS_ONE_SHOT_WORKLOAD_BINARY=" if host else "docker build") in s.get("run", ""))
        commands = [step.get("run", "").strip() for step in steps]
        if host:
            consumer = next(i for i, cmd in enumerate(commands) if "./gradlew test " in cmd)
        else:
            mode = "jvm" if job == "test-jvm-cluster" else "native"
            runner = f"bash scripts/test-one-shot-ci.sh {mode}"
            consumer = commands.index(f"{runner} minimal")
            queued = commands.index(f"{runner} sync-queue")
            assert consumer < queued
            assert any(step.get("if") == "always()" and
                       step.get("with", {}).get("path") == f".gradle/one-shot-ci/{mode}/" and
                       step["with"].get("include-hidden-files") is True
                       for step in steps[queued + 1:])
        assert checkout < prepare < build < consumer
        assert Path(steps[build]["working-directory"]) == root / "functions/one-shot-workload/rust"
        command = steps[build]["run"]
        if host:
            assert "cargo --config .nanofaas/config.toml build --locked --offline --release" in command
            assert "GITHUB_ENV" in command
        else:
            assert "docker build -t nanofaas-one-shot-workload ." in command
        assert all("functions/rust/one-shot-workload" not in s.get("run", "") for s in steps)
    assert len(revisions) == 1


def test_required_tool_suites_are_scheduled():
    jobs = workflow()['jobs']
    commands = '\n'.join(step.get('run', '') for job in jobs.values() for step in job['steps'])
    assert 'pytest scripts/tests' in commands
    assert 'nanofaasLegacyCatalog' not in commands
    assert './gradlew releaseChecks -PcontrolPlaneModules=all' in commands


@pytest.mark.parametrize('result', ['success', 'failure', 'cancelled', 'skipped'])
def test_aggregate_gate_rejects_unsuccessful_jobs(result):
    jobs = workflow()['jobs']
    gate = jobs['release-gate']
    assert gate['if'] == '${{ always() }}'
    assert set(gate['needs']) == set(jobs) - {'release-gate'}
    outcomes = {name: {'result': 'success'} for name in gate['needs']}
    outcomes['test-jvm-cluster']['result'] = result
    step = gate['steps'][0]
    env = dict(os.environ, JOB_RESULTS=json.dumps(outcomes), SCOPE='full', NATIVE='true')
    completed = subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']], env=env, capture_output=True)
    assert (completed.returncode == 0) == (result == 'success'), completed.stderr.decode()


def test_app_test_scope_skips_only_unrelated_jobs():
    jobs = workflow()['jobs']
    gate = jobs['release-gate']
    step = gate['steps'][0]
    assert 'needs.plan.outputs.scope' in step['env']['SCOPE']
    assert 'scope' in jobs['plan']['outputs']
    assert "needs.plan.outputs.scope" in jobs['test-java']['if']
    steps = jobs['test-java']['steps']
    assert any(':control-plane:test -PcontrolPlaneModules=all' in s.get('run', '')
               and "== 'app'" in s.get('if', '') for s in steps)
    assert not next(s for s in steps if s.get('name') == 'Run Core-Only Tests').get('if')
    expected = {}
    for name in gate['needs']:
        required = name in ('plan', 'test-java')
        expected[name] = {'result': 'success' if required else 'skipped'}
        if not required:
            assert jobs[name]['needs'] == 'plan'
            if name != "test-native-artifact":
                assert "needs.plan.outputs.scope" in jobs[name]['if']

    def check(results, scope='app'):
        env = dict(os.environ, JOB_RESULTS=json.dumps(results), SCOPE=scope, NATIVE='false')
        return subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']],
                              env=env, capture_output=True).returncode == 0

    assert check(expected)
    assert not check(expected, '')
    docs = {**expected, 'test-java': {'result': 'skipped'}}
    for mode in ('docs', 'reused'):
        assert check(docs, mode)
        assert not check(expected, mode)
    assert check(expected, 'module-tests')
    assert check(expected, 'queue-tests')
    for provider in ("Async", "Sync"):
        task = next(s for s in steps if s.get("name") == f"Run {provider}-Queue Concurrency Tests")
        assert "== 'queue-tests'" in task["if"]
    for job in ("static-analysis", "test-jvm-cluster"):
        assert "== 'modules'" in jobs[job]["if"] and "queue-tests" not in jobs[job]["if"]
    modules = {**expected, 'test-jvm-cluster': {'result': 'success'},
               'static-analysis': {'result': 'success'}}
    assert check(modules, 'modules')
    assert not check(expected, 'modules')
    for name in ('plan', 'test-java'):
        assert not check({k: v for k, v in expected.items() if k != name})
        for result in ('cancelled', 'failure', 'skipped'):
            assert not check({**expected, name: {'result': result}})
    assert not check({**expected, 'test-tools': {'result': 'failure'}})
    assert not check({k: v for k, v in expected.items() if k != 'test-tools'}, 'full')


def test_native_gate_prepares_pinned_dependencies_and_checks_http_errors():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-native-artifact']['steps'])
    assert 'bootstrap-containerd-dependencies.sh' in commands
    assert 'assert-native-api-errors.py' in commands
    assert 'nativeControlPlaneModules' in commands and 'nativeCompile -PcontrolPlaneModules=all' not in commands


@pytest.mark.parametrize("selection,verify,release,tag,ok", [
    ("[]", "skipped", "skipped", False, True),
    ('["queues"]', "success", "skipped", False, True),
    ('["queues"]', "skipped", "skipped", False, False),
    ('["queues"]', "cancelled", "skipped", False, False),
    ('["queues"]', "failure", "skipped", False, False),
    ('["queues"]', "success", "success", True, True),
    ('["queues"]', "success", "skipped", True, False),
    ("[]", "skipped", "success", True, False),
    ("", "skipped", "skipped", False, False),
])
def test_composition_gate_requires_selected_jobs(selection, verify, release, tag, ok):
    jobs = yaml.safe_load((ROOT / ".github/workflows/selected-java-modules.yml").read_text())["jobs"]
    gate = jobs["composition-gate"]
    assert gate["if"] == "${{ always() }}"
    assert set(gate["needs"]) == set(jobs) - {"composition-gate"}
    env = dict(os.environ, PLAN="success", SELECTION=selection, VERIFY=verify,
               RELEASE=release, GITHUB_REF="refs/tags/v1" if tag else "refs/pull/42/merge")
    command = gate["steps"][0]["run"]
    result = subprocess.run(["bash", "-euo", "pipefail", "-c", command], env=env, capture_output=True)
    assert (result.returncode == 0) == ok, result.stderr.decode()


def test_core_only_gate_includes_configured_http_calibration():
    steps = workflow()['jobs']['test-java']['steps']
    core = next(step['run'] for step in steps if step.get('name') == 'Run Core-Only Tests')
    assert '*P07ConfiguredHttpCalibrationTest' in core


def test_async_governor_composition_is_scheduled():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-java']['steps'])
    assert ':control-plane-modules:concurrency-control:test -PcontrolPlaneModules=async-queue,concurrency-control,forecasting,runtime-config' in commands


@pytest.mark.parametrize('native', ['true', 'false'])
@pytest.mark.parametrize('outcome', ['skipped', 'success', 'failure', 'cancelled'])
def test_native_gate_matches_trigger(native, outcome):
    jobs = workflow()['jobs']
    step = jobs['release-gate']['steps'][0]
    assert 'workflow_dispatch' in workflow()[True]
    assert 'workflow_dispatch' in jobs['test-native-artifact']['if']
    assert "startsWith(github.ref, 'refs/tags/')" in jobs['test-native-artifact']['if']
    assert step['env']['NATIVE'] == '${{ ' + jobs['test-native-artifact']['if'] + ' }}'
    results = {name: {'result': 'success'} for name in jobs['release-gate']['needs']}
    results['test-native-artifact']['result'] = outcome
    env = dict(os.environ, JOB_RESULTS=json.dumps(results), SCOPE='full', NATIVE=native)
    run = subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']], env=env, capture_output=True)
    assert (run.returncode == 0) == (outcome == ('success' if native == 'true' else 'skipped'))
