"""Tests for tools/redact_rc_log.py (stdin -> redacted stdout + file)."""
from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / 'redact_rc_log.py'
sys.path.insert(0, str(SCRIPT.parent))
from redact_rc_log import redact_stream  # noqa: E402


def _wait_until(predicate, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.02)
    return bool(predicate())


class _OneBytePipe:
    """Test double whose read1 returns one byte per call to force UTF-8 splits."""

    def __init__(self, data: bytes) -> None:
        self._data = bytearray(data)

    def read1(self, _size: int) -> bytes:
        if not self._data:
            return b''
        byte = bytes(self._data[:1])
        del self._data[:1]
        return byte


def _pump(pipe, sink: bytearray, done: threading.Event) -> None:
    try:
        while True:
            chunk = pipe.read(1024)
            if not chunk:
                break
            sink.extend(chunk)
    finally:
        done.set()


class RedactRcLogTests(unittest.TestCase):
    def _run(self, text: str, env: dict[str, str]) -> tuple[str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'rc-build.log'
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), str(out), *env.keys()],
                input=text.encode('utf-8'),
                capture_output=True,
                env={**os.environ, 'PYTHONUTF8': '1', **env},
                check=False,
                timeout=15,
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
                # 失败信息只报告用例序号与长度，不回显 secret/正文。
                self.assertNotIn(
                    secret,
                    joined,
                    f'case {rng.getrandbits(32)} leaked a secret (input_len={len(text)}, output_len={len(joined)})',
                )

    def test_subprocess_flushes_before_eof(self) -> None:
        # 真实子进程：stdin 保持打开，短输入也必须在 2 秒内同时出现在文件与 stdout。
        secret = 'tok-中文-9f3a'
        long_secret = 'release-password'
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'rc-build.log'
            env = {
                **os.environ,
                'PYTHONUTF8': '1',
                'SECRET_A': secret,
                'SECRET_B': long_secret,
                'SECRET_SHORT': 'release',
            }
            proc = subprocess.Popen(
                [sys.executable, str(SCRIPT), str(out), 'SECRET_A', 'SECRET_B', 'SECRET_SHORT'],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=env,
                bufsize=0,
            )
            assert proc.stdin is not None and proc.stdout is not None and proc.stderr is not None
            stdout_buf = bytearray()
            stderr_buf = bytearray()
            out_done = threading.Event()
            err_done = threading.Event()
            t_out = threading.Thread(target=_pump, args=(proc.stdout, stdout_buf, out_done), daemon=True)
            t_err = threading.Thread(target=_pump, args=(proc.stderr, stderr_buf, err_done), daemon=True)
            t_out.start()
            t_err.start()
            try:
                self.assertTrue(_wait_until(out.exists, 5.0), 'reader did not create output file')
                proc.stdin.write(b'build started\n')
                proc.stdin.flush()

                def both_saw_line() -> bool:
                    try:
                        file_text = out.read_text(encoding='utf-8')
                    except OSError:
                        file_text = ''
                    return 'build started\n' in file_text and b'build started\n' in bytes(stdout_buf)

                self.assertTrue(
                    _wait_until(both_saw_line, 2.0),
                    f'stdin still open: file_len={len(out.read_bytes()) if out.exists() else -1} stdout_len={len(stdout_buf)}',
                )

                # 跨块 UTF-8/secret 与短 secret 作为长 secret 前缀：必须等待后续输入再决定。
                proc.stdin.write(b'prefix ' + b'tok-' + b'\xe4\xb8')
                proc.stdin.flush()
                time.sleep(0.1)
                proc.stdin.write(b'\xad\xe6\x96\x87-9f3a suffix\n')
                proc.stdin.flush()
                proc.stdin.write(b'hold release')
                proc.stdin.flush()
                time.sleep(0.25)
                self.assertNotIn(b'release', bytes(stdout_buf))
                self.assertNotIn(b'release', out.read_text(encoding='utf-8').encode('utf-8'))
                proc.stdin.write(b'-password tail\n')
                proc.stdin.flush()

                # 尾部是完整 secret。
                proc.stdin.write(b'ending release-password')
                proc.stdin.flush()
                proc.stdin.close()
                rc = proc.wait(timeout=10)
                t_out.join(timeout=5)
                t_err.join(timeout=5)
            finally:
                if proc.poll() is None:
                    try:
                        proc.stdin.close()
                    except OSError:
                        pass
                    try:
                        proc.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=5)
                t_out.join(timeout=2)
                t_err.join(timeout=2)
                proc.stdout.close()
                proc.stderr.close()

            stdout = bytes(stdout_buf)
            file_bytes = out.read_bytes()
            stderr = bytes(stderr_buf)
            self.assertEqual(rc, 0, f'reader stderr_len={len(stderr)}')
            self.assertEqual(file_bytes, stdout)
            text = file_bytes.decode('utf-8')
            self.assertIn('build started\n', text)
            self.assertIn('prefix *** suffix\n', text)
            self.assertIn('hold *** tail\n', text)
            self.assertIn('ending ***', text)
            self.assertNotIn(secret, text)
            self.assertNotIn(long_secret, text)
            self.assertNotIn('release', text)

    def test_utf8_multibyte_split_across_all_byte_boundaries(self) -> None:
        from redact_rc_log import decoded_pipe_chunks

        secret = '秘钥-中文-合成值'
        text = '中文日志✓\n令牌：' + secret + ' 完成\n'
        stream = _OneBytePipe(text.encode('utf-8'))
        decoded = ''.join(decoded_pipe_chunks(stream))
        self.assertEqual(decoded, text)
        emitted: list[str] = []
        redact_stream(decoded_pipe_chunks(_OneBytePipe(text.encode('utf-8'))), emitted.append, [secret])
        joined = ''.join(emitted)
        self.assertEqual(joined, '中文日志✓\n令牌：*** 完成\n')
        self.assertNotIn(secret, joined)

    def test_utf8_incomplete_tail_is_replaced_not_lost(self) -> None:
        from redact_rc_log import decoded_pipe_chunks

        decoded = ''.join(decoded_pipe_chunks(_OneBytePipe(b'abc\xe4\xb8')))
        self.assertEqual(decoded, 'abc\ufffd')

    def test_all_secret_split_positions_are_redacted(self) -> None:
        secret = 's3cr3t-秘密-token'
        for split in range(len(secret) + 1):
            emitted: list[str] = []
            chunks = ['header ' + secret[:split], secret[split:] + ' footer']
            redact_stream(iter(chunks), emitted.append, [secret])
            joined = ''.join(emitted)
            self.assertNotIn(secret, joined, f'split={split} output_len={len(joined)}')
            self.assertEqual(joined.count('***'), 1, f'split={split}')
            self.assertTrue(joined.startswith('header '), f'split={split}')
            self.assertEqual(joined, 'header *** footer', f'split={split}')

    def test_duplicate_empty_and_newline_secrets(self) -> None:
        emitted: list[str] = []
        text = 'a dup-value b line1\nline2 c\n'
        redact_stream(
            iter([text]),
            emitted.append,
            ['dup-value', 'dup-value', '', 'line1\nline2'],
        )
        joined = ''.join(emitted)
        self.assertEqual(joined, 'a *** b *** c\n')
        self.assertEqual(joined.count('***'), 2)

    def test_eof_flushes_unresolved_prefix(self) -> None:
        emitted: list[str] = []
        redact_stream(iter(['tail release']), emitted.append, ['release-password'])
        self.assertEqual(''.join(emitted), 'tail release')

        emitted = []
        redact_stream(iter(['tail release']), emitted.append, ['release', 'release-password'])
        self.assertEqual(''.join(emitted), 'tail ***')

    def test_unwritable_output_directory_fails_nonzero_without_secret_or_buffer(self) -> None:
        secret = 'synthetic-secret-%s' % ('x' * 80)
        buffer_marker = 'synthetic-buffer-marker'
        payload = (buffer_marker + ' ' + secret + '\n').encode('utf-8')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            if os.name == 'nt':
                # Windows 上目录只读位不阻止创建文件；用不可作为目录的父路径触发 open 失败。
                blocker = root / 'not-a-directory'
                blocker.write_text('blocker', encoding='utf-8')
                out = blocker / 'rc-build.log'
                locked = None
            else:
                locked = root / 'locked'
                locked.mkdir()
                os.chmod(locked, 0o500)
                out = locked / 'rc-build.log'
            try:
                proc = subprocess.run(
                    [sys.executable, str(SCRIPT), str(out), 'S'],
                    input=payload,
                    capture_output=True,
                    env={**os.environ, 'PYTHONUTF8': '1', 'S': secret},
                    check=False,
                    timeout=15,
                )
            finally:
                if locked is not None:
                    os.chmod(locked, 0o700)
        combined = (proc.stdout + proc.stderr).decode('utf-8', 'replace')
        self.assertNotEqual(proc.returncode, 0)
        self.assertNotIn(secret, combined)
        self.assertNotIn(buffer_marker, combined)
        self.assertIn('redact_rc_log', proc.stderr.decode('utf-8', 'replace'))

    def test_downstream_closed_fails_nonzero_without_secret_or_buffer(self) -> None:
        secret = 'synthetic-downstream-secret-value'
        buffer_marker = 'synthetic-downstream-marker'
        payload = ((buffer_marker + ' ' + secret + '\n') * 8).encode('utf-8')
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'rc-build.log'
            env = {**os.environ, 'PYTHONUTF8': '1', 'S': secret}
            proc = subprocess.Popen(
                [sys.executable, str(SCRIPT), str(out), 'S'],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=env,
                bufsize=0,
            )
            assert proc.stdin is not None and proc.stdout is not None and proc.stderr is not None
            proc.stdout.close()  # 下游立即关闭读端

            def writer() -> None:
                try:
                    for _ in range(64):
                        proc.stdin.write(payload)
                        proc.stdin.flush()
                except (BrokenPipeError, OSError, ValueError):
                    pass
                finally:
                    try:
                        proc.stdin.close()
                    except OSError:
                        pass

            t = threading.Thread(target=writer, daemon=True)
            t.start()
            try:
                rc = proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
                self.fail('reader did not exit after downstream closed')
            finally:
                t.join(timeout=5)
            stderr = proc.stderr.read().decode('utf-8', 'replace')
            proc.stderr.close()
            file_text = out.read_text(encoding='utf-8', errors='replace') if out.exists() else ''
        self.assertNotEqual(rc, 0)
        self.assertNotIn(secret, stderr)
        self.assertNotIn(buffer_marker, stderr)
        self.assertNotIn('Traceback', stderr)
        self.assertIn('redact_rc_log', stderr)
        self.assertNotIn(secret, file_text)


if __name__ == '__main__':
    unittest.main()
