"""Append a JaCoCo coverage summary table to the GitHub job summary."""
import os
import xml.etree.ElementTree as ET

XML_PATH = "app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml"

if not os.path.exists(XML_PATH):
    print(f"No coverage report at {XML_PATH}; skipping summary")
    raise SystemExit(0)

root = ET.parse(XML_PATH).getroot()
rows = []
for counter in root.findall("counter"):
    covered = int(counter.get("covered"))
    missed = int(counter.get("missed"))
    total = covered + missed
    pct = 100.0 * covered / total if total else 0.0
    rows.append((counter.get("type"), covered, missed, total, pct))

lines = [
    "## Unit test coverage",
    "",
    "| Metric | Covered | Missed | Total | Coverage |",
    "|---|---:|---:|---:|---:|",
]
for ctype, covered, missed, total, pct in rows:
    lines.append(f"| {ctype} | {covered} | {missed} | {total} | {pct:.1f}% |")
lines.append("")
lines.append("Full HTML report: download the **coverage-report** artifact of this run.")

summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
if summary_file:
    with open(summary_file, "a", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

print("\n".join(lines))
