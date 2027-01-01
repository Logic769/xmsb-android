#!/usr/bin/env python3
"""Tests for tools/write_rc_verification.py using a fake apksigner."""
from __future__ import annotations

import contextlib
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / 'tools' / 'write_rc_verification.py'


def load_module():
    spec = importlib.util.spec_from_file_location('write_rc_verification', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


class WriteRcVerificationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.mod = load_module()
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.dist = self.root / 'dist'
        self.dist.mkdir()
        self.tag = 'android-rc-pr42-abc1234'
        (self.dist / 'mapping.txt').write_text('com.xmsb.app -> a:\n', encoding='utf-8')
        (self.dist / f'xmsb-android-debug-{self.tag}.apk').write_bytes(b'debug-apk')
        (self.dist / f'xmsb-android-release-unsigned-{self.tag}.apk').write_bytes(b'unsigned-release-apk')
        (self.dist / f'xmsb-android-release-signed-{self.tag}.apk').write_bytes(b'signed-release-apk')

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def fake_apksigner(self, signed_names: set[str]):
        def run(_command, apk: Path):
            if apk.name in signed_names:
                return 0, 'Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\ncertificate DN: CN=Test\ncertificate SHA-256 digest: aa:bb'
            return 1, 'DOES NOT VERIFY\nERROR: Missing META-INF/MANIFEST.MF'
        return run

    def run_main(self, mode: str):
        stdout, stderr = io.StringIO(), io.StringIO()
        args = [
            '--dist-dir', str(self.dist),
            '--mode', mode,
            '--tag', self.tag,
            '--pr-number', '42',
            '--head-sha', 'abc1234def5678',
            '--run-id', '99',
            '--run-url', 'https://example.invalid/run/99',
            '--repository', 'owner/repo',
            '--apksigner', 'apksigner',
        ]
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            rc = self.mod.main(args)
        return rc, stdout.getvalue(), stderr.getvalue()

    def test_unsigned_diagnostic_mode_writes_metadata_and_checksums(self) -> None:
        signed = {f'xmsb-android-debug-{self.tag}.apk'}
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-signed-{self.tag}.apk').unlink()
        rc, out, err = self.run_main('unsigned-diagnostic')
        self.assertEqual(rc, 0, out + err)
        data = json.loads((self.dist / 'apk-verification.json').read_text(encoding='utf-8'))
        self.assertFalse(data['official_signed_release'])
        self.assertEqual(data['release_kind'], 'unsigned-diagnostic')
        self.assertIn('NOT an officially signed release', data['signing_note'])
        by_role = {entry['role']: entry for entry in data['apks']}
        self.assertEqual(by_role['debug-diagnostic']['apksigner_verified'], True)
        self.assertEqual(by_role['release-unsigned-diagnostic']['apksigner_verified'], False)
        self.assertEqual(by_role['release-unsigned-diagnostic']['expected_unsigned'], True)
        mapping_bytes = (self.dist / 'mapping.txt').read_bytes()
        self.assertEqual(data['mapping']['sha256'], hashlib.sha256(mapping_bytes).hexdigest())
        self.assertEqual(data['rc']['tag'], self.tag)
        self.assertEqual(data['rc']['pr_number'], 42)
        sums = (self.dist / 'SHA256SUMS').read_text(encoding='utf-8').strip().splitlines()
        self.assertEqual(len(sums), 3)
        self.assertTrue(any(line.endswith('  mapping.txt') for line in sums))
        self.assertEqual(
            sorted(line.split('  ', 1)[1] for line in sums),
            sorted(name for name in data['checksums']['includes']),
        )

    def test_signed_release_mode_requires_apksigner_success(self) -> None:
        signed = {
            f'xmsb-android-debug-{self.tag}.apk',
            f'xmsb-android-release-signed-{self.tag}.apk',
        }
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-unsigned-{self.tag}.apk').unlink()
        rc, out, err = self.run_main('signed-release')
        self.assertEqual(rc, 0, out + err)
        data = json.loads((self.dist / 'apk-verification.json').read_text(encoding='utf-8'))
        self.assertTrue(data['official_signed_release'])
        self.assertEqual(data['release_kind'], 'signed-release')
        by_role = {entry['role']: entry for entry in data['apks']}
        self.assertEqual(by_role['release-signed']['apksigner_verified'], True)
        self.assertEqual(by_role['release-signed']['certificate_sha256'], ['aa:bb'])

    def test_signed_release_mode_fails_when_verification_fails(self) -> None:
        signed = {f'xmsb-android-debug-{self.tag}.apk'}
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-unsigned-{self.tag}.apk').unlink()
        rc, out, err = self.run_main('signed-release')
        self.assertEqual(rc, 1, out + err)
        self.assertIn('failed apksigner verification', err)
        self.assertFalse((self.dist / 'apk-verification.json').exists())

    def test_signed_release_mode_rejects_unsigned_named_apk(self) -> None:
        signed = {f'xmsb-android-debug-{self.tag}.apk'}
        self.mod.run_apksigner = self.fake_apksigner(signed)
        rc, out, err = self.run_main('signed-release')
        self.assertEqual(rc, 1, out + err)
        self.assertIn('expected 0 release-unsigned APK(s), found 1', err)

    def test_unsigned_mode_rejects_unexpectedly_signed_release(self) -> None:
        signed = {
            f'xmsb-android-debug-{self.tag}.apk',
            f'xmsb-android-release-unsigned-{self.tag}.apk',
        }
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-signed-{self.tag}.apk').unlink()
        rc, out, err = self.run_main('unsigned-diagnostic')
        self.assertEqual(rc, 1, out + err)
        self.assertIn('expected to be unsigned', err)

    def test_missing_mapping_fails(self) -> None:
        signed = {f'xmsb-android-debug-{self.tag}.apk'}
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-signed-{self.tag}.apk').unlink()
        (self.dist / 'mapping.txt').unlink()
        rc, out, err = self.run_main('unsigned-diagnostic')
        self.assertEqual(rc, 1, out + err)
        self.assertIn('mapping.txt is missing', err)

    def test_debug_apk_must_verify(self) -> None:
        signed: set[str] = set()
        self.mod.run_apksigner = self.fake_apksigner(signed)
        (self.dist / f'xmsb-android-release-signed-{self.tag}.apk').unlink()
        rc, out, err = self.run_main('unsigned-diagnostic')
        self.assertEqual(rc, 1, out + err)
        self.assertIn('debug-diagnostic', err)
        self.assertIn('failed apksigner verification', err)


if __name__ == '__main__':
    unittest.main()
