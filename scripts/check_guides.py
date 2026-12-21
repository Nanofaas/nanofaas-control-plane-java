"""Check maintained entry points without network access or a Gradle build."""
from pathlib import Path
import re
import subprocess
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[1]
GUIDES = [ROOT / "deploy/helm/nanofaas/README.md",
          ROOT / "docs/architecture/module-boundaries-and-layout.md",
          ROOT / "docs/slo.md", ROOT / "docs/example-function.md",
          ROOT / "README.md", ROOT / "docs/README.md", ROOT / "docs/control-plane.md",
          ROOT / "docs/compatibility.md", ROOT / "docs/tutorial-function.md",
          ROOT / "docs/testing.md", ROOT / "docs/quickstart.md", ROOT / "docs/operations/upgrade.md"]


def check():
    failures = []
    for guide in GUIDES:
        if not guide.is_file():
            failures.append(f"missing guide: {guide.relative_to(ROOT)}")
            continue
        content = guide.read_text(encoding="utf-8")
        if "packages/nanolab/scenarios-v2" in content:
            failures.append(f"{guide.name}: use packaged NanoLab preset names")
        if "./nanolab.sh plan " in content and "NANOFAAS_FUNCTIONS_ROOT" not in content:
            failures.append(f"{guide.name}: specify the standalone functions catalog")
        for block in re.finditer(r"^```(?:bash|sh)\n(.*?)^```", content, re.MULTILINE | re.DOTALL):
            for chart in re.findall(r"^helm (?:install|upgrade --install) nanofaas (\S+)", block[1], re.MULTILINE):
                if chart.startswith(("helm/", "deploy/")) and not (ROOT / chart / "Chart.yaml").is_file():
                    failures.append(f"{guide.relative_to(ROOT)}: missing chart {chart}")
            result = subprocess.run(["bash", "-n"], input=block[1], text=True, capture_output=True)
            if result.returncode:
                line_no = content.count("\n", 0, block.start()) + 1
                failures.append(f"{guide.relative_to(ROOT)}:{line_no}: {result.stderr.strip()}")
        fenced = False
        for line_no, line in enumerate(content.splitlines(), 1):
            if line.lstrip().startswith("```"):
                fenced = not fenced
            if fenced:
                continue
            for link in re.findall(r"\]\(([^)\s]+)\)", line):
                url = urlsplit(link)
                if url.scheme or url.netloc or not url.path:
                    continue
                path = (guide.parent / unquote(url.path)).resolve()
                if not path.is_relative_to(ROOT) or not path.exists():
                    failures.append(f"{guide.relative_to(ROOT)}:{line_no}: {link}")
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    table = readme.split("### Modules\n", 1)[1].split("\n\nSelect", 1)[0]
    documented = re.findall(r"^\| `([^`]+)` \|", table, re.MULTILINE)
    modules = []
    for descriptor in (ROOT / "platform/modules").rglob("module.properties"):
        if "build" not in descriptor.relative_to(ROOT).parts:
            modules.extend(re.findall(r"^id=(.+)$", descriptor.read_text(encoding="utf-8"), re.MULTILINE))
    if sorted(modules) != sorted(documented):
        failures.append(f"README module table differs from descriptors: {documented} vs {modules}")
    return failures


if __name__ == "__main__":
    errors = check()
    if errors:
        raise SystemExit("\n".join(errors))
