#!/usr/bin/env python3
"""Tests for tools/verify_android_test_results.py using synthetic JUnit XML."""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / 'tools' / 'verify_android_test_results.py'
SUITE = 'com.xmsb.app.Wp11AcceptanceTest'
TEST_NAMES = [
    'adminArticle_ChecklistGenerate',
    'adminLogin_AdminConsole',
    'adminJobsPage_LifecycleAndStates',
    'editorHome_Category_Search_Detail_Favorite',
    'logout_clearsSessionAndSearchHistory',
    'unauthorized401_clearsSessionAndHistory',
]


def make_suite_xml(
    *,
    suite: str = SUITE,
    testcases: list[str] | None = None,
    tests: int | None = None,
    failures: int = 0,
    errors: int = 0,
    skipped: int = 0,
    failure_node: bool = False,
    skipped_node: bool = False,
    wrapper: bool = False,
) -> str:
    cases = TEST_NAMES if testcases is None else testcases
    tests_value = len(cases) if tests is None else tests
    lines = [
        "<?xml version='1.0' encoding='UTF-8' ?>",
        f'<testsuite name="{suite}" tests="{tests_value}" failures="{failures}" '
        f'errors="{errors}" skipped="{skipped}" time="1.0">',
    ]
    for index, name in enumerate(cases):
        if index == 0 and failure_node:
            lines.append(f'  <testcase name="{name}" classname="{suite}"><failure>boom</failure></testcase>')
        elif index == 0 and skipped_node:
            lines.append(f'  <testcase name="{name}" classname="{suite}"><skipped/></testcase>')
        else:
            lines.append(f'  <testcase name="{name}" classname="{suite}" time="0.1" />')
    lines.append('</testsuite>')
    body = '\n'.join(lines) + '\n'
    if wrapper:
        body = "<?xml version='1.0' encoding='UTF-8' ?>\n<testsuites>\n" + body.split('\n', 1)[1] + '</testsuites>\n'
    return body


class VerifyAndroidTestResultsTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.results = self.tmp / 'connected' / 'debug'
        self.results.mkdir(parents=True)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def write_xml(self, content: str, name: str = 'TEST-device-_app-.xml') -> Path:
        path = self.results / name
        path.write_text(content, encoding='utf-8')
        return path

    def run_verifier(self, *extra: str, min_tests: int = 6) -> subprocess.CompletedProcess[str]:
        command = [
            sys.executable,
            str(SCRIPT),
            '--results-dir', str(self.results),
            '--suite', SUITE,
            '--min-tests', str(min_tests),
            *extra,
        ]
        return subprocess.run(command, capture_output=True, text=True, check=False)

    def test_passing_xml_with_six_tests(self) -> None:
        self.write_xml(make_suite_xml())
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn('RESULT: PASS', proc.stdout)
        self.assertIn('tests=6', proc.stdout)

    def test_default_minimum_is_eight_tests(self) -> None:
        self.write_xml(make_suite_xml())
        command = [
            sys.executable,
            str(SCRIPT),
            '--results-dir', str(self.results),
            '--suite', SUITE,
        ]
        proc = subprocess.run(command, capture_output=True, text=True, check=False)
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('below expected minimum 8', proc.stdout)

    def test_nested_xml_directory_and_testsuites_wrapper_pass(self) -> None:
        nested = self.results / 'device-dir'
        nested.mkdir()
        (nested / 'TEST-device-_app-.xml').write_text(make_suite_xml(wrapper=True), encoding='utf-8')
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn('RESULT: PASS', proc.stdout)

    def test_fewer_tests_than_expected_fails(self) -> None:
        self.write_xml(make_suite_xml(testcases=TEST_NAMES[:5]))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('below expected minimum 6', proc.stdout)
        self.assertIn('RESULT: FAIL', proc.stdout)

    def test_failure_count_fails(self) -> None:
        self.write_xml(make_suite_xml(failures=1, failure_node=True))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('failures=1', proc.stdout)

    def test_error_count_fails(self) -> None:
        xml = make_suite_xml(errors=1)
        xml = xml.replace(
            'classname="' + SUITE + '" time="0.1" />',
            'classname="' + SUITE + '"><error>err</error></testcase>',
            1,
        )
        self.write_xml(xml)
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('errors=1', proc.stdout)

    def test_skipped_count_fails_even_without_node(self) -> None:
        self.write_xml(make_suite_xml(skipped=1))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('skipped=1', proc.stdout)

    def test_skipped_node_with_zero_attribute_fails(self) -> None:
        self.write_xml(make_suite_xml(skipped_node=True))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('declares skipped=0', proc.stdout)

    def test_missing_suite_fails(self) -> None:
        self.write_xml(make_suite_xml(suite='com.xmsb.app.OtherTest'))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('required suite missing', proc.stdout)

    def test_empty_results_directory_fails(self) -> None:
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('no JUnit XML files found', proc.stdout)

    def test_missing_results_directory_fails(self) -> None:
        empty = self.tmp / 'does-not-exist'
        command = [
            sys.executable, str(SCRIPT),
            '--results-dir', str(empty),
            '--suite', SUITE,
            '--min-tests', '6',
        ]
        proc = subprocess.run(command, capture_output=True, text=True, check=False)
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('results directory does not exist', proc.stdout)

    def test_malformed_xml_fails(self) -> None:
        self.write_xml('<testsuite name="' + SUITE + '" tests="6">')
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('XML parse error', proc.stdout)

    def test_declared_test_count_mismatch_fails(self) -> None:
        self.write_xml(make_suite_xml(tests=6, testcases=TEST_NAMES[:5]))
        proc = self.run_verifier()
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('declares tests=6 but contains 5', proc.stdout)

    def test_clean_logcat_passes(self) -> None:
        self.write_xml(make_suite_xml())
        logcat = self.tmp / 'logcat.txt'
        logcat.write_text('I ActivityManager: Start proc com.xmsb.app\nI TestRunner: finished\n', encoding='utf-8')
        proc = self.run_verifier('--logcat', str(logcat))
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn('FATAL EXCEPTION=0', proc.stdout)
        self.assertIn('ANR in com.xmsb.app=0', proc.stdout)

    def test_logcat_fatal_exception_fails(self) -> None:
        self.write_xml(make_suite_xml())
        logcat = self.tmp / 'logcat.txt'
        logcat.write_text('E AndroidRuntime: FATAL EXCEPTION: main\n', encoding='utf-8')
        proc = self.run_verifier('--logcat', str(logcat))
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('contains FATAL EXCEPTION x1', proc.stdout)

    def test_logcat_anr_fails(self) -> None:
        self.write_xml(make_suite_xml())
        logcat = self.tmp / 'logcat.txt'
        logcat.write_text('E ActivityManager: ANR in com.xmsb.app (com.xmsb.app/.ui.main.MainActivity)\n', encoding='utf-8')
        proc = self.run_verifier('--logcat', str(logcat))
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('contains ANR in com.xmsb.app x1', proc.stdout)

    def test_missing_logcat_file_fails(self) -> None:
        self.write_xml(make_suite_xml())
        proc = self.run_verifier('--logcat', str(self.tmp / 'missing.txt'))
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        self.assertIn('logcat file does not exist', proc.stdout)


if __name__ == '__main__':
    unittest.main()
