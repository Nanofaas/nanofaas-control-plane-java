import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from function_usage_check import CPU, MEMORY, cgroup, compare  # noqa: E402

NAMES = [CPU, MEMORY]


def row(cpu, memory):
    return {"from": "1970-01-01T00:00:15Z", "to": "1970-01-01T00:00:30Z", "values": [cpu, memory]}


def test_values_within_the_tolerance_pass_and_the_others_are_named():
    truth = {15: (10.0, 900), 30: (15.0, 1000)}
    assert compare([row(5.2, 1090)], NAMES, truth) == []
    assert [item.split()[1] for item in compare([row(5.3, 1110)], NAMES, truth)] == [f"{CPU}:", f"{MEMORY}:"]
    assert len(compare([row(None, None)], NAMES, truth)) == 2


def test_a_row_without_a_reading_of_the_cgroup_is_not_judged():
    assert compare([row(1, 1)], NAMES, {15: (0.0, 1)}) == []


FILES = {"cpu.stat": "usage_usec 270801\nuser_usec 5\n", "memory.current": "120909824\n",
         "memory.stat": "anon 53436416\ninactive_file 64839680\n"}


def test_the_files_of_the_cgroup_give_cpu_and_memory_without_the_file_cache():
    assert cgroup(FILES) == (0.270801, 120909824 - 64839680)


def test_a_container_that_does_not_see_its_cgroup_is_read_from_here(tmp_path):
    own = tmp_path / "pod" / "function"
    own.mkdir(parents=True)
    for name, content in FILES.items():
        (own / name).write_text(content)
    assert cgroup({"path": "/pod/function"}, tmp_path) == cgroup(FILES)
