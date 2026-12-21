"""Publication contracts independent of Gradle and signing material."""
import tempfile
import unittest
from pathlib import Path
import release

class ReleaseTest(unittest.TestCase):
    def test_full_build_archives_arm64_apk(self):
        """整包通过架构检查后仍须生成两份签名信封及不可覆盖的基准。"""
        from types import SimpleNamespace
        from unittest.mock import patch
        from zipfile import ZipFile

        def sign(_info, out):
            for name in ("config.sig", "withdrawal.sig", "cert.der"):
                (out / name).write_bytes(b"fixture")

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "app/build"
            outputs = app / "outputs/apk/debug"
            outputs.mkdir(parents=True)
            (outputs / "output-metadata.json").write_text(
                '{"applicationId":"com.example","elements":[{"versionCode":5,'
                '"versionName":"1.1.3","outputFile":"debug.apk"}]}'
            )
            with ZipFile(outputs / "debug.apk", "w") as apk:
                apk.writestr("lib/arm64-v8a/libtest.so", b"fixture")
            ids = app / "intermediates/stable_resource_ids_file/debug/processDebugResources/stableIds.txt"
            ids.parent.mkdir(parents=True)
            ids.write_text("fixture")
            args = SimpleNamespace(channel="debug", command="full", mode="silent", notes="test")
            with (
                patch.multiple(release, ANDROID=root, ARCHIVE=root / "archive", sign=sign),
                patch.object(release, "gradle"),
                patch.object(release, "signed_by", return_value="cert"),
                patch.object(release, "loader_digest", return_value="loader"),
                patch.object(release.subprocess, "check_output", return_value="revision"),
            ):
                dest = release.build(args, root)
                self.assertEqual(dest, root / "archive/debug/5")
                self.assertEqual((dest / "app.apk").read_bytes(), (outputs / "debug.apk").read_bytes())
                self.assertNotEqual((dest / "config.pb").read_bytes(), (dest / "withdrawal.pb").read_bytes())
                (root / "retry").mkdir()
                with self.assertRaisesRegex(ValueError, "禁止覆盖"):
                    release.build(args, root / "retry")

    def test_full_proto_and_withdrawal(self):
        info = dict(version=2, versionName="1.1.0", channel="release", patchBaseId="base",
                    packageName="com.anki.loomi")
        data = release.payload(info, 0, "silent", "改进", "a"*64, 321)
        self.assertTrue(data.startswith(b"\x08\x02\x12\x051.1.0"))
        self.assertIn(b"/api/updates/files/"+b"a"*64, data)
        self.assertNotIn(b"silent", data)
        self.assertIn(b"\x70\x01", release.payload(info, 0, "silent", "改进", "a"*64, 321, True))
        self.assertIn(b"\x38\x05", release.payload(info, 5, "prompt", "修改", "a"*64, 444))

    def test_reflective_registrars_need_pinned_constructors(self):
        """保留类名或其他重载都不能保证组件可以通过无参反射创建。"""
        with tempfile.TemporaryDirectory() as tmp:
            manifest = Path(tmp) / "AndroidManifest.xml"
            seeds = Path(tmp) / "seeds.txt"
            manifest.write_text("""<manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application><service>
                <meta-data android:name="com.google.firebase.components:demo.TextRegistrar"
                    android:value="com.google.firebase.components.ComponentRegistrar"/>
                <meta-data android:name="unrelated" android:value="ignored"/>
              </service></application></manifest>""")
            seeds.write_text("demo.TextRegistrar\ndemo.TextRegistrar: TextRegistrar(int)\n")
            with self.assertRaisesRegex(ValueError, "demo.TextRegistrar"):
                release.check_registrars(manifest, seeds)
            seeds.write_text("demo.TextRegistrar\ndemo.TextRegistrar: TextRegistrar()\n")
            release.check_registrars(manifest, seeds)

    def test_monotonic_patch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/"P5").mkdir()
            with self.assertRaises(ValueError):
                release.next_folder(root, 4)
            self.assertEqual(root/"P6", release.next_folder(root, 6))

    def test_draft_upload_scope_and_redirect_rejection(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp, patch("release.http.client.HTTPSConnection") as connect:
            root = Path(tmp)
            (root / "metadata.json").write_text('{"patchVersion":0}')
            for name in ["app.apk", "config.pb", "withdrawal.pb"]:
                (root / name).write_bytes(b"signed")
            with self.assertRaises(ValueError):
                release.upload(root, "http://example.test", "draft_test")
            connect.assert_not_called()
            conn = connect.return_value
            conn.getresponse.return_value.status = 302
            with self.assertRaises(RuntimeError):
                release.upload(root, "https://example.test", "draft_test")
            conn.putrequest.assert_called_once_with("POST", "/api/v1/admin/updates/upload")
            conn.putheader.assert_any_call("Authorization", "Bearer draft_test")
            conn.close.assert_called_once()
            connect.assert_called_once()

    def test_bootstrap_digest_covers_all_local_classes_and_loader(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = Path(tmp)
            classes = app / "intermediates/javac/release/compileReleaseJavaWithJavac/classes/com/anki/loomi"
            (classes / "update").mkdir(parents=True)
            loader = app / "outputs/loomi/release/loader.sha256"
            loader.parent.mkdir(parents=True)
            loader.write_text("a" * 64)
            (classes / "Loomi.class").write_bytes(b"application")
            guard = classes / "update/PatchBoot.class"
            guard.write_bytes(b"guard")
            baseline = release.loader_digest(app, "release")
            guard.write_bytes(b"other")
            self.assertNotEqual(baseline, release.loader_digest(app, "release"))
            guard.write_bytes(b"guard")
            loader.write_text("b" * 64)
            self.assertNotEqual(baseline, release.loader_digest(app, "release"))

    def test_patch_mapping_only_extends_matching_baseline(self):
        """R8 部分调用类在基准已被内联，补丁重现时需要与包可见依赖同包。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base, out = root / "mapping.txt", root / "work"
            out.mkdir()
            base.write_bytes(b"lib.Hidden -> a:\n    int v -> b\n")
            self.assertEqual(release.patch_mapping(base, out, root), base)
            extra = root / (release.sha(base) + ".map")
            extra.write_bytes(b"lib.Caller -> patch01:\n")
            merged = release.patch_mapping(base, out, root)
            self.assertEqual(merged.read_bytes(), base.read_bytes() + extra.read_bytes())
            self.assertEqual(base.read_bytes(), b"lib.Hidden -> a:\n    int v -> b\n")
            for invalid in ("lib.Hidden -> patch01:", "lib.Other -> a:", "lib.Other -> other.a:",
                            "lib.Other -> patch02:\nlib.Duplicate -> patch02:"):
                extra.write_text(invalid + "\n")
                with self.assertRaises(ValueError):
                    release.patch_mapping(base, out, root)

    def test_patch_upload_needs_bound_evidence(self):
        """缺少证据的旧补丁不能通过重试上传绕开离线检查。"""
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp, patch("release.http.client.HTTPSConnection") as connect:
            root = Path(tmp)
            (root / "metadata.json").write_text('{"patchVersion":1}')
            for name in ["patch.apk", "config.pb", "withdrawal.pb"]:
                (root / name).write_bytes(b"unchecked")
            with self.assertRaisesRegex(ValueError, "整包"):
                release.upload(root, "https://example.test", "draft_test")
            connect.assert_not_called()

    def test_boot_record_matches_every_artifact(self):
        """同版本另一份基准、另一个候选和已超稳定窗口的重启都不能充当回滚验收。"""
        import json
        identity = dict(baseSha256="a"*64, sha256="b"*64, targetSha256="c"*64, patchVersion=2)
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp) / "boot.json"
            with self.assertRaisesRegex(ValueError, "整包"):
                release.check_boot(identity, evidence)
            runs = [{"running":2,"durationMs":elapsed,"quarantined":0} for elapsed in [15100,1000,5000]]
            runs.append({"running":0,"durationMs":16000,"quarantined":2})
            evidence.write_text(json.dumps(dict(identity=identity,starts=runs)))
            self.assertEqual(release.check_boot(identity,evidence),release.sha(evidence))
            evidence.write_text(json.dumps(dict(identity=identity,starts=runs,extra="unknown")))
            with self.assertRaisesRegex(ValueError, "整包"):
                release.check_boot(identity,evidence)
            evidence.write_text(json.dumps(dict(identity=identity,starts=runs)))
            for field in ("baseSha256","sha256","targetSha256","patchVersion"):
                with self.assertRaisesRegex(ValueError, "整包"):
                    release.check_boot({**identity,field:"d"*64},evidence)
            for change in ({1:{"durationMs":15000}},{0:{"durationMs":14999}},{3:{"quarantined":0}},
                           {3:{"running":2}},{1:{"durationMs":-1}},{2:{"durationMs":True}}):
                bad = [{**run,**change.get(i,{})} for i,run in enumerate(runs)]
                evidence.write_text(json.dumps(dict(identity=identity,starts=bad)))
                with self.assertRaisesRegex(ValueError,"整包"):
                    release.check_boot(identity,evidence)

    def test_resource_ids_are_not_reassigned(self):
        """重排文件和增加新资源允许，移除、重编号或复用 ID 直接拒绝。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            a,b=root/"base",root/"candidate"
            a.write_text("app:id/a = 0x7f000001\n")
            b.write_text("app:id/b = 0x7f000002\n" + a.read_text())
            release.check_resources(a,b)
            for invalid in ("", "app:id/a = 0x7f000002", a.read_text()*2,
                            a.read_text()+"app:id/b = 0x7f000001"):
                b.write_text(invalid)
                with self.assertRaisesRegex(ValueError, "整包"):
                    release.check_resources(a,b)
