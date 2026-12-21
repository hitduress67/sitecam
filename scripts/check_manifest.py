#!/usr/bin/env python3
"""Audit AndroidManifest.xml against SiteCam's documented promises.

Asserts the exact permission set (adding a permission must be a
deliberate change here, in the manifest comments and in the README
privacy table, all in one commit), that INTERNET cannot quietly grow
a hardcoded endpoint (the only server is the one the user
configures), and that no component is exported by accident.

Stdlib only. Exit 0 = pass, 1 = failures listed on stderr.
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
ANDROID = "{http://schemas.android.com/apk/res/android}"

# The complete, documented permission set. Rationale per permission
# lives in the manifest comments and README "Privacy & permissions".
EXPECTED_PERMISSIONS = {
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.RECORD_AUDIO",
    "android.permission.CAMERA",
    "android.permission.USE_BIOMETRIC",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
}

# Hosts that may appear as literals in source: documentation/example
# domains in tests and UI hints, plus XML namespace identifiers
# (never fetched). Anything else is a hardcoded endpoint, which
# breaks the own-server-only promise.
ALLOWED_HOSTS = {
    "schemas.android.com",  # manifest xmlns
    "www.w3.org",  # XML namespaces
    "s3.amazonaws.com",  # ListObjectsV2 xmlns in parser tests
}


def host_allowed(host: str) -> bool:
    return (
        host in ALLOWED_HOSTS
        or host.endswith(".example")
        or host.endswith(".example.com")
        or host.endswith(".example.org")
        or host.endswith(".example.co.uk")
        or host in {"example.com", "example.org", "example.co.uk"}
    )


def main() -> int:
    errors = []
    tree = ET.parse(MANIFEST)
    root = tree.getroot()

    if root.get("package") != "io.github.hitduress67.sitecam":
        errors.append(f"unexpected package: {root.get('package')!r}")

    sdk = root.find("uses-sdk")
    if sdk is None or sdk.get(f"{ANDROID}minSdkVersion") != "26":
        errors.append("minSdkVersion must be 26")
    if sdk is None or sdk.get(f"{ANDROID}targetSdkVersion") != "34":
        errors.append("targetSdkVersion must be 34 (update deliberately)")

    permissions = [
        el.get(f"{ANDROID}name") for el in root.findall("uses-permission")
    ]
    if len(permissions) != len(set(permissions)):
        errors.append(f"duplicate permissions: {permissions}")
    if set(permissions) != EXPECTED_PERMISSIONS:
        errors.append(
            "permission set changed: "
            f"added={sorted(set(permissions) - EXPECTED_PERMISSIONS)} "
            f"removed={sorted(EXPECTED_PERMISSIONS - set(permissions))} "
            "(update EXPECTED_PERMISSIONS, manifest comments and the "
            "README privacy table together)"
        )

    for feature in root.findall("uses-feature"):
        if feature.get(f"{ANDROID}required") != "false":
            errors.append(
                f"uses-feature {feature.get(f'{ANDROID}name')} must be "
                "required=false (app must install without it)"
            )

    app = root.find("application")
    if app is None:
        errors.append("no <application> element")
        app = ET.Element("application")
    if app.get(f"{ANDROID}allowBackup") != "false":
        errors.append("allowBackup must stay false (credentials are device-bound)")
    if app.get(f"{ANDROID}debuggable") == "true":
        errors.append("debuggable must not be true in the shipped manifest")
    # Cleartext must stay ON, deliberately: the only endpoint is
    # the user-configured server (hardcoded hosts fail below), a
    # plain-http LAN server is a supported warned choice, and
    # targetSdk 34 defaults cleartext off, which makes
    # HttpURLConnection throw on every http:// upload. Turning
    # this off is a product decision to drop http servers, not
    # a hardening drive-by.
    if app.get(f"{ANDROID}usesCleartextTraffic") != "true":
        errors.append(
            "usesCleartextTraffic must be true while http:// "
            "user servers are supported (see manifest comment)"
        )
    # Packaging contract with build.sh: .so and dex are stored
    # uncompressed and page-aligned for direct mmap.
    if app.get(f"{ANDROID}extractNativeLibs") != "false":
        errors.append(
            "extractNativeLibs must be false (build.sh stores the "
            ".so page-aligned; extracting it wastes install size)"
        )
    if app.get(f"{ANDROID}useEmbeddedDex") != "true":
        errors.append(
            "useEmbeddedDex must be true (build.sh stores "
            "classes.dex uncompressed for direct mmap, API 29+)"
        )
    if app.get(f"{ANDROID}supportsRtl") != "true":
        errors.append("supportsRtl must be true")
    if app.get(f"{ANDROID}largeHeap") == "true":
        errors.append(
            "largeHeap must not be true; bitmap work fits the "
            "normal heap and largeHeap hurts GC/startup for all"
        )

    # Package-visibility queries the code actually resolves:
    # speech recogniser (activity + service), barcode scanner,
    # system camera, maps, calendar insert, document picker.
    query_actions = {
        el.get(f"{ANDROID}name")
        for intent in root.findall("queries/intent")
        for el in intent.findall("action")
    }
    for action in (
        "android.speech.action.RECOGNIZE_SPEECH",
        "android.speech.RecognitionService",
        "com.google.zxing.client.android.SCAN",
        "android.media.action.IMAGE_CAPTURE",
        "android.media.action.VIDEO_CAPTURE",
        "android.intent.action.VIEW",
        "android.intent.action.INSERT",
        "android.intent.action.OPEN_DOCUMENT",
    ):
        if action not in query_actions:
            errors.append(f"<queries> missing action {action}")

    # configChanges is deliberately narrow (see manifest comment):
    # font scale/locale/uiMode/density/fold changes must recreate
    # activities so programmatic layouts re-measure.
    for el in app.findall("activity"):
        if el.get(f"{ANDROID}configChanges") != (
            "orientation|screenSize|keyboardHidden"
        ):
            errors.append(
                f"activity {el.get(f'{ANDROID}name')} configChanges "
                "must stay orientation|screenSize|keyboardHidden "
                "(widening it makes layouts go stale; update the "
                "manifest comment and this check together)"
            )
    main = next(
        (
            el
            for el in app.findall("activity")
            if el.get(f"{ANDROID}name") == ".MainActivity"
        ),
        None,
    )
    if main is None or main.get(f"{ANDROID}launchMode") != "singleTop":
        errors.append(
            "MainActivity launchMode must be singleTop "
            "(launcher/notification re-entry reuses its state)"
        )

    # Exported surface: the launcher activity only, everything else
    # explicitly not exported. No implicit exported components.
    exported = []
    manifest_activities = set()
    for tag in ("activity", "activity-alias", "service", "receiver", "provider"):
        for el in app.findall(tag):
            name = el.get(f"{ANDROID}name")
            value = el.get(f"{ANDROID}exported")
            if value is None:
                errors.append(f"{tag} {name} has no explicit android:exported")
            elif value == "true":
                exported.append((tag, name))
            if tag == "activity":
                manifest_activities.add(name.lstrip("."))
            if tag == "provider" and value != "false":
                errors.append(f"provider {name} must be exported=false")
            if tag == "service" and el.get(f"{ANDROID}foregroundServiceType") != "dataSync":
                errors.append(f"service {name} must declare foregroundServiceType=dataSync")
    if exported != [("activity", ".MainActivity")]:
        errors.append(f"exported components must be only .MainActivity, got {exported}")

    # Every manifest activity has a source file and vice versa, so a
    # renamed/added screen cannot drift from the manifest.
    java_dir = ROOT / "app/src/main/java/io/github/hitduress67/sitecam"
    source_activities = {p.stem for p in java_dir.glob("*Activity.java")}
    if manifest_activities != source_activities:
        errors.append(
            "manifest/source activity mismatch: "
            f"manifest-only={sorted(manifest_activities - source_activities)} "
            f"source-only={sorted(source_activities - manifest_activities)}"
        )

    # INTERNET honesty: no hardcoded endpoints in app/core source.
    host_re = re.compile(r"https?://([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+)")
    for base in (ROOT / "app/src/main/java", ROOT / "core/src"):
        for path in sorted(base.rglob("*")):
            if path.suffix not in {".java", ".rs"}:
                continue
            for match in host_re.finditer(path.read_text(encoding="utf-8")):
                host = match.group(1).lower()
                if not host_allowed(host):
                    errors.append(
                        f"hardcoded endpoint host {host} in "
                        f"{path.relative_to(ROOT)} — SiteCam talks only "
                        "to the user-configured server"
                    )

    # R8 obfuscates every class not kept in scripts/r8-keep.pro.
    # Reflecting on SiteCam's own classes by name would break
    # silently, so any Class.forName must be reviewed against
    # the keep rules before it lands.
    java_dir = ROOT / "app/src/main/java"
    for path in sorted(java_dir.rglob("*.java")):
        if "Class.forName" in path.read_text(encoding="utf-8"):
            errors.append(
                f"Class.forName in {path.relative_to(ROOT)}: R8 "
                "renames non-kept classes — add a keep rule in "
                "scripts/r8-keep.pro and update this check"
            )

    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    if "INTERNET" not in readme or "Privacy & permissions" not in readme:
        errors.append("README must keep documenting the INTERNET permission")

    if errors:
        for error in errors:
            print(f"check_manifest: FAIL: {error}", file=sys.stderr)
        return 1
    print(
        f"check_manifest: ok ({len(permissions)} permissions, "
        f"{len(manifest_activities)} activities, only MainActivity exported, "
        "no hardcoded endpoints)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
