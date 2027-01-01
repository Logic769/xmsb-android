#!/usr/bin/env python3
"""Incrementally redact configured secret values from Gradle output and write the log.

Streams chunks while keeping the minimum tail buffer needed to never emit a
prefix or partial match early: at every position, if the remaining buffer is a
proper prefix of any secret (e.g. a shorter secret that is also the prefix of a
longer one), emission waits for more input until the ambiguity resolves or EOF.
"""
from __future__ import annotations

import os
import sys
from pathlib import Path
from typing import Callable, Iterable


def _pending_prefix_start(buf: str, secrets: list[str]) -> int:
    """Earliest index p where buf[p:] is a proper prefix of some secret, else -1."""
    n = len(buf)
    best = -1
    for secret in secrets:
        max_k = min(len(secret) - 1, n)
        for k in range(max_k, 0, -1):
            if buf[n - k] != secret[0]:
                continue
            if secret.startswith(buf[n - k:]):
                p = n - k
                if best == -1 or p < best:
                    best = p
                break
    return best


def redact_stream(chunks: Iterable[str], emit: Callable[[str], None], secrets: Iterable[str]) -> None:
    # Replace longer values first so a short alias cannot partially mask a longer password.
    ordered = sorted({value for value in secrets if value}, key=len, reverse=True)
    buf = ''

    def flush(eof: bool) -> None:
        nonlocal buf
        while buf:
            best_pos = -1
            best_len = 0
            for value in ordered:
                pos = buf.find(value)
                if pos != -1 and (best_pos == -1 or pos < best_pos or (pos == best_pos and len(value) > best_len)):
                    best_pos = pos
                    best_len = len(value)
            if eof:
                if best_pos == -1:
                    emit(buf)
                    buf = ''
                    return
                emit(buf[:best_pos] + '***')
                buf = buf[best_pos + best_len:]
                continue
            pending = _pending_prefix_start(buf, ordered)
            if pending != -1 and (best_pos == -1 or pending <= best_pos):
                # A suffix of the buffer may grow into a longer secret: keep it and wait.
                if pending > 0:
                    emit(buf[:pending])
                    buf = buf[pending:]
                return
            if best_pos == -1:
                emit(buf)
                buf = ''
                return
            emit(buf[:best_pos] + '***')
            buf = buf[best_pos + best_len:]

    for chunk in chunks:
        if not chunk:
            continue
        buf += chunk
        flush(False)
    flush(True)


def main() -> int:
    if len(sys.argv) < 2:
        print('usage: redact_rc_log.py OUT_PATH [ENV_NAME ...]', file=sys.stderr)
        return 2
    out_path = Path(sys.argv[1])
    secrets = [os.environ.get(name, '') for name in sys.argv[2:]]
    with out_path.open('w', encoding='utf-8', errors='replace', newline='') as fh:
        def emit(text: str) -> None:
            fh.write(text)
            fh.flush()
            sys.stdout.write(text)
            sys.stdout.flush()
        redact_stream(iter(lambda: sys.stdin.read(65536), ''), emit, secrets)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
