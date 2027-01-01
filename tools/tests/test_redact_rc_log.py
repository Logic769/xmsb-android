"""Tests for tools/redact_rc_log.py (stdin -> redacted stdout + file)."""
from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / 'redact_rc_log.py'


class RedactRcLogTests(unittest.TestCase):
    def _run(self, text: str, env: dict[str, str]) -> tuple[str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'rc-build.log'
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), str(out), *env.keys()],
                input=text.encode('utf-8'),
                capture_output=True,
                env={**os.environ, **env},
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr.decode('utf-8', 'replace'))
            return out.read_text(encoding='utf-8'), proc.stdout.decode('utf-8')

    def test_redacts_all_nonempty_secret_values_in_file_and_stdout(self) -> None:
        text = 'alias=my-alias password=p@ss\\word base64=QUJD\nok line\n'
        out, stdout = self._run(text, {
            'S1': 'my-alias', 'S2': 'p@ss\\word', 'S3': 'QUJD', 'EMPTY': '',
        })
        for secret in ('my-alias', 'p@ss\\word', 'QUJD'):
            self.assertNotIn(secret, out)
            self.assertNotIn(secret, stdout)
        self.assertIn('alias=*** password=*** base64=***', out)
        self.assertIn('ok line', out)
        # Windows 子进程 stdout 文本模式可能把 LF 写成 CRLF；文件按原字节写入 LF。
        self.assertEqual(out, stdout.replace('\r\n', '\n'))

    def test_longer_secret_replaced_first_and_no_secret_env_is_noop(self) -> None:
        text = 'secret-very-long-value and secret\n'
        out, _ = self._run(text, {'LONG': 'secret-very-long-value', 'SHORT': 'secret'})
        self.assertEqual(out, '*** and ***\n')
        out2, _ = self._run('plain output\n', {'EMPTY': ''})
        self.assertEqual(out2, 'plain output\n')

    def test_preserves_utf8_and_non_matching_lines(self) -> None:
        out, _ = self._run('中文构建日志 ✓\n', {'S': 'hidden'})
        self.assertEqual(out, '中文构建日志 ✓\n')

    def test_multiline_secret_value_redacted_across_line_boundaries(self) -> None:
        secret = 'first-part\nsecond-part'
        text = 'before first-part\nsecond-part after\nplain\n'
        out, stdout = self._run(text, {'MULTI': secret})
        self.assertEqual(out, 'before *** after\nplain\n')
        self.assertNotIn('first-part', stdout)
        self.assertNotIn('second-part', stdout)


if __name__ == '__main__':
    unittest.main()
