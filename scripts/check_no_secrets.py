#!/usr/bin/env python3
"""Fail if signing material or credential-shaped strings enter the repo.

The permanent release keystore and its password live outside the
repo (CI receives them as Actions secrets). This check scans the
working tree — tracked or not — for keystore/key files and for
common secret shapes, so an accidental `git add -A` cannot publish
them. The one allowed password literal is build.sh's documented
throwaway CI keystore password, which signs nothing that ships.

Stdlib only. Exit 0 = pass, 1 = failures listed on stderr.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SKIP_DIRS = {".git", "build", "dist", "target", "__pycache__"}
KEY_FILE_SUFFIXES = {".keystore", ".jks", ".p12", ".pfx", ".pem", ".key", ".der"}
BINARY_SUFFIXES = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".apk", ".aab", ".so", ".jar", ".zip"}

PATTERNS = [
    ("private key block", re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----")),
    ("AWS access key id", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("GitHub token", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b|github_pat_[A-Za-z0-9_]{20,}")),
    ("Slack token", re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b")),
    ("bearer token literal", re.compile(r"(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{24,}")),
    (
        "keystore password assignment",
        re.compile(
            r"(?i)\b(?:ks_pass|keystore_password|storepass|keypass)\b"
            r"\s*[:=]\s*[\"']([^\"']+)[\"']"
        ),
    ),
    (
        "password/secret assignment",
        re.compile(
            r"(?i)\b(?:password|passwd|secret|api[_-]?key)\b"
            r"\s*[:=]\s*[\"']([^\"']{8,})[\"']"
        ),
    ),
]

# Values that are obviously not real secrets.
ALLOWED_VALUES = {
    "sitecam-ci-throwaway",  # build.sh throwaway CI keystore only
    "testsecret",
    "wrongsecret",
    "secret",
    "password",
    "changeme",
    "example",
}


def main() -> int:
    errors = []
    gitignore = (ROOT / ".gitignore").read_text(encoding="utf-8")
    for entry in ("*.keystore", "*.jks"):
        if entry not in gitignore:
            errors.append(f".gitignore must keep ignoring {entry}")

    self_path = Path(__file__).resolve()
    scanned = 0
    for path in sorted(ROOT.rglob("*")):
        if any(part in SKIP_DIRS for part in path.relative_to(ROOT).parts):
            continue
        if not path.is_file():
            continue
        rel = path.relative_to(ROOT)
        if path.suffix.lower() in KEY_FILE_SUFFIXES:
            errors.append(f"key material in repo tree: {rel} (keep it outside the repo)")
            continue
        if path.suffix.lower() in BINARY_SUFFIXES or path.resolve() == self_path:
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except (UnicodeDecodeError, OSError):
            continue
        scanned += 1
        for label, pattern in PATTERNS:
            for match in pattern.finditer(text):
                value = match.group(1) if match.groups() else ""
                if value.lower() in ALLOWED_VALUES:
                    continue
                # Env/secret references and format placeholders are fine.
                if value.startswith(("$", "{", "%")) or "${{" in value:
                    continue
                line = text.count("\n", 0, match.start()) + 1
                errors.append(f"{rel}:{line}: possible {label} (value not shown)")

    if errors:
        for error in errors:
            print(f"check_no_secrets: FAIL: {error}", file=sys.stderr)
        return 1
    print(f"check_no_secrets: ok ({scanned} text files scanned, no key files)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
