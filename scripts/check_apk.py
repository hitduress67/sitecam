#!/usr/bin/env python3
"""Verify a built APK matches the manifest and the release promises.

Runs aapt2 dump badging/permissions on the APK and asserts package,
versionName/versionCode, SDK levels, launchable activity, label and
the exact permission set all match AndroidManifest.xml, and that the
archive carries classes.dex + the Rust native library for the
expected ABI and no key material. CI runs this on the APK it just
built (signed or throwaway — badging is identical either way); it
proves packaging, not on-device behaviour.

Usage: scripts/check_apk.py dist/SiteCam-<version>-arm64-v8a.apk [--abi arm64-v8a]
       scripts/check_apk.py --self-test   (parser test, no APK needed)
aapt2 is found via $AAPT2, $ANDROID_SDK_ROOT/$ANDROID_HOME, or
~/android-sdk (highest build-tools version).
"""
import argparse
import os
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"


def find_aapt2() -> Path | None:
    env = os.environ.get("AAPT2")
    if env and Path(env).is_file():
        return Path(env)
    roots = [
        os.environ.get("ANDROID_SDK_ROOT"),
        os.environ.get("ANDROID_HOME"),
        str(Path.home() / "android-sdk"),
    ]
    for root in roots:
        if not root:
            continue
        candidates = sorted(Path(root).glob("build-tools/*/aapt2"))
        if candidates:
            return candidates[-1]
    return None


def parse_badging(text: str) -> dict:
    """Parse `aapt2 dump badging` output into the fields we assert."""
    out = {}
    package = re.search(
        r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'",
        text,
        re.M,
    )
    if package:
        out["package"], out["version_code"], out["version_name"] = package.groups()
    for key, pattern in [
        # aapt2 <=34 prints sdkVersion, newer prints minSdkVersion.
        ("sdk", r"^(?:sdkVersion|minSdkVersion):'([^']+)'"),
        ("target_sdk", r"^targetSdkVersion:'([^']+)'"),
        ("label", r"^application-label:'([^']+)'"),
        ("launchable", r"^launchable-activity: name='([^']+)'"),
        ("native_code", r"^native-code: (.+)$"),
    ]:
        match = re.search(pattern, text, re.M)
        if match:
            out[key] = match.group(1)
    out["native_code"] = re.findall(r"'([^']+)'", out.get("native_code", ""))
    return out


def parse_permissions(text: str) -> set:
    return set(re.findall(r"^uses-permission: name='([^']+)'", text, re.M))


def manifest_facts() -> dict:
    root = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
    sdk = root.find("uses-sdk")
    return {
        "package": root.get("package"),
        "version_name": root.get(f"{ANDROID}versionName"),
        "version_code": root.get(f"{ANDROID}versionCode"),
        "sdk": sdk.get(f"{ANDROID}minSdkVersion"),
        "target_sdk": sdk.get(f"{ANDROID}targetSdkVersion"),
        "permissions": {
            el.get(f"{ANDROID}name") for el in root.findall("uses-permission")
        },
    }


def check_apk(apk: Path, abi: str) -> list:
    errors = []
    if not apk.is_file():
        return [f"APK not found: {apk}"]
    aapt2 = find_aapt2()
    if aapt2 is None:
        return [
            "aapt2 not found (set AAPT2 or ANDROID_SDK_ROOT, or install "
            "build-tools under ~/android-sdk)"
        ]
    facts = manifest_facts()

    badging = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk)],
        capture_output=True,
        text=True,
    )
    if badging.returncode != 0:
        return [f"aapt2 dump badging failed: {badging.stderr.strip()[:300]}"]
    got = parse_badging(badging.stdout)
    for key in ("package", "version_name", "version_code", "sdk", "target_sdk"):
        if got.get(key) != facts[key]:
            errors.append(f"badging {key}={got.get(key)!r} != manifest {facts[key]!r}")
    expected_launchable = facts["package"] + ".MainActivity"
    if got.get("launchable") != expected_launchable:
        errors.append(
            f"launchable-activity {got.get('launchable')!r} != {expected_launchable!r}"
        )
    if got.get("label") != "SiteCam":
        errors.append(f"application-label {got.get('label')!r} != 'SiteCam'")
    if abi not in got.get("native_code", []):
        errors.append(f"native-code {got.get('native_code')} lacks {abi}")

    perms = subprocess.run(
        [str(aapt2), "dump", "permissions", str(apk)],
        capture_output=True,
        text=True,
    )
    if perms.returncode != 0:
        errors.append(f"aapt2 dump permissions failed: {perms.stderr.strip()[:300]}")
    else:
        apk_permissions = parse_permissions(perms.stdout)
        if apk_permissions != facts["permissions"]:
            errors.append(
                "APK permissions differ from manifest: "
                f"extra={sorted(apk_permissions - facts['permissions'])} "
                f"missing={sorted(facts['permissions'] - apk_permissions)}"
            )

    try:
        with zipfile.ZipFile(apk) as archive:
            infos = archive.infolist()
    except zipfile.BadZipFile:
        return errors + [f"{apk} is not a zip/APK"]
    names = [info.filename for info in infos]
    for required in ("AndroidManifest.xml", "classes.dex", f"lib/{abi}/libsitecam.so"):
        if required not in names:
            errors.append(f"APK missing {required}")
    for name in names:
        if name.lower().endswith((".keystore", ".jks", ".pem", ".key")):
            errors.append(f"key material inside APK: {name}")
    errors.extend(check_entries(apk, infos, abi))
    return errors


def data_offset(apk: Path, info: zipfile.ZipInfo) -> int:
    """Offset of an entry's data in the file (local header parsed
    directly: zipalign pads via the *local* extra field, which
    the central directory does not reliably mirror)."""
    with open(apk, "rb") as fh:
        fh.seek(info.header_offset)
        header = fh.read(30)
    if len(header) < 30 or header[:4] != b"PK\x03\x04":
        return -1
    name_len, extra_len = struct.unpack("<HH", header[26:30])
    return info.header_offset + 30 + name_len + extra_len


def check_entries(apk: Path, infos, abi: str) -> list:
    """Packaging contract build.sh + manifest rely on:
    extractNativeLibs=false and useEmbeddedDex=true only work
    when the .so and classes.dex are stored uncompressed, the
    .so page-aligned (16 KiB for current devices, 4 KiB floor),
    and there is exactly one dex. Directory entries and
    duplicates are pure waste/confusion.
    """
    errors = []
    names = [info.filename for info in infos]
    if len(names) != len(set(names)):
        errors.append(f"duplicate APK entries: {sorted(names)}")
    for info in infos:
        if info.filename.endswith("/"):
            errors.append(f"directory entry in APK: {info.filename}")
    dexes = [n for n in names if re.fullmatch(r"classes\d*\.dex", n)]
    if dexes != ["classes.dex"]:
        errors.append(
            f"expected exactly one classes.dex (useEmbeddedDex), got {dexes}"
        )
    by_name = {info.filename: info for info in infos}
    for name in ("classes.dex", "resources.arsc", f"lib/{abi}/libsitecam.so"):
        info = by_name.get(name)
        if info is not None and info.compress_type != zipfile.ZIP_STORED:
            errors.append(
                f"{name} must be stored uncompressed "
                f"(compress_type={info.compress_type}); the manifest "
                "mmaps it directly from the APK"
            )
    so = by_name.get(f"lib/{abi}/libsitecam.so")
    if so is not None:
        offset = data_offset(apk, so)
        if offset < 0 or offset % 4096 != 0:
            errors.append(
                f"libsitecam.so data offset {offset} is not "
                "4 KiB-aligned; extractNativeLibs=false cannot mmap it"
            )
        elif offset % 16384 != 0:
            print(
                "check_apk: WARNING: libsitecam.so is 4 KiB- but not "
                "16 KiB-aligned (old zipalign?); 16 KiB-page devices "
                "may refuse it with extractNativeLibs=false",
                file=sys.stderr,
            )
    other_libs = [
        n for n in names if n.startswith("lib/") and n != f"lib/{abi}/libsitecam.so"
    ]
    if other_libs:
        errors.append(f"unexpected native libraries in APK: {other_libs}")
    return errors


def self_test() -> int:
    badging = parse_badging(
        "package: name='io.github.hitduress67.sitecam' versionCode='10200' "
        "versionName='1.2.0' platformBuildVersionName='14'\n"
        "minSdkVersion:'26'\n"
        "targetSdkVersion:'34'\n"
        "application-label:'SiteCam'\n"
        "launchable-activity: name='io.github.hitduress67.sitecam.MainActivity' "
        "label='' icon=''\n"
        "native-code: 'arm64-v8a'\n"
    )
    assert badging["package"] == "io.github.hitduress67.sitecam", badging
    assert badging["version_code"] == "10200", badging
    assert badging["native_code"] == ["arm64-v8a"], badging
    perms = parse_permissions(
        "package: io.github.hitduress67.sitecam\n"
        "uses-permission: name='android.permission.INTERNET'\n"
        "uses-permission: name='android.permission.CAMERA' maxSdkVersion='34'\n"
    )
    assert perms == {
        "android.permission.INTERNET",
        "android.permission.CAMERA",
    }, perms
    # Entry-contract checks against synthetic infos (no APK file
    # needed for the non-alignment rules).
    def fake(name, compress_type=zipfile.ZIP_STORED):
        info = zipfile.ZipInfo(name)
        info.compress_type = compress_type
        info.header_offset = 0
        return info

    good = [
        fake("AndroidManifest.xml", zipfile.ZIP_DEFLATED),
        fake("classes.dex"),
        fake("resources.arsc"),
        fake("lib/arm64-v8a/libsitecam.so"),
    ]
    # data_offset reads the local header; point it at this script
    # (not a zip) so alignment reports -1 — filter that one out.
    errs = [
        e
        for e in check_entries(Path(__file__), good, "arm64-v8a")
        if "not" not in e or "aligned" not in e
    ]
    assert errs == [], errs
    bad = good + [fake("classes2.dex"), fake("lib/")]
    errs = check_entries(Path(__file__), bad, "arm64-v8a")
    assert any("classes2.dex" in e for e in errs), errs
    assert any("directory entry" in e for e in errs), errs
    compressed = [fake("classes.dex", zipfile.ZIP_DEFLATED)]
    errs = check_entries(Path(__file__), compressed, "arm64-v8a")
    assert any("stored uncompressed" in e for e in errs), errs
    print("check_apk: self-test ok")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", nargs="?", type=Path)
    parser.add_argument("--abi", default="arm64-v8a")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.apk is None:
        parser.error("give an APK path (or --self-test)")
    errors = check_apk(args.apk, args.abi)
    if errors:
        for error in errors:
            print(f"check_apk: FAIL: {error}", file=sys.stderr)
        return 1
    print(f"check_apk: ok ({args.apk}, {args.abi}, badging/permissions/contents match manifest)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
