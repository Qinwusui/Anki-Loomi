#!/usr/bin/env python3
"""Build and archive a signed baseline or a cumulative patch. Never publish."""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET
import zipfile

if __package__:
    from .patch_checks import check_boot, check_resources, inspect_apk, require
else:
    from patch_checks import check_boot, check_resources, inspect_apk, require

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parents[1]
ANDROID = ROOT / "android"
ARCHIVE = ROOT / "update-archive"
TEMP = ROOT / "temp"


def uint(value):
    """Encode a non-negative protobuf varint."""
    if not 0 <= value < 1 << 63:
        raise ValueError("版本或大小越界")
    prefix = bytearray()
    while value > 127:
        prefix.append(128 | (value & 127))
        value >>= 7
    return bytes(prefix) + bytes([value])


def encode(fields):
    """Only strings, bytes and positive counters occur in docs/update.proto."""
    out = bytearray()
    for tag, data in enumerate(fields, 1):
        if not data:
            continue
        if isinstance(data, int):
            out.extend(uint(tag << 3) + uint(data))
        else:
            raw = data.encode() if isinstance(data, str) else data
            out.extend(uint(tag << 3 | 2) + uint(len(raw)) + raw)
    return bytes(out)


def payload(info, patch, mode, notes, digest, size, withdrawn=False):
    file = ["/api/updates/files/" + digest, size, digest]
    empty = ["", 0, ""]
    return encode([info["version"], info["versionName"], *(empty if patch else file),
                   notes, patch, info["patchBaseId"], *(file if patch else empty),
                   mode if patch else "", info["channel"], withdrawn, info["packageName"],
                   info.get("verificationSha256") if patch else None])


def next_folder(root, number):
    if not 0 < number <= 2147483647 or any(int(p.name[1:]) >= number for p in root.glob("P*")
                                           if p.name[1:].isdecimal()):
        raise ValueError("补丁编号必须递增")
    return root / f"P{number}"


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def patch_mapping(base, work, overrides):
    """只为指定 R8 基准补齐缺失的类名，不改变既有类或成员的映射。"""
    extra = overrides / (sha(base) + ".map")
    if not extra.is_file():
        return base
    sources, targets = set(), set()
    with base.open(encoding="utf-8") as lines:
        for line in lines:
            if line.startswith((" ", "#")) or " -> " not in line:
                continue
            source, target = line.rstrip().removesuffix(":").split(" -> ", 1)
            sources.add(source)
            targets.add(target)
    additions = extra.read_text(encoding="utf-8").splitlines()
    for line in additions:
        match = re.fullmatch(r"([\w.$-]+) -> ([A-Za-z_$][\w$]*):", line)
        if not match or match[1] in sources or match[2] in targets:
            raise ValueError(f"补丁类名映射非法或冲突 {line}")
        sources.add(match[1])
        targets.add(match[2])
    merged = work / "combined.map"
    shutil.copyfile(base, merged)
    with merged.open("ab+") as stream:
        if stream.tell():
            stream.seek(-1, os.SEEK_END)
            if stream.read(1) != b"\n":
                stream.write(b"\n")
        stream.write(("\n".join(additions) + "\n").encode("utf-8"))
    return merged


def loader_digest(app, channel):
    """Bind the pre-R8 Java entry points and the resolved Tinker loader to the signed baseline."""
    compiled = app / "intermediates/javac" / channel / f"compile{channel.capitalize()}JavaWithJavac/classes/com/anki/loomi"
    library = (app / "outputs/loomi" / channel / "loader.sha256").read_text().strip()
    if not re.fullmatch("[a-f0-9]{64}", library):
        raise ValueError("加载器摘要无效")
    digest = hashlib.sha256(bytes.fromhex(library))
    for stem in ("Loomi", "update/PatchBoot"):
        primary = compiled / (stem + ".class")
        for file in [primary, *sorted(primary.parent.glob(primary.stem + "$*.class"))]:
            digest.update(file.name.encode() + bytes.fromhex(sha(file)))
    return digest.hexdigest()


def gradle(*args):
    subprocess.run(["bash", "gradlew", *args], cwd=ANDROID, check=True)


def check_registrars(manifest, seeds):
    """按实际打包清单核对 R8 保留的无参构造方法，覆盖所有按名称发现的 Firebase 组件。"""
    android = "{http://schemas.android.com/apk/res/android}"
    prefix = "com.google.firebase.components:"
    registrars = {
        item.get(android + "name", "")[len(prefix):]
        for item in ET.parse(manifest).iter("meta-data")
        if item.get(android + "value") == "com.google.firebase.components.ComponentRegistrar"
        and item.get(android + "name", "").startswith(prefix)
    }
    kept = set(seeds.read_text(encoding="utf-8").splitlines())
    missing = sorted(name for name in registrars if f"{name}: {name.split('.')[-1]}()" not in kept)
    if missing:
        raise ValueError("R8 未保留组件无参构造方法 " + ", ".join(missing))


def signed_by(apk):
    """Require a single signer and verify the APK before using it as a baseline."""
    tool = shutil.which("apksigner")
    if not tool:
        sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools"
        tool = sorted(sdk.glob("*/apksigner"))[-1]
    report = subprocess.check_output([tool, "verify", "--print-certs", apk], text=True)
    matches = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})", report)
    if len(matches) != 1:
        raise ValueError("必须是单一签名的 APK")
    return matches[0]


def sign(info, directory, *extra):
    subprocess.run(["java", TOOLS / "Sign.java", info["channel"], info["certificate"],
                    directory, *extra], check=True)


def audit(base, candidate=None):
    """只读核验一份明确指定的基准，补丁和目标整包必须与其逐项匹配。"""
    try:
        return audit_files(base.resolve(), candidate.resolve() if candidate else None)
    except (OSError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as error:
        raise ValueError(f"无法核验 {base}，请改发整包") from error


def audit_files(base, candidate):
    """绑定签名证书、实际清单、资源、DEX 与原始 APK 摘要，不能以版本号代替身份。"""
    saved = json.loads((base / "metadata.json").read_text())
    original = base / "app.apk"
    require(saved["patchVersion"] == 0 and sha(original) == saved["sha256"]
            and saved["certificate"] == sha(base / "cert.der") == signed_by(original)
            and saved["patchBaseId"] == f"loomi-{saved['channel']}-{saved['buildId']}"
            and re.fullmatch("[a-f0-9]{64}", saved["loaderDigest"]), "基准身份不匹配")
    names, packed = inspect_apk(original, base / "ids.txt", saved)
    patch = target = ""
    if candidate:
        info = json.loads((candidate / "metadata.json").read_text())
        patch = candidate / "patch.apk"
        require(all(saved[key] == info[key] for key in (
            "version", "versionName", "packageName", "channel", "buildId", "patchBaseId",
            "certificate", "loaderDigest")) and info["patchVersion"] > 0
            and sha(patch) == info["sha256"] and sha(candidate / "cert.der") == saved["certificate"],
            "补丁身份不匹配")
        check_resources(base / "ids.txt", candidate / "ids.txt")
        if (candidate / "target.apk").is_file():
            target = candidate / "target.apk"
            require(info["baseSha256"] == saved["sha256"] and sha(target) == info["targetSha256"]
                    and signed_by(target) == saved["certificate"], "目标整包不匹配")
            target_names, target_packed = inspect_apk(target, candidate / "ids.txt", saved)
            require(names == target_names, "目标整包反射入口变化")
            # R8 can remove packaged resources while stableIds still reserves their IDs.
            require(packed <= target_packed, "目标整包缺少基准资源或编号变化")
    gradle("--offline", "--max-workers=1", "-p", str(TOOLS / "patcher"), "auditPatch",
           f"-PbaseFolder={base}", f"-PpatchFile={patch}", f"-PtargetApk={target}",
           f"-PbaseId={saved['patchBaseId']}", "-Pregistrars=" + ",".join(names))
    if candidate:
        require(target, "缺少目标整包")
        return {key: info[key] for key in ("baseSha256", "targetSha256", "sha256", "certificate",
                "version", "versionName", "packageName", "channel", "buildId", "patchBaseId",
                "loaderDigest", "patchVersion", "revision")}
    return saved


def verify_evidence(folder, identity):
    """按签发时的归档记录重验每个启动窗口及对应文件摘要。"""
    metadata = json.loads((folder / "metadata.json").read_text())
    require(metadata.get("verificationSha256") == check_boot(identity, folder / "boot.json"),
            "核验记录已变化")


def approve(args, work):
    """只对手工验收的同一份候选签发配置，避免重新构建引入新的补丁字节。"""
    base = ARCHIVE / args.channel / str(args.base)
    dest = next_folder(base, args.number)
    out = work / "signed"
    out.mkdir()
    for name in ["target.apk", "patch.apk", "cert.der", "metadata.json", "ids.txt", "mapping.txt"]:
        if name != "mapping.txt" or args.channel == "release":
            shutil.copyfile(args.candidate / name, out / name)
    info = audit(base, out)
    require(info["version"] == args.base and info["channel"] == args.channel
            and info["patchVersion"] == args.number, "候选编号或渠道不匹配")
    evidence = out / "boot.json"
    shutil.copyfile(args.evidence, evidence)
    info.update(filename="patch.apk", verificationSha256=check_boot(info, evidence))
    return archive(info, args, out, dest)


def build(args, work):
    """Produce a fresh immutable archive; patch inputs always reference the original APK."""
    variant = args.channel.capitalize()
    root = ARCHIVE / args.channel
    patch = args.command == "patch"
    number = args.number if patch else 0
    base = root / str(args.base) if patch else None
    out = work / "signed"
    out.mkdir()
    params = ["-PloomiArm64=true"]
    if patch:
        dest = next_folder(base, number)
        saved = audit(base)
        identifier = saved["buildId"]
        mapping = work / "mapping"
        mapping.mkdir()
        shutil.copyfile(base / "ids.txt", mapping / "ids.txt")
        if args.channel == "release":
            names = patch_mapping(base / "mapping.txt", mapping, TOOLS / "patch-mappings")
            (mapping / "apply.pro").write_text(f"-applymapping '{names}'\n", encoding="utf-8")
        params.append(f"-PloomiMapping={mapping}")
    else:
        identifier = secrets.token_hex(12)
    gradle("-I", str(TOOLS / "loader.gradle"), *params, f"-PloomiBase={identifier}",
           f"-PloomiChannel={args.channel}", f":app:assemble{variant}", ":app:recordUpdateLoader")
    app = ANDROID / "app/build"
    if args.channel == "release":
        manifest = app / "intermediates/packaged_manifests/release/processReleaseManifestForPackage/AndroidManifest.xml"
        check_registrars(manifest, app / "outputs/mapping/release/seeds.txt")
    outputs = app / "outputs/apk" / args.channel
    data = json.loads((outputs / "output-metadata.json").read_text())
    entry, = data["elements"]
    apk = outputs / entry["outputFile"]
    with zipfile.ZipFile(apk) as archive:
        if {p.split("/")[1] for p in archive.namelist() if p.startswith("lib/")} != {"arm64-v8a"}:
            raise ValueError("需要 ARM64 单架构包")
    info = dict(version=entry["versionCode"], versionName=entry["versionName"],
                packageName=data["applicationId"], channel=args.channel, buildId=identifier,
                patchBaseId=f"loomi-{args.channel}-{identifier}", certificate=signed_by(apk),
                loaderDigest=loader_digest(app, args.channel))
    if patch:
        if info["loaderDigest"] != saved.get("loaderDigest"):
            raise ValueError("加载器、启动保护或基准记录已变化，请发布完整包")
        if any(info[k] != saved[k] for k in info):
            raise ValueError("版本号、签名或渠道已变化，请生成新基准包")
        unsigned = work / "diff"
        gradle("-p", str(TOOLS / "patcher"), "run", f"-PoldApk={base / 'app.apk'}",
               f"-PnewApk={apk}", f"-Poutput={unsigned}",
               f"-PbaseLoader={saved['loaderDigest']}", f"-PcurrentLoader={info['loaderDigest']}")
        sign(info, out, unsigned / "patch_unsigned.apk")
        bundle = out / "patch.apk"
    else:
        dest = root / str(info["version"])
        if dest.exists():
            raise ValueError("基准版本已归档，禁止覆盖")
        bundle = out / "app.apk"
        shutil.copyfile(apk, bundle)
    if args.channel == "release":
        shutil.copyfile(app / "outputs/mapping/release/mapping.txt", out / "mapping.txt")
    ids = app / "intermediates/stable_resource_ids_file" / args.channel / f"process{variant}Resources/stableIds.txt"
    shutil.copyfile(ids, out / "ids.txt")
    info.update(sha256=sha(bundle), patchVersion=number, filename=bundle.name,
                revision=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip())
    if patch:
        # No config is signed before validation. Keep the exact candidate
        # outside the immutable archive for the owner's subsequent boot test.
        shutil.copyfile(apk, out / "target.apk")
        shutil.copyfile(base / "cert.der", out / "cert.der")
        info.update(baseSha256=saved["sha256"], targetSha256=sha(apk))
        (out / "metadata.json").write_text(json.dumps(info, indent=2))
        identity = audit(base, out)
        (out / "identity.json").write_text(json.dumps(identity, indent=2))
        candidate = TEMP / ("patch-" + info["sha256"])
        require(not candidate.exists(), "候选目录已存在")
        out.rename(candidate)
        raise ValueError(f"仅保留待验收候选 {candidate}，无启动回滚证据请改发整包")
    return archive(info, args, out, dest)


def archive(info, args, out, dest):
    """已通过核验才写入不可变归档。"""
    number = info["patchVersion"]
    bundle = out / info["filename"]
    for name in ["config", "withdrawal"]:
        raw = payload(info, number, args.mode, args.notes, info["sha256"], bundle.stat().st_size, name == "withdrawal")
        (out / (name + ".raw")).write_bytes(raw)
    sign(info, out)
    for name in ["config", "withdrawal"]:
        fields = [out / (name + ".raw"), out / (name + ".sig"), out / "cert.der"]
        (out / (name + ".pb")).write_bytes(encode([f.read_bytes() for f in fields]))
        for f in fields[:2]:
            f.unlink()
    (out / "metadata.json").write_text(json.dumps(info, indent=2) + "\n")
    dest.parent.mkdir(parents=True, exist_ok=True)
    out.rename(dest)
    return dest


def upload(folder, endpoint, token):
    """Stream multipart to one HTTPS origin. Never follow a redirect with credentials."""
    origin = urlsplit(endpoint)
    if origin.scheme != "https" or not origin.hostname or origin.username or origin.path.strip("/") or origin.query or origin.fragment:
        raise ValueError("发布地址必须是 HTTPS 站点根地址")
    if not token or "\n" in token or "\r" in token:
        raise ValueError("无效上传凭据")
    info = json.loads((folder / "metadata.json").read_text())
    if info["patchVersion"]:
        require(info.get("verificationSha256"), "缺少补丁核验记录")
        identity = audit(folder.parent, folder)
        verify_evidence(folder, identity)
    boundary = secrets.token_hex(20)
    parts = []
    for key, filename in [("config", "config.pb"), ("withdrawal", "withdrawal.pb"),
                          ("file", "patch.apk" if info["patchVersion"] else "app.apk")]:
        header = (f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"; filename="{filename}"\r\n'
                  'Content-Type: application/octet-stream\r\n\r\n').encode()
        parts.append((header, folder / filename))
    end = f"--{boundary}--\r\n".encode()
    size = sum(len(h) + p.stat().st_size + 2 for h, p in parts) + len(end)
    conn = http.client.HTTPSConnection(origin.hostname, origin.port, timeout=300)
    try:
        conn.putrequest("POST", "/api/v1/admin/updates/upload")
        conn.putheader("Authorization", "Bearer " + token)
        conn.putheader("Content-Type", "multipart/form-data; boundary=" + boundary)
        conn.putheader("Content-Length", str(size))
        conn.endheaders()
        for header, path in parts:
            conn.send(header)
            with path.open("rb") as stream:
                conn.send(stream)
            conn.send(b"\r\n")
        conn.send(end)
        response = conn.getresponse()
        if response.status not in (200, 201):
            raise RuntimeError(f"草稿上传失败 HTTP {response.status}，本地归档仍可重试")
    finally:
        conn.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["full", "patch", "upload"])
    parser.add_argument("--channel", choices=["release", "debug"], default="release")
    parser.add_argument("--base", type=int)
    parser.add_argument("--number", type=int, default=0)
    parser.add_argument("--mode", choices=["silent", "prompt", "force"], default="silent")
    parser.add_argument("--notes", default="")
    parser.add_argument("--local", action="store_true")
    parser.add_argument("--candidate", type=Path)
    parser.add_argument("--evidence", type=Path)
    args = parser.parse_args()
    if (args.candidate or args.evidence) and (args.command != "patch" or not args.candidate or not args.evidence):
        parser.error("核验补丁须同时提供 --candidate 和 --evidence，无法验证请改发整包")
    if args.command != "full" and (not args.base or args.base < 1):
        parser.error("请指定 --base 基准 versionCode")
    if args.command != "upload" and (not args.notes.strip() or len(args.notes.encode()) > 8192):
        parser.error("请提供 --notes 更新说明，最多 8192 字节")
    if args.command == "upload":
        dest = ARCHIVE / args.channel / str(args.base)
        if args.number:
            dest /= f"P{args.number}"
    else:
        config = ROOT / "keystore.properties"
        os.environ.setdefault("LOOMI_KEYSTORE_PROPERTIES", str(config if config.exists() else ANDROID / config.name))
        TEMP.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=TEMP) as work:
            try:
                dest = approve(args, Path(work)) if args.candidate else build(args, Path(work))
            except (OSError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as error:
                if args.command == "patch":
                    parser.error(f"{error}，未签发补丁配置，请改发整包")
                raise
    if not args.local or args.command == "upload":
        token = os.environ.get("LOOMI_UPLOAD_TOKEN") or (ROOT / ".update-token").read_text().strip()
        upload(dest, os.environ["LOOMI_UPLOAD_ORIGIN"], token)


if __name__ == "__main__":
    main()
