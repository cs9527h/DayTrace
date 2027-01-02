#!/usr/bin/env python3
"""CI 测试汇总：解析 JUnit XML，统计总数/通过/失败/错误/跳过及跳过原因。

关键测试（--critical，精确匹配 classname.name，或以「.模式」结尾）被跳过、
失败或缺失时退出码 1，防止「跳过冒充通过」及子串误配（如 xs3.x 冒充 s3.x）。
--critical-count 模式=N 额外要求匹配用例数不少于 N（如双实例三阶段各一份
同名报告，少一阶段即判失败），且每份都必须通过。
--require-job-success 名称=结果 要求上游 job 结果为 success：job 在产出
JUnit 前/后失败（构建、备份、性能等无用例步骤）时汇总不得单独变绿。
普通跳过只报告不判失败，但必须带原因（无原因也报告）。

用法：
  python3 tools/ci_test_summary.py --xml 'reports/**/*.xml' \
      --critical s3.put_if_absent_no_overwrite \
      --critical-count io.daytrace.app.DualDeviceSyncInstrumentedTest.dualDevicePhase=3 \
      --require-job-success server-docker=success \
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
    seen = set()
    for pattern in patterns:
        for path in sorted(glob.glob(pattern, recursive=True)):
            if path not in seen:
                seen.add(path)
                files.append(path)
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
        # 直接遍历 testcase：testsuites>testsuite 嵌套时逐 suite 遍历会重复计数。
        for case in root.iter("testcase"):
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
                        help="关键测试（精确匹配 classname.name 或以"
                             "「.模式」结尾），可重复；跳过/失败/缺失判失败")
    parser.add_argument("--critical-count", action="append", default=[],
                        metavar="PATTERN=N",
                        help="关键测试且匹配用例数须 >= N，可重复")
    parser.add_argument("--require-job-success", action="append", default=[],
                        metavar="NAME=RESULT",
                        help="上游 job 结果须为 success，可重复")
    parser.add_argument("--summary-md", help="Markdown 汇总输出路径")
    parser.add_argument("--json", dest="json_out", help="JSON 汇总输出路径")
    args = parser.parse_args(argv)

    files, cases = parse_files(args.xml)
    totals = {"total": len(cases), "passed": 0, "failed": 0,
              "error": 0, "skipped": 0}
    for case in cases:
        totals[case["status"]] += 1

    critical_counts = {}
    for spec in args.critical_count:
        pattern, sep, count = spec.rpartition("=")
        if not sep or not pattern or not count.isdigit() or int(count) < 1:
            parser.error(f"--critical-count 须为 PATTERN=N（N>=1）: {spec}")
        critical_counts[pattern] = max(int(count),
                                       critical_counts.get(pattern, 0))
    job_results = {}
    for spec in args.require_job_success:
        name, sep, result = spec.rpartition("=")
        if not sep or not name or not result:
            parser.error(f"--require-job-success 须为 NAME=RESULT: {spec}")
        job_results[name] = result

    def matches(pattern, case):
        # Android 仪器测试 JUnit 报告的用例名带设备后缀，如
        # dualDevicePhase[emulator-5554 - 8.0.0]；匹配时剥离该后缀，
        # 否则关键计数永远匹配 0。只剥离末尾 [...]，方法名本身仍须
        # 精确相等，dualDevicePhaseExtra[...] 不会误配。
        name = case["name"]
        if name.endswith("]") and "[" in name:
            name = name[:name.index("[")]
        full = f"{case['classname']}.{name}"
        return full == pattern or full.endswith("." + pattern)

    critical_problems = []
    for pattern in dict.fromkeys([*args.critical, *critical_counts]):
        matched = [c for c in cases if matches(pattern, c)]
        required = critical_counts.get(pattern, 1)
        if len(matched) < required:
            critical_problems.append(
                f"关键测试缺失（匹配 {len(matched)}/{required}）: {pattern}")
        for case in matched:
            if case["status"] == "skipped":
                critical_problems.append(
                    f"关键测试被跳过: {case['classname']}.{case['name']}"
                    f"（{case['file']}，原因: {case['reason'] or '未注明'}）")
            elif case["status"] in ("failed", "error"):
                critical_problems.append(
                    f"关键测试失败: {case['classname']}.{case['name']}"
                    f"（{case['file']}）")
    for name, result in job_results.items():
        if result != "success":
            critical_problems.append(
                f"上游 job 未成功: {name}={result}（汇总不得单独放行）")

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
    if job_results:
        lines += ["", "### 上游 job 结果", ""]
        lines += [f"- `{name}`: {result}"
                  for name, result in job_results.items()]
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
                       "critical_problems": critical_problems,
                       "critical_counts": critical_counts,
                       "job_results": job_results},
                      fh, ensure_ascii=False, indent=2)

    if totals["total"] == 0:
        print("错误: 未解析到任何测试用例，拒绝放行", file=sys.stderr)
        return 1
    if critical_problems or failed:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
