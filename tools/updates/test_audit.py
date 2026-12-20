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

    def test_packaged_resource_cannot_disappear_even_if_id_reserved(self):
        """完整稳定表并不说明目标 resources.arsc 仍含有原始资源。"""
        import json
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            candidate = base / "P2"
            candidate.mkdir()
            for root in (base, candidate):
                (root / "ids.txt").write_text("app:id/a = 0x7f000001\napp:id/b = 0x7f000002\n")
                (root / "cert.der").write_bytes(b"cert")
            for artifact in (base / "app.apk", candidate / "patch.apk", candidate / "target.apk"):
                artifact.write_bytes(artifact.name.encode())
            info = dict(buildId="abc", patchBaseId="loomi-release-abc", channel="release", version=2,
                        versionName="1", packageName="app", loaderDigest="a"*64, revision="abc",
                        patchVersion=0, sha256=release.sha(base / "app.apk"),
                        certificate=release.sha(base / "cert.der"))
            (base / "metadata.json").write_text(json.dumps(info))
            info.update(baseSha256=info["sha256"], patchVersion=2, sha256=release.sha(candidate / "patch.apk"),
                        targetSha256=release.sha(candidate / "target.apk"))
            (candidate / "metadata.json").write_text(json.dumps(info))
            resources = "    resource 0x7f000001 id/a\n    resource 0x7f000002 id/b\n"
            target_resources = resources
            def dump(apk, kind, *args):
                if kind == "badging":
                    return "package: name='app' versionCode='2' versionName='1' "
                if kind == "resources":
                    return resources if apk.name == "app.apk" else target_resources
                return ('E: meta-data\nA: android:name(0x01)="TINKER_ID"\n'
                        'A: android:value(0x02)="loomi-release-abc"\n')
            with patch("patch_checks.dump", side_effect=dump), patch("release.gradle"), \
                    patch("release.signed_by", return_value=info["certificate"]):
                self.assertEqual(release.audit(base, candidate)["patchVersion"], 2)
                target_resources = "    resource 0x7f000001 id/a\n"
                with self.assertRaisesRegex(ValueError, "整包"):
                    release.audit(base, candidate)
