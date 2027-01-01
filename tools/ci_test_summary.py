#!/usr/bin/env python3
"""CI 测试汇总：解析 JUnit XML，统计总数/通过/失败/错误/跳过及跳过原因。

关键测试（--critical 模式，子串匹配 classname.name）被跳过或缺失时退出码 1，
防止「跳过冒充通过」。普通跳过只报告不判失败，但必须带原因（无原因也报告）。

用法：
  python3 tools/ci_test_summary.py --xml 'reports/**/*.xml' \
      --critical s3.put_if_absent --critical webdav.conditional \
      [--summary-md out.md] [--json out.json]

若环境变量 GITHUB_STEP_SUMMARY 存在，Markdown 汇总同时追加写入。
仅标准库。
"""

import argparse
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET


def parse_files(patterns):
    files = []
    for pattern in patterns:
        files.extend(sorted(glob.glob(pattern, recursive=True)))
    cases = []
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as exc:
            cases.append({
                "file": path, "classname": "<unparseable>", "name": path,
                "status": "error", "reason": f"JUnit XML 解析失败: {exc}",
                "time": 0.0,
            })
            continue
        for suite in root.iter("testsuite"):
            for case in suite.iter("testcase"):
                classname = case.get("classname", "")
                name = case.get("name", "")
                status, reason = "passed", ""
                for tag, mapped in (("failure", "failed"), ("error", "error"),
                                    ("skipped", "skipped")):
                    node = case.find(tag)
                    if node is not None:
                        status = mapped
                        reason = (node.get("message") or (node.text or "")).strip()
                        break
                try:
                    elapsed = float(case.get("time") or 0)
                except ValueError:
                    elapsed = 0.0
                cases.append({
                    "file": path, "classname": classname, "name": name,
                    "status": status, "reason": reason[:500], "time": elapsed,
                })
    return files, cases


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--xml", action="append", required=True,
                        help="JUnit XML 路径或 glob，可重复")
    parser.add_argument("--critical", action="append", default=[],
                        help="关键测试子串（匹配 classname.name），可重复；"
                             "被跳过或缺失判失败")
    parser.add_argument("--summary-md", help="Markdown 汇总输出路径")
    parser.add_argument("--json", dest="json_out", help="JSON 汇总输出路径")
    args = parser.parse_args(argv)

    files, cases = parse_files(args.xml)
    totals = {"total": len(cases), "passed": 0, "failed": 0,
              "error": 0, "skipped": 0}
    for case in cases:
        totals[case["status"]] += 1

    critical_problems = []
    for pattern in args.critical:
        matched = [c for c in cases
                   if pattern in f"{c['classname']}.{c['name']}"]
        if not matched:
            critical_problems.append(f"关键测试缺失（无任何用例匹配）: {pattern}")
        for case in matched:
            if case["status"] == "skipped":
                critical_problems.append(
                    f"关键测试被跳过: {case['classname']}.{case['name']}"
                    f"（原因: {case['reason'] or '未注明'}）")
            elif case["status"] in ("failed", "error"):
                critical_problems.append(
                    f"关键测试失败: {case['classname']}.{case['name']}")

    skipped = [c for c in cases if c["status"] == "skipped"]
    failed = [c for c in cases if c["status"] in ("failed", "error")]

    lines = [
        "## CI 测试汇总",
        "",
        f"- JUnit 文件: {len(files)} 个",
        f"- 总数 {totals['total']} · 通过 {totals['passed']} · "
        f"失败 {totals['failed']} · 错误 {totals['error']} · "
        f"跳过 {totals['skipped']}",
    ]
    if skipped:
        lines += ["", "### 跳过明细（原因必填）", ""]
        for case in skipped:
            lines.append(
                f"- `{case['classname']}.{case['name']}`: "
                f"{case['reason'] or '**未注明原因**'}")
    if failed:
        lines += ["", "### 失败明细", ""]
        for case in failed:
            lines.append(
                f"- `{case['classname']}.{case['name']}`: "
                f"{case['reason'] or '未注明'}")
    if critical_problems:
        lines += ["", "### 关键测试门禁（判失败）", ""]
        lines += [f"- {problem}" for problem in critical_problems]
    markdown = "\n".join(lines) + "\n"
    print(markdown)

    if args.summary_md:
        with open(args.summary_md, "w", encoding="utf-8") as fh:
            fh.write(markdown)
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as fh:
            fh.write(markdown)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            json.dump({"files": files, "totals": totals, "cases": cases,
                       "critical_problems": critical_problems},
                      fh, ensure_ascii=False, indent=2)

    if totals["total"] == 0:
        print("错误: 未解析到任何测试用例，拒绝放行", file=sys.stderr)
        return 1
    if critical_problems or failed:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
