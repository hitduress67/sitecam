#!/usr/bin/env python3
"""Check every version string in the repo agrees.

The Android manifest is the release version. Cargo.toml, Cargo.lock,
the Rust core's reported VERSION/codename, the top CHANGELOG release
entry and the README headline must all match it, and versionCode
must follow major*10000 + minor*100 + patch. This is the check that
would have caught the core still reporting 1.0.0 in 1.2.0 reports.

Stdlib only. Exit 0 = pass, 1 = failures listed on stderr.
"""
import re
import sys
import xml.etree.ElementTree as ET
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"


def main() -> int:
    errors = []
    manifest = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
    version = manifest.get(f"{ANDROID}versionName")
    code = manifest.get(f"{ANDROID}versionCode")
    match = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)", version or "")
    if not match:
        print(f"check_versions: FAIL: bad versionName {version!r}", file=sys.stderr)
        return 1
    major, minor, patch = (int(part) for part in match.groups())
    expected_code = major * 10000 + minor * 100 + patch
    if code != str(expected_code):
        errors.append(
            f"versionCode {code} != {expected_code} for {version} "
            "(major*10000 + minor*100 + patch)"
        )

    cargo = (ROOT / "core/Cargo.toml").read_text(encoding="utf-8")
    cargo_version = re.search(r'(?m)^version\s*=\s*"([^"]+)"', cargo)
    if not cargo_version or cargo_version.group(1) != version:
        errors.append(
            f"core/Cargo.toml version "
            f"{cargo_version.group(1) if cargo_version else None!r} != {version}"
        )

    lock = (ROOT / "core/Cargo.lock").read_text(encoding="utf-8")
    lock_match = re.search(
        r'\[\[package\]\]\nname = "sitecam-core"\nversion = "([^"]+)"', lock
    )
    if not lock_match or lock_match.group(1) != version:
        errors.append(
            f"core/Cargo.lock sitecam-core version "
            f"{lock_match.group(1) if lock_match else None!r} != {version} "
            "(run cargo update -p sitecam-core --offline or cargo build)"
        )

    lib = (ROOT / "core/src/lib.rs").read_text(encoding="utf-8")
    if 'pub const VERSION: &str = env!("CARGO_PKG_VERSION");' not in lib:
        literal = re.search(r'pub const VERSION: &str = "([^"]+)";', lib)
        if not literal or literal.group(1) != version:
            errors.append(
                "core VERSION must be env!(\"CARGO_PKG_VERSION\") or "
                f"exactly {version}, got "
                f"{literal.group(1) if literal else None!r}"
            )
    codename_match = re.search(r'pub const CODENAME: &str = "([^"]+)";', lib)
    codename = codename_match.group(1) if codename_match else None

    changelog = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
    releases = re.findall(
        r'(?m)^## \[(\d+\.\d+\.\d+)(?: "([^"]+)")?\] - (\d{4}-\d{2}-\d{2})$',
        changelog,
    )
    if not releases:
        errors.append("CHANGELOG.md has no '## [x.y.z \"Codename\"] - YYYY-MM-DD' entry")
    else:
        top_version, top_codename, top_date = releases[0]
        if top_version != version:
            errors.append(
                f"top CHANGELOG release {top_version} != manifest {version}"
            )
        if codename != top_codename:
            errors.append(
                f"core CODENAME {codename!r} != CHANGELOG codename "
                f"{top_codename!r} for {version}"
            )
        try:
            date.fromisoformat(top_date)
        except ValueError:
            errors.append(f"CHANGELOG release date {top_date} is not a real date")
        versions = [tuple(int(p) for p in r[0].split(".")) for r in releases]
        if len(set(versions)) != len(versions):
            errors.append("CHANGELOG has duplicate release versions")
        if versions != sorted(versions, reverse=True):
            errors.append("CHANGELOG releases are not in descending version order")

    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    headline = re.search(r"(?m)^## What it does \((\d+\.\d+\.\d+)\)$", readme)
    if headline and headline.group(1) != version:
        errors.append(
            f"README 'What it does ({headline.group(1)})' != manifest {version}"
        )

    if errors:
        for error in errors:
            print(f"check_versions: FAIL: {error}", file=sys.stderr)
        return 1
    print(
        f"check_versions: ok (SiteCam {version} \"{codename}\", "
        f"versionCode {code}, manifest/Cargo/lock/core/CHANGELOG/README agree)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
