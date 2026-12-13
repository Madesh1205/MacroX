#!/usr/bin/env python3
"""
Automated verification suite for `.github/scripts/release_apk_validator.py`.
Tests selection, metadata validation, signature verification, debug rejection,
multi-APK ambiguity failure, versionCode monotonicity, and path traversal checks.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from release_apk_validator import (
    ValidationError,
    extract_keystore_cert_sha256,
    find_build_tools_dir,
    select_fallback_apk,
    validate_apk,
)


class ReleaseApkValidatorTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        cls.bt_dir = find_build_tools_dir(cls.sdk_root)
        cls.release_apk_env = os.environ.get("AUDIT_RELEASE_APK")
        cls.debug_apk_env = os.environ.get("AUDIT_DEBUG_APK")
        cls.keystore_env = os.environ.get("AUDIT_KEYSTORE")
        cls.other_keystore_env = os.environ.get("AUDIT_OTHER_KEYSTORE")
        if not (cls.release_apk_env and cls.debug_apk_env and cls.keystore_env and cls.other_keystore_env):
            raise RuntimeError(
                "AUDIT_RELEASE_APK, AUDIT_DEBUG_APK, AUDIT_KEYSTORE, and AUDIT_OTHER_KEYSTORE must be set."
            )
        cls.release_apk = Path(cls.release_apk_env)
        cls.debug_apk = Path(cls.debug_apk_env)
        cls.keystore = Path(cls.keystore_env)
        cls.other_keystore = Path(cls.other_keystore_env)
        os.environ["AUDIT_KS_PASS"] = os.environ.get("AUDIT_KS_PASS", "auditpass123")
        cls.prod_cert_sha256 = extract_keystore_cert_sha256(cls.keystore, "upload", "AUDIT_KS_PASS")
        cls.other_cert_sha256 = extract_keystore_cert_sha256(cls.other_keystore, "upload", "AUDIT_KS_PASS")

    def test_valid_primary_release_apk_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            target = Path(td) / "MacroX-v1.3.5-release.apk"
            shutil.copy2(self.release_apk, target)
            meta = validate_apk(
                apk_path=target,
                build_tools_dir=self.bt_dir,
                expected_version="1.3.5",
                min_version_code=9,
                exact_version_code=9,
                expected_cert_sha256=self.prod_cert_sha256,
            )
            self.assertEqual(meta["package_id"], "com.aistudio.gamemacro.kqvnpx")
            self.assertEqual(meta["version_code"], 9)
            self.assertEqual(meta["version_name"], "1.3.5")
            self.assertEqual(meta["cert_sha256"], self.prod_cert_sha256)

    def test_fallback_selects_configured_apk_even_with_multiple_apks(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk_dir = Path(td) / "apk"
            apk_dir.mkdir()
            shutil.copy2(self.debug_apk, apk_dir / "MacroX-v1.3.5-debug.apk")
            configured = apk_dir / "MacroX-release.apk"
            shutil.copy2(self.release_apk, configured)

            chosen = select_fallback_apk(apk_dir, "MacroX-release.apk")
            self.assertEqual(chosen, configured)
            meta = validate_apk(
                apk_path=chosen,
                build_tools_dir=self.bt_dir,
                expected_version="1.3.5",
                min_version_code=9,
                expected_cert_sha256=self.prod_cert_sha256,
            )
            self.assertEqual(meta["apk_name"], "MacroX-release.apk")

    def test_fallback_allows_custom_configured_filename(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk_dir = Path(td) / "apk"
            apk_dir.mkdir()
            custom = apk_dir / "MacroX-prod-backup.apk"
            shutil.copy2(self.release_apk, custom)
            self.assertEqual(select_fallback_apk(apk_dir, "MacroX-prod-backup.apk"), custom)

    def test_fallback_rejects_multiple_apks_when_configured_missing(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk_dir = Path(td) / "apk"
            apk_dir.mkdir()
            shutil.copy2(self.release_apk, apk_dir / "MacroX-a.apk")
            shutil.copy2(self.release_apk, apk_dir / "MacroX-b.apk")
            with self.assertRaises(ValidationError) as ctx:
                select_fallback_apk(apk_dir, "MacroX-release.apk")
            self.assertIn("Multiple APKs exist", str(ctx.exception))

    def test_fallback_rejects_debug_apk_even_when_renamed(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk_dir = Path(td) / "apk"
            apk_dir.mkdir()
            # Filename check rejects *debug*
            dbg = apk_dir / "MacroX-v1.3.5-debug.apk"
            shutil.copy2(self.debug_apk, dbg)
            with self.assertRaises(ValidationError):
                select_fallback_apk(apk_dir, "MacroX-release.apk")

            # Even if disguised as MacroX-release.apk, apksigner & aapt2 reject debug cert/debuggable flag
            disguised = apk_dir / "MacroX-release.apk"
            shutil.copy2(self.debug_apk, disguised)
            with self.assertRaises(ValidationError) as ctx:
                validate_apk(
                    apk_path=disguised,
                    build_tools_dir=self.bt_dir,
                    expected_version="1.3.5",
                    min_version_code=9,
                    expected_cert_sha256=self.prod_cert_sha256,
                )
            self.assertTrue(
                "Android Debug" in str(ctx.exception) or "debuggable" in str(ctx.exception).lower()
            )

    def test_rejects_wrong_signing_key(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            target = Path(td) / "MacroX-release.apk"
            shutil.copy2(self.release_apk, target)
            with self.assertRaises(ValidationError) as ctx:
                validate_apk(
                    apk_path=target,
                    build_tools_dir=self.bt_dir,
                    expected_version="1.3.5",
                    min_version_code=9,
                    expected_cert_sha256=self.other_cert_sha256,
                )
            self.assertIn("does not match MacroX production keystore", str(ctx.exception))

    def test_rejects_unsigned_corrupted_or_empty_apk(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            empty_apk = Path(td) / "MacroX-release.apk"
            empty_apk.write_bytes(b"")
            with self.assertRaises(ValidationError):
                validate_apk(empty_apk, self.bt_dir, "1.3.5", 9, expected_cert_sha256=self.prod_cert_sha256)

            # Repackage without APK v2 signature block (unsigned)
            unsigned_copy = Path(td) / "MacroX-unsigned-copy.apk"
            with zipfile.ZipFile(self.release_apk, "r") as zin, zipfile.ZipFile(unsigned_copy, "w") as zout:
                for info in zin.infolist():
                    if info.filename.startswith("META-INF/"):
                        continue
                    zout.writestr(info, zin.read(info.filename))
            disguised_unsigned = Path(td) / "MacroX-prod.apk"
            shutil.move(unsigned_copy, disguised_unsigned)
            with self.assertRaises(ValidationError):
                validate_apk(disguised_unsigned, self.bt_dir, "1.3.5", 9, expected_cert_sha256=self.prod_cert_sha256)

    def test_rejects_older_version_code_and_mismatched_version_name(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            target = Path(td) / "MacroX-release.apk"
            shutil.copy2(self.release_apk, target)
            # Newer tag min_version_code=10 rejects older versionCode=9 APK
            with self.assertRaises(ValidationError) as ctx_code:
                validate_apk(target, self.bt_dir, "1.3.5", min_version_code=10, expected_cert_sha256=self.prod_cert_sha256)
            self.assertIn("older than minimum allowed", str(ctx_code.exception))

            with self.assertRaises(ValidationError) as ctx_name:
                validate_apk(target, self.bt_dir, "1.4.0", min_version_code=9, expected_cert_sha256=self.prod_cert_sha256)
            self.assertIn("versionName mismatch", str(ctx_name.exception))

    def test_rejects_path_traversal_configured_name(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk_dir = Path(td) / "apk"
            apk_dir.mkdir()
            with self.assertRaises(ValidationError):
                select_fallback_apk(apk_dir, "../MacroX-release.apk")

    def test_cli_stage_apk_and_github_output_for_primary_and_fallback(self) -> None:
        import json

        script = Path(__file__).resolve().parent / "release_apk_validator.py"
        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            staged_primary = td_path / "staged" / "MacroX-v1.3.5-release.apk"
            gh_out_primary = td_path / "primary.out"

            proc = subprocess.run(
                [
                    "python3",
                    str(script),
                    "validate",
                    "--apk",
                    str(self.release_apk),
                    "--sdk-root",
                    str(self.sdk_root),
                    "--expected-version",
                    "1.3.5",
                    "--min-version-code",
                    "9",
                    "--exact-version-code",
                    "9",
                    "--expected-cert-sha256",
                    self.prod_cert_sha256,
                    "--stage-apk",
                    str(staged_primary),
                    "--github-output",
                    str(gh_out_primary),
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            meta = json.loads(proc.stdout)
            self.assertTrue(staged_primary.is_file())
            self.assertEqual(meta["apk_path"], str(staged_primary))
            self.assertEqual(meta["apk_name"], "MacroX-v1.3.5-release.apk")

            out_map = dict(
                line.split("=", 1) for line in gh_out_primary.read_text(encoding="utf-8").splitlines() if "=" in line
            )
            self.assertEqual(out_map["apk_path"], str(staged_primary))
            self.assertEqual(out_map["apk_name"], "MacroX-v1.3.5-release.apk")
            self.assertEqual(out_map["apk_size"], str(meta["size_bytes"]))
            self.assertEqual(out_map["apk_sha256"], meta["sha256"])
            self.assertEqual(out_map["apk_version_code"], "9")
            self.assertEqual(out_map["apk_version_name"], "1.3.5")
            self.assertNotIn("fallback_source", out_map)

            # Fallback CLI staging + GITHUB_OUTPUT
            apk_dir = td_path / "apk"
            apk_dir.mkdir()
            shutil.copy2(self.release_apk, apk_dir / "MacroX-release.apk")
            staged_fb = td_path / "staged_fb" / "MacroX-v1.3.5-release.apk"
            gh_out_fb = td_path / "fallback.out"

            proc_fb = subprocess.run(
                [
                    "python3",
                    str(script),
                    "select-fallback",
                    "--apk-dir",
                    str(apk_dir),
                    "--configured-name",
                    "MacroX-release.apk",
                    "--sdk-root",
                    str(self.sdk_root),
                    "--expected-version",
                    "1.3.5",
                    "--min-version-code",
                    "9",
                    "--exact-version-code",
                    "9",
                    "--expected-cert-sha256",
                    self.prod_cert_sha256,
                    "--stage-apk",
                    str(staged_fb),
                    "--github-output",
                    str(gh_out_fb),
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            meta_fb = json.loads(proc_fb.stdout)
            self.assertTrue(staged_fb.is_file())
            fb_map = dict(
                line.split("=", 1) for line in gh_out_fb.read_text(encoding="utf-8").splitlines() if "=" in line
            )
            self.assertEqual(fb_map["apk_path"], str(staged_fb))
            self.assertEqual(fb_map["apk_sha256"], meta_fb["sha256"])
            self.assertEqual(fb_map["fallback_source"], str(apk_dir / "MacroX-release.apk"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
