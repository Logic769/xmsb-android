"""Tests for tools/redact_rc_log.py (stdin -> redacted stdout + file)."""
from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / 'redact_rc_log.py'
sys.path.insert(0, str(SCRIPT.parent))
from redact_rc_log import redact_stream  # noqa: E402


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

    def test_emits_incrementally_before_eof_and_handles_secret_split_across_chunks(self) -> None:
        emitted: list[str] = []
        secret = 'first-part\nsecond-part'

        def chunks():
            yield 'prefix ' + 'x' * 50 + 'first-'
            # 已处理的安全前缀必须在输入结束前输出。
            self.assertTrue(''.join(emitted).startswith('prefix '))
            yield 'part\nsecond-part suffix ' + 'y' * 50
            self.assertNotIn('second-part', ''.join(emitted))

        redact_stream(chunks(), emitted.append, [secret])
        joined = ''.join(emitted)
        self.assertNotIn(secret, joined)
        self.assertNotIn('second-part', joined)
        self.assertIn('*** suffix ', joined)
        self.assertEqual(joined.count('***'), 1)

    def test_shorter_secret_that_prefixes_longer_waits_at_65536_boundary(self) -> None:
        # 读取边界恰好落在较短 secret 后：它是较长 secret 的前缀，必须等待后续输入。
        text = 'x' * 65529 + 'release-password\n'
        out, stdout = self._run(text, {'S': 'release', 'L': 'release-password'})
        self.assertEqual(out, 'x' * 65529 + '***\n')
        self.assertNotIn('-password', out)
        self.assertNotIn('-password', stdout)

    def test_longest_secret_wins_when_prefix_arrives_in_later_chunk(self) -> None:
        emitted: list[str] = []
        def chunks():
            yield 'zzab'
            yield 'cdefzz'
        redact_stream(chunks(), emitted.append, ['abcdef', 'abc'])
        joined = ''.join(emitted)
        self.assertEqual(joined, 'zz***zz')
        self.assertNotIn('def', joined)

    def test_random_chunkings_never_leak_any_secret(self) -> None:
        import random
        rng = random.Random(20270101)
        secrets = ['ab', 'abc', 'abcd', 'release', 'release-password', 'release-pass', 'x\ny', 'y\nz']
        alphabet = ['a', 'b', 'c', 'd', 'e', 'l', 's', '-', 'p', 'w', 'o', 'r', '\n', 'x', 'y', 'z', ' ']
        for _ in range(300):
            text = ''.join(rng.choice(alphabet) for _ in range(rng.randint(0, 120)))
            # 随机注入完整 secret，提高命中率。
            for _ in range(rng.randint(0, 3)):
                pos = rng.randint(0, len(text))
                text = text[:pos] + rng.choice(secrets) + text[pos:]
            emitted: list[str] = []
            def chunks(t=text):
                i = 0
                while i < len(t):
                    n = rng.randint(1, 9)
                    yield t[i:i + n]
                    i += n
            redact_stream(chunks(), emitted.append, secrets)
            joined = ''.join(emitted)
            for secret in secrets:
                self.assertNotIn(secret, joined, f'leaked {secret!r} in {text!r} -> {joined!r}')


if __name__ == '__main__':
    unittest.main()
