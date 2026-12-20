"""Local gate tests independent of any signing credentials or release command."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import release


class AuditTest(unittest.TestCase):
    def test_missing_baseline_is_never_accepted(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaisesRegex(ValueError, "整包"):
                release.audit(Path(temp))

    def test_patch_digest_is_covered_by_both_signed_records(self):
        info = dict(version=2, versionName="1.1.0", channel="release", patchBaseId="base",
                    packageName="com.anki.loomi", verificationSha256="b"*64)
        for withdrawn in [True, False]:
            raw = release.payload(info, 2, "prompt", "更新", "c"*64, 30, withdrawn)
            self.assertTrue(raw.endswith(b"\x82\x01\x40"+b"b"*64))
        full = release.payload(info, 0, "", "更新", "c"*64, 30)
        self.assertNotIn(b"b"*64, full)

    def test_all_bases_are_examined_and_failure_is_sticky(self):
        """同名 2 号基准须逐份检查，失败一项不能因另一基准成功而清除。"""
        import audit
        with tempfile.TemporaryDirectory() as temp:
            first, second = Path(temp)/"a"/"2", Path(temp)/"b"/"2"
            with patch("audit.release.audit", side_effect=[ValueError("整包"), {"sha256":"a"*64}]) as inspect:
                with self.assertLogs("audit", level="INFO"):
                    self.assertFalse(audit.examine([first,second],None))
                self.assertEqual([c.args[0] for c in inspect.call_args_list],[first,second])
