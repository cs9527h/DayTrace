#!/usr/bin/env python3
"""把 Python unittest 结果写成 JUnit XML（标准库无此功能，CI 汇总需要）。

用法：
  python3 tools/ci_unittest_junit.py --start-dir server/tests \
      --top-level-dir server --junit reports/server-unittest.xml

跳过原因原样写入 <skipped message=...>，供 ci_test_summary.py 统计；
关键用例跳过由汇总脚本判失败，本脚本只如实记录。
退出码与 unittest 一致：全过 0，否则 1。
"""

import argparse
import sys
import time
import unittest
from xml.sax.saxutils import escape as xml_escape


class JUnitResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.records = []
        self._started = {}

    def startTest(self, test):
        self._started[test.id()] = time.monotonic()
        super().startTest(test)

    def _record(self, test, status, reason=""):
        elapsed = time.monotonic() - self._started.get(test.id(), time.monotonic())
        classname, _, name = test.id().rpartition(".")
        self.records.append({
            "classname": classname or test.__class__.__module__,
            "name": name or test.id(),
            "status": status, "reason": reason, "time": elapsed,
        })

    def addSuccess(self, test):
        self._record(test, "passed")
        super().addSuccess(test)

    def addFailure(self, test, err):
        self._record(test, "failed", self._exc_info_to_string(err, test))
        super().addFailure(test, err)

    def addError(self, test, err):
        self._record(test, "error", self._exc_info_to_string(err, test))
        super().addError(test, err)

    def addSkip(self, test, reason):
        self._record(test, "skipped", reason)
        super().addSkip(test, reason)

    def write_junit(self, path, suite_name):
        failures = sum(1 for r in self.records if r["status"] == "failed")
        errors = sum(1 for r in self.records if r["status"] == "error")
        skipped = sum(1 for r in self.records if r["status"] == "skipped")
        total_time = sum(r["time"] for r in self.records)
        parts = ['<?xml version="1.0" encoding="UTF-8"?>',
                 f'<testsuite name="{xml_escape(suite_name)}" '
                 f'tests="{len(self.records)}" failures="{failures}" '
                 f'errors="{errors}" skipped="{skipped}" '
                 f'time="{total_time:.3f}">']
        for record in self.records:
            parts.append(
                f'<testcase classname="{xml_escape(record["classname"])}" '
                f'name="{xml_escape(record["name"])}" '
                f'time="{record["time"]:.3f}">')
            if record["status"] in ("failed", "error", "skipped"):
                tag = {"failed": "failure", "error": "error",
                       "skipped": "skipped"}[record["status"]]
                reason = record["reason"].strip()[:2000]
                parts.append(
                    f'<{tag} message="{xml_escape(reason, {chr(34): "&quot;"})}">'
                    f"{xml_escape(reason)}</{tag}>")
            parts.append("</testcase>")
        parts.append("</testsuite>")
        with open(path, "w", encoding="utf-8") as fh:
            fh.write("\n".join(parts) + "\n")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--start-dir", required=True)
    parser.add_argument("--top-level-dir")
    parser.add_argument("--pattern", default="test_*.py")
    parser.add_argument("--junit", required=True)
    parser.add_argument("--suite-name", default="python-unittest")
    args = parser.parse_args(argv)

    loader = unittest.TestLoader()
    suite = loader.discover(args.start_dir, pattern=args.pattern,
                            top_level_dir=args.top_level_dir)
    runner = unittest.TextTestRunner(verbosity=2, resultclass=JUnitResult)
    result = runner.run(suite)
    result.write_junit(args.junit, args.suite_name)
    print(f"JUnit 报告: {args.junit}（{len(result.records)} 个用例）")
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
