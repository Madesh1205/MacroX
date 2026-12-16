#!/usr/bin/env python3
"""
Generates and validates the MacroX in-app update manifest (macrox-update-manifest.json)
attached to every stable GitHub Release.

Schema v1 fields:
  - schemaVersion: int (1)
  - packageId: str ("com.aistudio.gamemacro.kqvnpx")
  - versionName: str (e.g. "1.3.7")
  - versionCode: int (positive integer)
  - apkFileName: str (e.g. "MacroX-v1.3.7-release.apk")
  - apkDownloadUrl: str (HTTPS GitHub release asset URL)
  - apkSizeBytes: int (positive integer)
  - sha256: str (64 lowercase hex characters)
  - releaseNotes: str (plain/markdown release notes)
  - releaseDate: str (ISO-8601 UTC timestamp, e.g. "2026-12-14T18:55:00Z")
  - minSupportedVersionCode: int (0 if no minimum version cutoff)
  - isCritical: bool (false for standard optional releases)
  - criticalReason: str (empty unless isCritical is true)
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, Optional
from urllib.parse import quote, urlparse

SCHEMA_VERSION = 1
DEFAULT_PACKAGE_ID = "com.aistudio.gamemacro.kqvnpx"
DEFAULT_MANIFEST_FILENAME = "macrox-update-manifest.json"
MAX_RELEASE_NOTES_CHARS = 16000
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
SAFE_APK_NAME_RE = re.compile(r"^[A-Za-z0-9._-]+\.apk$")


class ManifestValidationError(ValueError):
    """Raised when update manifest metadata fails strict validation."""


def utc_now_iso8601() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def build_github_download_url(repository: str, tag: str, apk_name: str) -> str:
    repo = repository.strip()
    if not REPO_RE.match(repo):
        raise ManifestValidationError("Invalid GitHub repository '{}'".format(repo))
    clean_tag = tag.strip()
    if not clean_tag or "/" in clean_tag or ".." in clean_tag:
        raise ManifestValidationError("Invalid release tag '{}'".format(clean_tag))
    clean_apk = apk_name.strip()
    if not SAFE_APK_NAME_RE.match(clean_apk):
        raise ManifestValidationError("Invalid APK file name '{}'".format(clean_apk))
    return "https://github.com/{}/releases/download/{}/{}".format(
        repo,
        quote(clean_tag, safe=""),
        quote(clean_apk, safe=""),
    )


def validate_manifest_dict(data: Dict[str, Any]) -> Dict[str, Any]:
    if data.get("schemaVersion") != SCHEMA_VERSION:
        raise ManifestValidationError("schemaVersion must equal {}".format(SCHEMA_VERSION))

    package_id = str(data.get("packageId", "")).strip()
    if not package_id or "." not in package_id:
        raise ManifestValidationError("packageId must be a valid Android applicationId")

    version_name = str(data.get("versionName", "")).strip()
    if not version_name:
        raise ManifestValidationError("versionName must be non-empty")

    version_code = data.get("versionCode")
    if not isinstance(version_code, int) or isinstance(version_code, bool) or version_code <= 0:
        raise ManifestValidationError("versionCode must be a positive integer")

    apk_name = str(data.get("apkFileName", "")).strip()
    if not SAFE_APK_NAME_RE.match(apk_name):
        raise ManifestValidationError("apkFileName '{}' is invalid".format(apk_name))

    download_url = str(data.get("apkDownloadUrl", "")).strip()
    parsed = urlparse(download_url)
    if parsed.scheme != "https" or parsed.hostname not in (
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    ):
        raise ManifestValidationError(
            "apkDownloadUrl must be an HTTPS GitHub release URL, got '{}'".format(download_url)
        )

    apk_size = data.get("apkSizeBytes")
    if not isinstance(apk_size, int) or isinstance(apk_size, bool) or apk_size <= 0:
        raise ManifestValidationError("apkSizeBytes must be a positive integer")

    sha256 = str(data.get("sha256", "")).strip().lower()
    if not SHA256_RE.match(sha256):
        raise ManifestValidationError("sha256 must be 64 lowercase hexadecimal characters")

    release_date = str(data.get("releaseDate", "")).strip()
    if not release_date:
        raise ManifestValidationError("releaseDate must be non-empty ISO-8601 UTC timestamp")

    min_supported = data.get("minSupportedVersionCode", 0)
    if (
        not isinstance(min_supported, int)
        or isinstance(min_supported, bool)
        or min_supported < 0
        or min_supported > version_code
    ):
        raise ManifestValidationError(
            "minSupportedVersionCode must be between 0 and versionCode"
        )

    is_critical = data.get("isCritical", False)
    if not isinstance(is_critical, bool):
        raise ManifestValidationError("isCritical must be a boolean")

    critical_reason = str(data.get("criticalReason", "")).strip()
    release_notes = str(data.get("releaseNotes", "")).strip()
    if len(release_notes) > MAX_RELEASE_NOTES_CHARS:
        release_notes = release_notes[:MAX_RELEASE_NOTES_CHARS].rstrip() + "\n..."

    return {
        "schemaVersion": SCHEMA_VERSION,
        "packageId": package_id,
        "versionName": version_name,
        "versionCode": version_code,
        "apkFileName": apk_name,
        "apkDownloadUrl": download_url,
        "apkSizeBytes": apk_size,
        "sha256": sha256,
        "releaseNotes": release_notes,
        "releaseDate": release_date,
        "minSupportedVersionCode": min_supported,
        "isCritical": is_critical,
        "criticalReason": critical_reason,
    }


def generate_manifest(
    *,
    repository: str,
    tag: str,
    version_name: str,
    version_code: int,
    apk_name: str,
    apk_size_bytes: int,
    sha256: str,
    release_notes: str,
    release_date: Optional[str] = None,
    package_id: str = DEFAULT_PACKAGE_ID,
    min_supported_version_code: int = 0,
    is_critical: bool = False,
    critical_reason: str = "",
) -> Dict[str, Any]:
    download_url = build_github_download_url(repository, tag, apk_name)
    raw = {
        "schemaVersion": SCHEMA_VERSION,
        "packageId": package_id,
        "versionName": version_name.strip(),
        "versionCode": version_code,
        "apkFileName": apk_name.strip(),
        "apkDownloadUrl": download_url,
        "apkSizeBytes": apk_size_bytes,
        "sha256": sha256.strip().lower(),
        "releaseNotes": release_notes.strip(),
        "releaseDate": (release_date or utc_now_iso8601()).strip(),
        "minSupportedVersionCode": min_supported_version_code,
        "isCritical": is_critical,
        "criticalReason": critical_reason.strip(),
    }
    return validate_manifest_dict(raw)


def write_manifest_file(manifest: Dict[str, Any], output_path: Path) -> str:
    validated = validate_manifest_dict(manifest)
    payload = json.dumps(validated, indent=2, ensure_ascii=False) + "\n"
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(payload, encoding="utf-8")
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def parse_args(argv: Optional[list[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Generate MacroX in-app update manifest JSON for GitHub Releases."
    )
    parser.add_argument("--repository", required=True, help="GitHub owner/repo (e.g. Madesh1205/MacroX)")
    parser.add_argument("--tag", required=True, help="Release tag (e.g. v1.3.7)")
    parser.add_argument("--version-name", required=True, help="APK versionName")
    parser.add_argument("--version-code", required=True, type=int, help="APK versionCode")
    parser.add_argument("--apk-name", required=True, help="Release APK asset filename")
    parser.add_argument("--apk-size", required=True, type=int, help="APK size in bytes")
    parser.add_argument("--sha256", required=True, help="APK SHA-256 hex digest")
    parser.add_argument("--notes-file", default="", help="Path to markdown release notes file")
    parser.add_argument("--release-date", default="", help="Optional ISO-8601 UTC release date")
    parser.add_argument("--package-id", default=DEFAULT_PACKAGE_ID, help="Android applicationId")
    parser.add_argument(
        "--min-supported-version-code",
        type=int,
        default=0,
        help="Optional minimum supported versionCode (0 = none)",
    )
    parser.add_argument("--is-critical", action="store_true", help="Mark release as critical update")
    parser.add_argument("--critical-reason", default="", help="Optional reason when --is-critical is set")
    parser.add_argument("--output", required=True, help="Destination path for macrox-update-manifest.json")
    parser.add_argument("--github-output", default="", help="Optional GITHUB_OUTPUT file path")
    return parser.parse_args(argv)


def main(argv: Optional[list[str]] = None) -> int:
    args = parse_args(argv)
    notes_text = ""
    if args.notes_file:
        notes_path = Path(args.notes_file)
        if notes_path.is_file():
            notes_text = notes_path.read_text(encoding="utf-8").strip()

    manifest = generate_manifest(
        repository=args.repository,
        tag=args.tag,
        version_name=args.version_name,
        version_code=args.version_code,
        apk_name=args.apk_name,
        apk_size_bytes=args.apk_size,
        sha256=args.sha256,
        release_notes=notes_text,
        release_date=args.release_date or None,
        package_id=args.package_id,
        min_supported_version_code=args.min_supported_version_code,
        is_critical=args.is_critical,
        critical_reason=args.critical_reason,
    )

    out_path = Path(args.output)
    manifest_sha256 = write_manifest_file(manifest, out_path)

    if args.github_output:
        gh_out = Path(args.github_output)
        with gh_out.open("a", encoding="utf-8") as fh:
            fh.write("manifest_path={}\n".format(out_path))
            fh.write("manifest_name={}\n".format(out_path.name))
            fh.write("manifest_sha256={}\n".format(manifest_sha256))

    print(
        "Generated update manifest: {} (v{} / code {}, sha256={})".format(
            out_path, manifest["versionName"], manifest["versionCode"], manifest["sha256"][:12]
        )
    )
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except ManifestValidationError as exc:
        print("::error::Update manifest generation failed: {}".format(exc), file=sys.stderr)
        raise SystemExit(1)
