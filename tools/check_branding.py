#!/usr/bin/env python3
"""Reject unapproved historical product names in source content and paths."""
import collections
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
PATTERN = re.compile(r'clipsync|clip sync|clip-sync', re.IGNORECASE)
ALLOWLIST = ROOT / 'identity-branding-allowlist.json'

def source_paths():
    raw = subprocess.check_output(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'], cwd=ROOT)
    return sorted(set(p for p in raw.decode().split('\0') if p and (ROOT / p).is_file()))

def fingerprint(line):
    return hashlib.sha256(line.strip().encode()).hexdigest()

def scan():
    approved = json.loads(ALLOWLIST.read_text())['entries']
    budgets = collections.Counter()
    for entry in approved:
        assert entry['category'] in ('legal', 'migration', 'protocol', 'historical')
        assert entry['reason']
        budgets[(entry['path'], entry['line_sha256'])] += entry['count']
    failures = []
    retained = 0
    for name in source_paths():
        if PATTERN.search(name): failures.append(f'{name}: legacy filename/path')
        try:
            data = (ROOT / name).read_bytes()
        except OSError:
            failures.append(f'{name}: unreadable source/resource')
            continue
        try:
            lines = data.decode('utf-8').splitlines()
        except UnicodeError:
            if re.search(PATTERN.pattern.encode(), data, re.IGNORECASE):
                failures.append(f'{name}: unapproved binary/resource branding')
            continue
        for number, line in enumerate(lines, 1):
            if not PATTERN.search(line): continue
            key = (name, fingerprint(line))
            if budgets[key] > 0:
                budgets[key] -= 1
                retained += 1
            else:
                failures.append(f'{name}:{number}: unapproved historical branding')
    for failure in failures: print(failure)
    print(f'Branding scan: {len(failures)} unapproved occurrences; {retained} justified lines retained.')
    return bool(failures)

if __name__ == '__main__': sys.exit(scan())
