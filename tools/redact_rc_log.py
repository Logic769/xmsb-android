#!/usr/bin/env python3
"""Incrementally redact configured secret values from Gradle output and write the log.

Streams chunks while keeping a tail buffer long enough to detect secrets that
span chunk boundaries (including multi-line secret values). Already processed
output is flushed immediately so a hanging build does not lose diagnostics.
"""
from __future__ import annotations

import os
import sys
from pathlib import Path
from typing import Callable, Iterable


def redact_stream(chunks: Iterable[str], emit: Callable[[str], None], secrets: Iterable[str]) -> None:
    # Replace longer values first so a short alias cannot partially mask a longer password.
    ordered = sorted({value for value in secrets if value}, key=len, reverse=True)
    if not ordered:
        for chunk in chunks:
            if chunk:
                emit(chunk)
        return
    max_len = len(ordered[0])
    buf = ''
    for chunk in chunks:
        if not chunk:
            continue
        buf += chunk
        while True:
            best_pos = -1
            best_len = 0
            for value in ordered:
                pos = buf.find(value)
                if pos != -1 and (best_pos == -1 or pos < best_pos or (pos == best_pos and len(value) > best_len)):
                    best_pos = pos
                    best_len = len(value)
            if best_pos != -1:
                emit(buf[:best_pos] + '***')
                buf = buf[best_pos + best_len:]
                continue
            if len(buf) > max_len - 1:
                cut = len(buf) - (max_len - 1)
                emit(buf[:cut])
                buf = buf[cut:]
            break
    if buf:
        emit(buf)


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
