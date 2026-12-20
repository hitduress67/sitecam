#!/usr/bin/env python3
"""Check FEATURES.md stays a truthful parity matrix.

Every feature row must carry a status from the documented key
(Done / Planned / Equivalent / Not equivalent), Done rows must name
the release they shipped in (never a future one), equivalents and
non-equivalents must say why, and feature names must not duplicate.
This guards the file's own promise: "Nothing here is claimed done
until it ships in a release."

Stdlib only. Exit 0 = pass, 1 = failures listed on stderr.
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"
VERSION_RE = re.compile(r"\b(\d+)\.(\d+)\.(\d+)\b")


def current_version() -> tuple:
    manifest = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
    name = manifest.get(f"{ANDROID}versionName")
    return tuple(int(part) for part in name.split("."))


def main() -> int:
    errors = []
    text = (ROOT / "FEATURES.md").read_text(encoding="utf-8")
    if "Status key:" not in text:
        errors.append("FEATURES.md lost its Status key")
    current = current_version()

    rows = []
    for lineno, line in enumerate(text.splitlines(), start=1):
        if not line.startswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        if len(cells) != 2:
            errors.append(f"line {lineno}: expected 2 cells, got {len(cells)}")
            continue
        feature, status = cells
        if feature == "Feature" and status == "Status":
            continue
        if set(feature) <= {"-", " "} and set(status) <= {"-", " "}:
            continue  # separator row
        rows.append((lineno, feature, status))

    if len(rows) < 50:
        errors.append(f"only {len(rows)} feature rows — matrix looks truncated")

    seen = {}
    counts = {"Done": 0, "Planned": 0, "Equivalent": 0, "Not equivalent": 0}
    for lineno, feature, status in rows:
        if not feature or not status:
            errors.append(f"line {lineno}: empty feature or status")
            continue
        key = feature.lower()
        if key in seen:
            errors.append(
                f"line {lineno}: duplicate feature {feature!r} "
                f"(first on line {seen[key]})"
            )
        seen[key] = lineno

        kind = next(
            (
                k
                for k in counts
                if status == k
                or status.startswith(k + " ")
                or status.startswith(k + ":")
            ),
            None,
        )
        if kind is None:
            errors.append(
                f"line {lineno}: status must start with Done / Planned / "
                f"Equivalent / Not equivalent, got {status[:60]!r}"
            )
            continue
        counts[kind] += 1

        versions = [
            tuple(int(part) for part in match.groups())
            for match in VERSION_RE.finditer(status)
        ]
        if kind == "Done":
            if not versions:
                errors.append(
                    f"line {lineno}: Done row must name its release version"
                )
            for version in versions:
                if version > current:
                    errors.append(
                        f"line {lineno}: Done in future version "
                        f"{'.'.join(map(str, version))} (current "
                        f"{'.'.join(map(str, current))})"
                    )
            if "as Equivalent" in status and ":" not in status:
                errors.append(
                    f"line {lineno}: 'Done as Equivalent' must explain "
                    "the equivalence after a colon"
                )
        if kind == "Planned" and not versions:
            errors.append(f"line {lineno}: Planned row must target a version")
        if kind in {"Equivalent", "Not equivalent"} and ":" not in status:
            errors.append(
                f"line {lineno}: {kind} row must explain why after a colon"
            )

    if errors:
        for error in errors:
            print(f"check_features: FAIL: {error}", file=sys.stderr)
        return 1
    summary = ", ".join(f"{count} {kind}" for kind, count in counts.items() if count)
    print(f"check_features: ok ({len(rows)} rows: {summary})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
