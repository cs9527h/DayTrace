"""Fail a verification job if JUnit evidence is missing, failing or skipped."""
import collections
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

totals = collections.Counter()
for file in sorted(Path(sys.argv[1]).rglob("TEST-*.xml")):
    for case in ET.parse(file).iter("testcase"):
        totals["total"] += 1
        status = "passed"
        if case.find("failure") is not None or case.find("error") is not None:
            status = "failed"
        elif case.find("skipped") is not None:
            status = "skipped"
            skip = case.find("skipped")
            print("Skipped", case.get("classname"), case.get("name"),
                  (skip.get("message") or skip.text or "No reason supplied by runner").splitlines()[0][:140])
        totals[status] += 1
print(" ".join(f"{key}={totals[key]}" for key in ("total", "passed", "failed", "skipped")))
if not totals["total"] or totals["failed"] or totals["skipped"]:
    raise SystemExit("Missing or incomplete test evidence")
