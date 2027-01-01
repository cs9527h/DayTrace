"""tools/ci_test_summary.py 关键测试匹配回归。

Android 仪器测试 JUnit 报告用例名带设备后缀
（dualDevicePhase[emulator-5554 - 8.0.0]），汇总 --critical-count
须能匹配三阶段报告；方法名本身仍须精确，防子串冒充。
"""

import importlib.util
import tempfile
import unittest
from pathlib import Path

_SPEC = importlib.util.spec_from_file_location(
    "ci_test_summary",
    Path(__file__).resolve().parents[2] / "tools" / "ci_test_summary.py")
summary = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(summary)

DUAL = "io.daytrace.app.DualDeviceSyncInstrumentedTest.dualDevicePhase"


def _write_xml(path, classname, name, status="passed"):
    inner = "" if status == "passed" else f"<{status} message='x'/>"
    path.write_text(
        '<?xml version="1.0" encoding="UTF-8"?>'
        f'<testsuite name="t" tests="1"><testcase classname="{classname}" '
        f'name="{name}" time="0.1">{inner}</testcase></testsuite>',
        encoding="utf-8")


class TestCriticalMatching(unittest.TestCase):
    def test_dual_device_reports_with_device_suffix_match_three(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for phase, device in (
                    ("push", "emulator-5554 - 8.0.0"),
                    ("pull-edit", "emulator-5554 - 16"),
                    ("verify", "emulator-5554 - 8.0.0")):
                _write_xml(
                    root / f"android-dual-{phase}.xml",
                    "io.daytrace.app.DualDeviceSyncInstrumentedTest",
                    f"dualDevicePhase[{device}]")
            code = summary.main([
                "--xml", str(root / "*.xml"),
                "--critical-count", f"{DUAL}=3"])
            self.assertEqual(0, code)

    def test_similar_method_name_does_not_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for i in range(3):
                _write_xml(
                    root / f"r{i}.xml",
                    "io.daytrace.app.DualDeviceSyncInstrumentedTest",
                    "dualDevicePhaseExtra[emulator-5554 - 8.0.0]")
            code = summary.main([
                "--xml", str(root / "*.xml"),
                "--critical-count", f"{DUAL}=3"])
            self.assertEqual(1, code)

    def test_plain_names_still_match_exactly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_xml(root / "s3.xml", "s3", "put_if_absent_no_overwrite")
            _write_xml(root / "x.xml", "xs3", "put_if_absent_no_overwrite")
            code = summary.main([
                "--xml", str(root / "*.xml"),
                "--critical", "s3.put_if_absent_no_overwrite"])
            self.assertEqual(0, code)


if __name__ == "__main__":
    unittest.main()
