import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from tools import check_branding

class IdentityScanTest(unittest.TestCase):
    def run_scan(self, content, approved=False, filename='screen.swift'):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            if isinstance(content, bytes): (root / filename).write_bytes(content)
            else: (root / filename).write_text(content)
            entries = []
            if approved:
                entries = [{'path': filename, 'line_sha256': check_branding.fingerprint(content.splitlines()[0]),
                            'count': 1, 'category': 'protocol', 'reason': 'unchanged wire contract'}]
            allow = root / 'allow.json'
            allow.write_text(json.dumps({'entries': entries}))
            with patch.object(check_branding, 'ROOT', root), patch.object(check_branding, 'ALLOWLIST', allow), \
                 patch.object(check_branding, 'source_paths', return_value=[filename]), contextlib.redirect_stdout(io.StringIO()):
                return check_branding.scan()

    def test_new_branding_rejected(self):
        self.assertTrue(self.run_scan('Text("ClipSync")'))
    def test_approved_wire_constant_allowed(self):
        self.assertFalse(self.run_scan('let info = "ClipSync/TCP/Auth/v1"', approved=True))
    def test_duplicate_cannot_expand_allowlist(self):
        line = 'let info = "ClipSync/TCP/Auth/v1"'
        self.assertTrue(self.run_scan(line + '\n' + line, approved=True))
    def test_old_filename_rejected(self):
        self.assertTrue(self.run_scan('Text("Crossiva")', filename='ClipSync.swift'))
    def test_binary_branding_rejected(self):
        self.assertTrue(self.run_scan(b'\xffClipSync\x00', filename='icon.bin'))
    def test_crossiva_passes(self):
        self.assertFalse(self.run_scan('Text("Crossiva")'))

if __name__ == '__main__': unittest.main()
