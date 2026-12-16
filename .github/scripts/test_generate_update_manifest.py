#!/usr/bin/env python3
"""Unit tests for generate_update_manifest.py."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from generate_update_manifest import (
    DEFAULT_PACKAGE_ID,
    ManifestValidationError,
    SCHEMA_VERSION,
    generate_manifest,
    main,
    validate_manifest_dict,
)


class GenerateUpdateManifestTest(unittest.TestCase):
    def test_generates_valid_manifest_with_expected_download_url(self) -> None:
        manifest = generate_manifest(
            repository="Madesh1205/MacroX",
            tag="v1.3.7",
            version_name="1.3.7",
            version_code=11,
            apk_name="MacroX-v1.3.7-release.apk",
            apk_size_bytes=9876543,
            sha256="A" * 64,
            release_notes="## MacroX v1.3.7\n- Added automatic updates",
            release_date="2026-12-14T19:00:00Z",
        )
        self.assertEqual(manifest["schemaVersion"], SCHEMA_VERSION)
        self.assertEqual(manifest["packageId"], DEFAULT_PACKAGE_ID)
        self.assertEqual(manifest["versionName"], "1.3.7")
        self.assertEqual(manifest["versionCode"], 11)
        self.assertEqual(
            manifest["apkDownloadUrl"],
            "https://github.com/Madesh1205/MacroX/releases/download/v1.3.7/MacroX-v1.3.7-release.apk",
        )
        self.assertEqual(manifest["apkSizeBytes"], 9876543)
        self.assertEqual(manifest["sha256"], "a" * 64)
        self.assertEqual(manifest["minSupportedVersionCode"], 0)
        self.assertFalse(manifest["isCritical"])
        self.assertEqual(manifest["criticalReason"], "")

    def test_supports_critical_and_min_supported_fields(self) -> None:
        manifest = generate_manifest(
            repository="Madesh1205/MacroX",
            tag="v2.0.0",
            version_name="2.0.0",
            version_code=20,
            apk_name="MacroX-v2.0.0-release.apk",
            apk_size_bytes=10123456,
            sha256="1234abcd" * 8,
            release_notes="Security fix",
            release_date="2026-12-15T00:00:00Z",
            min_supported_version_code=15,
            is_critical=True,
            critical_reason="Fixes critical IPC compatibility issue.",
        )
        self.assertTrue(manifest["isCritical"])
        self.assertEqual(manifest["minSupportedVersionCode"], 15)
        self.assertEqual(manifest["criticalReason"], "Fixes critical IPC compatibility issue.")

    def test_rejects_invalid_sha256_and_non_https_urls(self) -> None:
        with self.assertRaises(ManifestValidationError):
            generate_manifest(
                repository="Madesh1205/MacroX",
                tag="v1.3.7",
                version_name="1.3.7",
                version_code=11,
                apk_name="MacroX-v1.3.7-release.apk",
                apk_size_bytes=1000,
                sha256="not-a-valid-sha256",
                release_notes="Notes",
            )

        with self.assertRaises(ManifestValidationError):
            validate_manifest_dict(
                {
                    "schemaVersion": 1,
                    "packageId": DEFAULT_PACKAGE_ID,
                    "versionName": "1.3.7",
                    "versionCode": 11,
                    "apkFileName": "MacroX-v1.3.7-release.apk",
                    "apkDownloadUrl": "http://evil.example.com/MacroX.apk",
                    "apkSizeBytes": 1000,
                    "sha256": "b" * 64,
                    "releaseNotes": "Notes",
                    "releaseDate": "2026-12-14T19:00:00Z",
                    "minSupportedVersionCode": 0,
                    "isCritical": False,
                    "criticalReason": "",
                }
            )

    def test_rejects_invalid_version_code_and_min_supported_cutoff(self) -> None:
        with self.assertRaises(ManifestValidationError):
            generate_manifest(
                repository="Madesh1205/MacroX",
                tag="v1.3.7",
                version_name="1.3.7",
                version_code=0,
                apk_name="MacroX-v1.3.7-release.apk",
                apk_size_bytes=1000,
                sha256="c" * 64,
                release_notes="Notes",
            )

        with self.assertRaises(ManifestValidationError):
            generate_manifest(
                repository="Madesh1205/MacroX",
                tag="v1.3.7",
                version_name="1.3.7",
                version_code=11,
                apk_name="MacroX-v1.3.7-release.apk",
                apk_size_bytes=1000,
                sha256="c" * 64,
                release_notes="Notes",
                min_supported_version_code=12,
            )

    def test_cli_writes_manifest_and_github_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            notes = root / "RELEASE_NOTES.md"
            notes.write_text("## MacroX v1.3.8\n- Stability improvements\n", encoding="utf-8")
            out_manifest = root / "macrox-update-manifest.json"
            gh_output = root / "github_output"

            rc = main(
                [
                    "--repository",
                    "Madesh1205/MacroX",
                    "--tag",
                    "v1.3.8",
                    "--version-name",
                    "1.3.8",
                    "--version-code",
                    "12",
                    "--apk-name",
                    "MacroX-v1.3.8-release.apk",
                    "--apk-size",
                    "8500123",
                    "--sha256",
                    "d" * 64,
                    "--notes-file",
                    str(notes),
                    "--release-date",
                    "2026-12-14T20:00:00Z",
                    "--output",
                    str(out_manifest),
                    "--github-output",
                    str(gh_output),
                ]
            )
            self.assertEqual(rc, 0)
            parsed = json.loads(out_manifest.read_text(encoding="utf-8"))
            self.assertEqual(parsed["versionName"], "1.3.8")
            self.assertEqual(parsed["versionCode"], 12)
            self.assertIn("Stability improvements", parsed["releaseNotes"])

            outputs = dict(
                line.split("=", 1)
                for line in gh_output.read_text(encoding="utf-8").splitlines()
                if "=" in line
            )
            self.assertEqual(outputs["manifest_path"], str(out_manifest))
            self.assertEqual(outputs["manifest_name"], "macrox-update-manifest.json")
            self.assertEqual(len(outputs["manifest_sha256"]), 64)


if __name__ == "__main__":
    unittest.main(verbosity=2)
