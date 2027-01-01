#!/usr/bin/env python3
"""Generate integrity metadata for PR RC artifacts.

Reads the APKs + mapping.txt collected in --dist-dir, verifies each APK with
apksigner, then writes:
- SHA256SUMS: sha256sum-compatible checksums for every APK and mapping.txt
- apk-verification.json: machine-readable signing/verification metadata

Modes:
- signed-release: release APK is signed with repository secrets; apksigner must pass.
- unsigned-diagnostic: release APK is unsigned (no signing secrets configured);
  apksigner is expected to reject it. Only the debug APK is installable, and the
  release APK is a diagnostic build. This is NOT an officially signed release.

No keystore paths, passwords or other secrets are read or written by this tool.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import shlex
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

MAX_OUTPUT_CHARS = 4000


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def run_apksigner(command: list[str], apk: Path) -> tuple[int, str]:
    try:
        proc = subprocess.run(
            [*command, 'verify', '--verbose', '--print-certs', str(apk)],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError as exc:
        return 127, f'failed to execute apksigner: {exc}'
    output = '\n'.join(part.strip() for part in (proc.stdout, proc.stderr) if part and part.strip())
    if len(output) > MAX_OUTPUT_CHARS:
        output = output[:MAX_OUTPUT_CHARS] + '\n...[truncated]'
    return proc.returncode, output


def classify_apks(apks: list[Path]) -> dict[str, list[Path]]:
    roles: dict[str, list[Path]] = {'debug': [], 'release-signed': [], 'release-unsigned': []}
    for apk in apks:
        name = apk.name
        if '-debug-' in name:
            roles['debug'].append(apk)
        elif '-release-signed-' in name:
            roles['release-signed'].append(apk)
        elif '-release-unsigned-' in name:
            roles['release-unsigned'].append(apk)
        else:
            raise ValueError(f'unrecognized APK filename (expected xmsb-android-{{debug|release-signed|release-unsigned}}-*.apk): {name}')
    return roles


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description='Generate RC SHA256SUMS and apk-verification.json.')
    parser.add_argument('--dist-dir', required=True, type=Path, help='directory holding the RC APKs and mapping.txt')
    parser.add_argument('--mode', required=True, choices=['signed-release', 'unsigned-diagnostic'])
    parser.add_argument('--tag', required=True)
    parser.add_argument('--pr-number', type=int)
    parser.add_argument('--head-sha', required=True)
    parser.add_argument('--run-id', default='')
    parser.add_argument('--run-url', default='')
    parser.add_argument('--repository', default='')
    parser.add_argument('--apksigner', default='apksigner', help='apksigner executable (may include arguments; default: apksigner)')
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    dist: Path = args.dist_dir
    failures: list[str] = []
    if not dist.is_dir():
        print(f'ERROR: dist directory not found: {dist}', file=sys.stderr)
        return 1

    apks = sorted(dist.glob('*.apk'))
    if not apks:
        print(f'ERROR: no APK files found in {dist}', file=sys.stderr)
        return 1

    try:
        roles = classify_apks(apks)
    except ValueError as exc:
        print(f'ERROR: {exc}', file=sys.stderr)
        return 1

    expected_roles = {'debug': 1}
    if args.mode == 'signed-release':
        expected_roles.update({'release-signed': 1, 'release-unsigned': 0})
    else:
        expected_roles.update({'release-unsigned': 1, 'release-signed': 0})
    for role, expected_count in expected_roles.items():
        actual = len(roles[role])
        if actual != expected_count:
            failures.append(f'expected {expected_count} {role} APK(s), found {actual}')

    mapping = dist / 'mapping.txt'
    if not mapping.is_file() or mapping.stat().st_size == 0:
        failures.append('mapping.txt is missing or empty')
    if failures:
        for failure in failures:
            print(f'ERROR: {failure}', file=sys.stderr)
        return 1

    apksigner = shlex.split(args.apksigner)
    entries: list[dict] = []
    for apk in apks:
        role = next(name for name, paths in roles.items() if apk in paths)
        role_label = {
            'debug': 'debug-diagnostic',
            'release-signed': 'release-signed',
            'release-unsigned': 'release-unsigned-diagnostic',
        }[role]
        exit_code, output = run_apksigner(apksigner, apk)
        verified = exit_code == 0
        digests = sorted(set(re.findall(r'certificate SHA-256 digest:\s*([0-9a-fA-F:]+)', output)))
        dns = sorted(set(re.findall(r'certificate DN:\s*(.+)', output)))
        expected_unsigned = role == 'release-unsigned'
        if expected_unsigned:
            if verified:
                failures.append(f'{apk.name} is expected to be unsigned but apksigner verified it')
        elif not verified:
            failures.append(f'{apk.name} ({role_label}) failed apksigner verification (exit {exit_code})')
        entries.append({
            'file': apk.name,
            'role': role_label,
            'sha256': sha256_file(apk),
            'size_bytes': apk.stat().st_size,
            'apksigner_exit_code': exit_code,
            'apksigner_verified': verified,
            'expected_unsigned': expected_unsigned,
            'certificate_dns': dns,
            'certificate_sha256': digests,
            'apksigner_output': output,
        })

    if failures:
        for failure in failures:
            print(f'ERROR: {failure}', file=sys.stderr)
        return 1

    signed_mode = args.mode == 'signed-release'
    verification = {
        'schema_version': 1,
        'generated_at': datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'),
        'release_kind': args.mode,
        'official_signed_release': signed_mode,
        'signing_note': (
            'Release APK is signed with the repository-configured keystore and passed apksigner verification.'
            if signed_mode
            else 'Release signing secrets were not configured. This RC contains a debug-signed installable diagnostic APK '
                 'and an unsigned Release diagnostic APK; it is NOT an officially signed release.'
        ),
        'rc': {
            'tag': args.tag,
            'pr_number': args.pr_number,
            'head_sha': args.head_sha,
            'repository': args.repository,
            'run_id': args.run_id,
            'run_url': args.run_url,
        },
        'apks': entries,
        'mapping': {
            'file': 'mapping.txt',
            'size_bytes': mapping.stat().st_size,
            'sha256': sha256_file(mapping),
        },
        'checksums': {
            'file': 'SHA256SUMS',
            'algorithm': 'sha256',
            'includes': sorted([apk.name for apk in apks] + ['mapping.txt']),
        },
    }

    checksum_lines = []
    for path in sorted(apks + [mapping], key=lambda p: p.name):
        checksum_lines.append(f'{sha256_file(path)}  {path.name}')
    (dist / 'SHA256SUMS').write_text('\n'.join(checksum_lines) + '\n', encoding='utf-8')
    (dist / 'apk-verification.json').write_text(
        json.dumps(verification, ensure_ascii=False, indent=2) + '\n',
        encoding='utf-8',
    )

    print(f'RC metadata written to {dist}')
    print(f'  tag: {args.tag}')
    print(f'  mode: {args.mode} (official_signed_release={signed_mode})')
    for entry in entries:
        print(
            f"  {entry['role']}: {entry['file']} "
            f"apksigner_verified={entry['apksigner_verified']} "
            f"expected_unsigned={entry['expected_unsigned']} sha256={entry['sha256']}"
        )
    print(f"  mapping.txt sha256={verification['mapping']['sha256']}")
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
