#!/usr/bin/env python3
"""Redact configured secret values from Gradle output and write the log.

Reads the complete stdin before replacing secrets so that multi-line secret
values cannot slip through line-by-line matching.
"""
from __future__ import annotations

import os
import sys
from pathlib import Path


def main() -> int:
    if len(sys.argv) < 2:
        print('usage: redact_rc_log.py OUT_PATH [ENV_NAME ...]', file=sys.stderr)
        return 2
    out_path = Path(sys.argv[1])
    secrets = [os.environ.get(name, '') for name in sys.argv[2:]]
    # Replace longer values first so a short alias cannot partially mask a longer password.
    secrets = sorted({value for value in secrets if value}, key=len, reverse=True)
    redacted = sys.stdin.read()
    for value in secrets:
        redacted = redacted.replace(value, '***')
    with out_path.open('w', encoding='utf-8', errors='replace', newline='') as fh:
        fh.write(redacted)
    sys.stdout.write(redacted)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
