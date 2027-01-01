#!/usr/bin/env python3
"""Verify Android connected instrumentation results for the CI gate.

Required checks:
- JUnit XML reports exist under the results directory.
- Each required test suite (default com.xmsb.app.Wp11AcceptanceTest) is present.
- Its test count is at least --min-tests, and failures/errors/skipped are all 0.
- When --logcat is provided, the captured logcat contains neither
  "FATAL EXCEPTION" nor "ANR in <app-package>".

Exit codes: 0 = pass, 1 = gate failure, 2 = usage error (argparse).
"""
from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_RESULTS_DIR = Path('app/build/outputs/androidTest-results/connected/debug')
DEFAULT_SUITE = 'com.xmsb.app.Wp11AcceptanceTest'
DEFAULT_MIN_TESTS = 8
DEFAULT_APP_PACKAGE = 'com.xmsb.app'

FATAL_PATTERN = re.compile(r'FATAL EXCEPTION')


@dataclass
class SuiteTotals:
    tests: int = 0
    failures: int = 0
    errors: int = 0
    skipped: int = 0
    testcases: int = 0
    failures_declared: int = 0
    errors_declared: int = 0
    skipped_declared: int = 0
    files: list[str] = field(default_factory=list)


def _non_negative_int(element: ET.Element, name: str, source: Path) -> int | None:
    raw = element.get(name)
    if raw is None:
        return None
    try:
        value = int(raw)
    except ValueError as exc:
        raise ValueError(f'{source}: suite attribute {name}={raw!r} is not an integer') from exc
    if value < 0:
        raise ValueError(f'{source}: suite attribute {name}={value} is negative')
    return value


def _parse_suite(
    element: ET.Element,
    source: Path,
    totals_by_suite: dict[str, SuiteTotals],
    reasons: list[str],
) -> bool:
    name = (element.get('name') or '').strip()
    if not name:
        reasons.append(f'{source}: <testsuite> is missing a name attribute')
        return False

    tests_attr = _non_negative_int(element, 'tests', source)
    failures_attr = _non_negative_int(element, 'failures', source)
    errors_attr = _non_negative_int(element, 'errors', source)
    skipped_attr = _non_negative_int(element, 'skipped', source)

    cases = element.findall('testcase')
    failure_nodes = 0
    error_nodes = 0
    skipped_nodes = 0
    for case in cases:
        failure_nodes += len(case.findall('failure'))
        error_nodes += len(case.findall('error'))
        skipped_nodes += len(case.findall('skipped'))

    declared = {
        'tests': tests_attr,
        'failures': failures_attr,
        'errors': errors_attr,
        'skipped': skipped_attr,
    }
    actual = {
        'tests': len(cases),
        'failures': failure_nodes,
        'errors': error_nodes,
        'skipped': skipped_nodes,
    }
    for key, value in declared.items():
        if value is not None and value != actual[key]:
            reasons.append(
                f'{source}: suite {name} declares {key}={value} but contains {actual[key]} '
                f'corresponding element(s)'
            )

    totals = totals_by_suite.setdefault(name, SuiteTotals())
    totals.files.append(source.name)
    totals.tests += tests_attr if tests_attr is not None else len(cases)
    totals.testcases += len(cases)
    totals.failures += failures_attr if failures_attr is not None else failure_nodes
    totals.errors += errors_attr if errors_attr is not None else error_nodes
    totals.skipped += skipped_attr if skipped_attr is not None else skipped_nodes
    totals.failures_declared += failure_nodes
    totals.errors_declared += error_nodes
    totals.skipped_declared += skipped_nodes
    # Attribute values below element counts would already be caught above; be
    # defensive so an inconsistent report can never look green.
    totals.failures = max(totals.failures, totals.failures_declared)
    totals.errors = max(totals.errors, totals.errors_declared)
    totals.skipped = max(totals.skipped, totals.skipped_declared)
    return True


def verify_xml(results_dir: Path, required_suites: list[str], min_tests: int) -> tuple[dict[str, SuiteTotals], list[str], list[str]]:
    reasons: list[str] = []
    notes: list[str] = []
    totals_by_suite: dict[str, SuiteTotals] = {}

    if not results_dir.exists():
        reasons.append(f'results directory does not exist: {results_dir}')
        return totals_by_suite, reasons, notes
    if not results_dir.is_dir():
        reasons.append(f'results path is not a directory: {results_dir}')
        return totals_by_suite, reasons, notes

    xml_files = sorted(results_dir.rglob('*.xml'))
    if not xml_files:
        reasons.append(f'no JUnit XML files found under {results_dir}')
        return totals_by_suite, reasons, notes

    junit_files = 0
    for xml_file in xml_files:
        try:
            root = ET.parse(xml_file).getroot()
        except ET.ParseError as exc:
            reasons.append(f'{xml_file}: XML parse error: {exc}')
            continue
        except OSError as exc:
            reasons.append(f'{xml_file}: cannot read file: {exc}')
            continue

        if root.tag == 'testsuite':
            suite_elements = [root]
        elif root.tag == 'testsuites':
            suite_elements = list(root.iter('testsuite'))
        else:
            notes.append(f'ignored non-JUnit XML: {xml_file}')
            continue

        junit_files += 1
        for element in suite_elements:
            try:
                _parse_suite(element, xml_file, totals_by_suite, reasons)
            except ValueError as exc:
                reasons.append(str(exc))

    if junit_files == 0:
        reasons.append(f'no JUnit testsuite reports found under {results_dir}')

    for suite in required_suites:
        totals = totals_by_suite.get(suite)
        if totals is None:
            found = ', '.join(sorted(totals_by_suite)) or 'none'
            reasons.append(f'required suite missing: {suite} (found: {found})')
            continue
        if totals.tests < min_tests:
            reasons.append(f'suite {suite}: tests={totals.tests} is below expected minimum {min_tests}')
        if totals.failures:
            reasons.append(f'suite {suite}: failures={totals.failures}')
        if totals.errors:
            reasons.append(f'suite {suite}: errors={totals.errors}')
        if totals.skipped:
            reasons.append(f'suite {suite}: skipped={totals.skipped} (skipped tests are not accepted)')

    return totals_by_suite, reasons, notes


def _expand_logcat_paths(paths: list[Path]) -> tuple[list[Path], list[str]]:
    files: list[Path] = []
    reasons: list[str] = []
    for path in paths:
        if not path.exists():
            reasons.append(f'logcat file does not exist: {path}')
            continue
        if path.is_dir():
            found = sorted(
                p for p in path.rglob('*')
                if p.is_file() and p.suffix.lower() in {'.txt', '.log'}
            )
            if not found:
                reasons.append(f'logcat directory contains no .txt/.log files: {path}')
            files.extend(found)
        else:
            files.append(path)
    return files, reasons


def verify_logcat(paths: list[Path], app_package: str) -> tuple[list[tuple[Path, int, int]], list[str]]:
    reasons: list[str] = []
    files, expand_reasons = _expand_logcat_paths(paths)
    reasons.extend(expand_reasons)
    anr_pattern = re.compile(r'ANR in\s+' + re.escape(app_package) + r'(?:\b|\s|:|$)')
    summaries: list[tuple[Path, int, int]] = []
    for path in files:
        try:
            text = path.read_text(encoding='utf-8', errors='replace')
        except OSError as exc:
            reasons.append(f'{path}: cannot read logcat: {exc}')
            continue
        fatal_count = len(FATAL_PATTERN.findall(text))
        anr_count = len(anr_pattern.findall(text))
        summaries.append((path, fatal_count, anr_count))
        if fatal_count:
            reasons.append(f'{path}: contains FATAL EXCEPTION x{fatal_count}')
        if anr_count:
            reasons.append(f'{path}: contains ANR in {app_package} x{anr_count}')
    return summaries, reasons


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description='Verify Android connected instrumentation JUnit XML results (CI gate).',
    )
    parser.add_argument(
        '--results-dir',
        type=Path,
        default=DEFAULT_RESULTS_DIR,
        help=f'directory with JUnit XML results (default: {DEFAULT_RESULTS_DIR})',
    )
    parser.add_argument(
        '--suite',
        action='append',
        dest='suites',
        metavar='SUITE',
        help=f'required test suite class name; repeatable (default: {DEFAULT_SUITE})',
    )
    parser.add_argument(
        '--min-tests',
        type=int,
        default=DEFAULT_MIN_TESTS,
        help=f'minimum number of tests required per suite (default: {DEFAULT_MIN_TESTS})',
    )
    parser.add_argument(
        '--logcat',
        action='append',
        type=Path,
        metavar='PATH',
        help='captured logcat file or directory to scan for FATAL EXCEPTION / ANR; repeatable',
    )
    parser.add_argument(
        '--app-package',
        default=DEFAULT_APP_PACKAGE,
        help=f'application package checked in "ANR in <package>" (default: {DEFAULT_APP_PACKAGE})',
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.min_tests < 1:
        print('ERROR: --min-tests must be >= 1', file=sys.stderr)
        return 2
    required_suites = args.suites or [DEFAULT_SUITE]

    totals_by_suite, reasons, notes = verify_xml(args.results_dir, required_suites, args.min_tests)
    logcat_summaries: list[tuple[Path, int, int]] = []
    if args.logcat:
        logcat_summaries, logcat_reasons = verify_logcat(args.logcat, args.app_package)
        reasons.extend(logcat_reasons)

    print('== Android instrumentation test result verification ==')
    print(f'Results directory: {args.results_dir}')
    if totals_by_suite:
        print('Suites found:')
        for name in sorted(totals_by_suite):
            t = totals_by_suite[name]
            status = 'required' if name in required_suites else 'extra'
            print(
                f'  - {name}: tests={t.tests} failures={t.failures} errors={t.errors} '
                f'skipped={t.skipped} files={len(t.files)} ({status})'
            )
    else:
        print('Suites found: none')

    print('Required suites:')
    for suite in required_suites:
        t = totals_by_suite.get(suite)
        if t is None:
            print(f'  [FAIL] {suite}: missing')
        elif (
            t.tests < args.min_tests
            or t.failures
            or t.errors
            or t.skipped
        ):
            print(
                f'  [FAIL] {suite}: tests={t.tests} (min {args.min_tests}) '
                f'failures={t.failures} errors={t.errors} skipped={t.skipped}'
            )
        else:
            print(
                f'  [PASS] {suite}: tests={t.tests} (min {args.min_tests}) '
                f'failures=0 errors=0 skipped=0'
            )

    if args.logcat:
        print('Logcat checks:')
        if logcat_summaries:
            for path, fatal_count, anr_count in logcat_summaries:
                status = 'PASS' if fatal_count == 0 and anr_count == 0 else 'FAIL'
                print(
                    f'  [{status}] {path}: FATAL EXCEPTION={fatal_count} '
                    f'ANR in {args.app_package}={anr_count}'
                )
        else:
            print('  [FAIL] no logcat file could be read')

    for note in notes:
        print(f'Note: {note}')

    if reasons:
        print(f'RESULT: FAIL ({len(reasons)} problem(s))')
        for reason in reasons:
            print(f'  - {reason}')
        return 1
    print('RESULT: PASS')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
