"""Read-only checks shared by patch preparation, approval and upload."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


def require(ok, message):
    """任何一项缺证据或不兼容都须显式退回整包。"""
    if not ok:
        raise ValueError(message + "，请改发整包")


def resource_ids(path):
    """拒绝同名多值、不同资源共用编号或空映射。"""
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        name, _, value = line.rpartition(" = ")
        require(name and name not in values and re.fullmatch("0x[0-9a-f]{8}", value), "资源 ID 表无效")
        values[name] = value
    require(values and len(set(values.values())) == len(values), "资源 ID 为空或冲突")
    return values


def check_resources(original, current):
    """新增资源可以分配新 ID，既有资源必须逐个保留。"""
    require(resource_ids(original).items() <= resource_ids(current).items(), "基准资源 ID 变化")


def dump(apk, kind, *args):
    """使用 Android SDK 从签名文件本身读取打包后的资源和清单。"""
    tool = os.environ.get("AAPT2") or shutil.which("aapt2")
    if not tool:
        tools = sorted((Path(os.environ["ANDROID_HOME"]) / "build-tools").glob("*/aapt2"))
        require(tools, "缺少 aapt2")
        tool = tools[-1]
    return subprocess.check_output([tool, "dump", kind, apk, *args], text=True, encoding="utf-8")


def inspect_apk(apk, ids, info):
    """核对软件包身份、实际保留的资源编号，并返回反射入口和真实打包的资源集合。"""
    package = info["packageName"]
    badging = dump(apk, "badging")
    require(badging.startswith(f"package: name='{package}' versionCode='{info['version']}' "
                              f"versionName='{info['versionName']}' "), "APK 包名或版本不匹配")
    mapping = resource_ids(ids)
    resources = re.findall(r"^    resource (0x[0-9a-f]+) (\S+)", dump(apk, "resources"), re.M)
    require(resources and all(mapping.get(f"{package}:{name}") == value for value, name in resources),
            "APK 资源与稳定 ID 表不匹配")
    xml = dump(apk, "xmltree", "--file", "AndroidManifest.xml")
    metadata = re.split(r"^\s*E: meta-data\b", xml, flags=re.M)[1:]
    entries = {}
    for element in metadata:
        attributes = re.split(r"^\s*E:", element, maxsplit=1, flags=re.M)[0]
        fields = dict(re.findall(r':(name|value)\(0x[0-9a-f]+\)="([^"]+)"', attributes))
        if "name" in fields and "value" in fields:
            entries[fields["name"]] = fields["value"]
    require(entries.get("TINKER_ID") == info["patchBaseId"], "清单基准 ID 不匹配")
    prefix = "com.google.firebase.components:"
    names = sorted(key[len(prefix):] for key, value in entries.items()
                   if key.startswith(prefix) and value == "com.google.firebase.components.ComponentRegistrar")
    require(len(names) == xml.count('"com.google.firebase.components.ComponentRegistrar" (Raw:'), "反射入口不完整")
    return names, set(resources)


def check_boot(identity, evidence):
    """核对验收人提供的四次真实启动观察记录。离线合成不产生启动证明。"""
    require(evidence.is_file(), "缺少启动和回滚核验记录")
    require(evidence.stat().st_size <= 8192, "验收记录过大")
    raw = evidence.read_bytes()
    record = json.loads(raw)
    require(isinstance(record, dict) and set(record) == {"identity", "starts"}
            and record["identity"] == identity, "验收对象不匹配")
    starts = record.get("starts")
    require(isinstance(starts, list) and len(starts) == 4, "缺少启动和回滚记录")
    for index, run in enumerate(starts):
        require(isinstance(run, dict) and set(run) == {"running", "quarantined", "durationMs"}
                and all(type(value) is int and value >= 0 for value in run.values()), "启动记录无效")
        stable = index in (0, 3)
        patch = identity["patchVersion"]
        require((run["durationMs"] >= 15000) == stable and
                run["running"] == (0 if index == 3 else patch) and
                run["quarantined"] == (patch if index == 3 else 0), "补丁启动或隔离回滚未通过")
    return hashlib.sha256(raw).hexdigest()
