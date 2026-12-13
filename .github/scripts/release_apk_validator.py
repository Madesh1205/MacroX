#!/usr/bin/env python3
"""
MacroX Release APK selector and validator.

Used by `.github/workflows/release.yml` for both:
1. Primary Gradle release APK validation (`Fresh Build`)
2. Fallback APK selection & strict validation from `apk/` (`Fallback Build`)
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path


EXPECTED_PACKAGE_ID = "com.aistudio.gamemacro.kqvnpx"
EXPECTED_APP_LABEL = "MacroX"
EXPECTED_LAUNCHABLE_ACTIVITY = "com.example.MainActivity"
DEFAULT_MIN_APK_BYTES = 1_000_000


class ValidationError(RuntimeError):
    pass


def normalize_hex(value: str) -> str:
    return re.sub(r"[^0-9a-fA-F]", "", value).lower()


def find_build_tools_dir(sdk_root: str | None) -> Path:
    if not sdk_root:
        raise ValidationError("ANDROID_HOME / ANDROID_SDK_ROOT is not set.")
    bt_base = Path(sdk_root) / "build-tools"
    if not bt_base.is_dir():
        raise ValidationError(f"Android SDK build-tools directory not found: {bt_base}")

    preferred = bt_base / "36.0.0"
    if (preferred / "apksigner").is_file() and (preferred / "aapt2").is_file():
        return preferred

    candidates = []
    for d in bt_base.iterdir():
        if d.is_dir() and (d / "apksigner").is_file() and (d / "aapt2").is_file():
            parts = tuple(int(p) if p.isdigit() else 0 for p in re.split(r"[.-]", d.name))
            candidates.append((parts, d))
    if not candidates:
        raise ValidationError(f"No Android SDK build-tools version with apksigner and aapt2 found in {bt_base}")
    candidates.sort(key=lambda item: item[0])
    return candidates[-1][1]


def extract_keystore_cert_sha256(keystore_path: Path, alias: str, password_env: str = "KEYSTORE_PASSWORD") -> str:
    if not keystore_path.is_file():
        raise ValidationError(f"Keystore file does not exist: {keystore_path}")
    if not os.environ.get(password_env):
        raise ValidationError(f"Environment variable '{password_env}' is empty or missing.")
    proc = subprocess.run(
        [
            "keytool",
            "-list",
            "-v",
            "-keystore",
            str(keystore_path),
            "-storepass:env",
            password_env,
            "-alias",
            alias,
        ],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise ValidationError(
            f"keytool failed for alias '{alias}' on '{keystore_path.name}' (exit {proc.returncode})."
        )
    m = re.search(r"SHA256:\s*([0-9A-Fa-f:]{64,})", proc.stdout)
    if not m:
        raise ValidationError(f"Could not extract SHA256 certificate fingerprint for alias '{alias}'.")
    return normalize_hex(m.group(1))


def select_fallback_apk(apk_dir: Path, configured_name: str) -> Path:
    if not apk_dir.is_dir():
        raise ValidationError(f"Fallback APK directory does not exist: {apk_dir}")

    configured_clean = configured_name.strip()
    if not configured_clean:
        raise ValidationError("Configured fallback APK filename is empty.")
    if "/" in configured_clean or "\\" in configured_clean or ".." in configured_clean:
        raise ValidationError(f"Invalid fallback APK filename (path traversal rejected): '{configured_clean}'")
    if not configured_clean.lower().endswith(".apk"):
        raise ValidationError(f"Configured fallback filename must end with .apk: '{configured_clean}'")
    low_cfg = configured_clean.lower()
    if "debug" in low_cfg or "unsigned" in low_cfg:
        raise ValidationError(f"Configured fallback filename cannot be a debug or unsigned APK: '{configured_clean}'")

    configured_path = apk_dir / configured_clean
    if configured_path.is_file():
        return configured_path

    all_apks = sorted(p for p in apk_dir.iterdir() if p.is_file() and p.suffix.lower() == ".apk")
    if not all_apks:
        raise ValidationError(
            f"No APK found in '{apk_dir}' of the tagged commit (configured fallback '{configured_clean}' does not exist)."
        )
    if len(all_apks) > 1:
        names = ", ".join(p.name for p in all_apks)
        raise ValidationError(
            f"Multiple APKs exist in '{apk_dir}' ({names}) and explicitly configured "
            f"'{configured_clean}' was not found in the tagged commit. Refusing to guess an arbitrary APK."
        )

    single = all_apks[0]
    low_name = single.name.lower()
    if "debug" in low_name or "unsigned" in low_name:
        raise ValidationError(
            f"Only '{single.name}' exists in '{apk_dir}', which is a debug/unsigned APK and cannot be published "
            f"as a production fallback. Commit a genuinely signed release APK at '{apk_dir}/{configured_clean}' "
            "in the tagged commit or resolve the primary build failure."
        )
    return single


def validate_apk(
    apk_path: Path,
    build_tools_dir: Path,
    expected_version: str,
    min_version_code: int,
    exact_version_code: int | None = None,
    expected_cert_sha256: str | None = None,
    min_bytes: int = DEFAULT_MIN_APK_BYTES,
) -> dict:
    if not apk_path.is_file():
        raise ValidationError(f"APK file does not exist: {apk_path}")

    low_name = apk_path.name.lower()
    if "debug" in low_name or "unsigned" in low_name:
        raise ValidationError(f"Refusing APK with debug/unsigned filename: {apk_path.name}")

    size_bytes = apk_path.stat().st_size
    if size_bytes < min_bytes:
        raise ValidationError(
            f"APK '{apk_path.name}' is too small ({size_bytes} bytes < {min_bytes} minimum)."
        )

    # Verify ZIP archive integrity and required Android payload entries
    try:
        with zipfile.ZipFile(apk_path, "r") as zf:
            bad = zf.testzip()
            if bad is not None:
                raise ValidationError(f"APK ZIP corruption detected at entry '{bad}'.")
            names = set(zf.namelist())
    except zipfile.BadZipFile as exc:
        raise ValidationError(f"APK '{apk_path.name}' is not a valid ZIP/APK archive: {exc}") from exc

    for required_entry in ("AndroidManifest.xml", "resources.arsc", "classes.dex"):
        if required_entry not in names:
            raise ValidationError(f"APK '{apk_path.name}' is missing required entry '{required_entry}'.")

    # Verify cryptographic signature with apksigner
    apksigner = build_tools_dir / "apksigner"
    sign_proc = subprocess.run(
        [str(apksigner), "verify", "--verbose", "--print-certs", str(apk_path)],
        capture_output=True,
        text=True,
    )
    if sign_proc.returncode != 0:
        detail = (sign_proc.stderr or sign_proc.stdout).strip()
        raise ValidationError(f"apksigner verification failed for '{apk_path.name}': {detail}")

    signer_out = sign_proc.stdout + "\n" + sign_proc.stderr
    if re.search(r"CN\s*=\s*Android Debug", signer_out, re.IGNORECASE):
        raise ValidationError(f"APK '{apk_path.name}' is signed with the Android Debug certificate.")

    cert_match = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", signer_out)
    if not cert_match:
        raise ValidationError(f"Could not read Signer #1 SHA-256 digest from apksigner output for '{apk_path.name}'.")
    apk_cert_sha256 = normalize_hex(cert_match.group(1))

    if expected_cert_sha256:
        expected_norm = normalize_hex(expected_cert_sha256)
        if apk_cert_sha256 != expected_norm:
            raise ValidationError(
                f"APK '{apk_path.name}' signing certificate SHA-256 ({apk_cert_sha256}) does not match "
                f"MacroX production keystore ({expected_norm})."
            )

    # Verify AndroidManifest badging metadata with aapt2
    aapt2 = build_tools_dir / "aapt2"
    badge_proc = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk_path)],
        capture_output=True,
        text=True,
    )
    if badge_proc.returncode != 0:
        detail = (badge_proc.stderr or badge_proc.stdout).strip()
        raise ValidationError(f"aapt2 dump badging failed for '{apk_path.name}': {detail}")

    badging = badge_proc.stdout
    if re.search(r"^\s*application-debuggable\b", badging, re.MULTILINE):
        raise ValidationError(f"APK '{apk_path.name}' has android:debuggable=true enabled.")

    pkg_m = re.search(
        r"package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']+)'",
        badging,
    )
    if not pkg_m:
        raise ValidationError(f"Could not parse package/version metadata from aapt2 output for '{apk_path.name}'.")

    pkg_name, code_str, ver_name = pkg_m.group(1), pkg_m.group(2), pkg_m.group(3)
    version_code = int(code_str)

    if pkg_name != EXPECTED_PACKAGE_ID:
        raise ValidationError(
            f"Package ID mismatch in '{apk_path.name}': found '{pkg_name}', expected '{EXPECTED_PACKAGE_ID}'."
        )
    if ver_name != expected_version:
        raise ValidationError(
            f"versionName mismatch in '{apk_path.name}': found '{ver_name}', expected '{expected_version}'."
        )
    if version_code < 1:
        raise ValidationError(f"Invalid versionCode {version_code} in '{apk_path.name}'.")
    if version_code < min_version_code:
        raise ValidationError(
            f"versionCode {version_code} in '{apk_path.name}' is older than minimum allowed {min_version_code}."
        )
    if exact_version_code is not None and version_code != exact_version_code:
        raise ValidationError(
            f"versionCode {version_code} in '{apk_path.name}' does not match expected {exact_version_code}."
        )

    if f"application-label:'{EXPECTED_APP_LABEL}'" not in badging:
        raise ValidationError(f"Expected application-label '{EXPECTED_APP_LABEL}' not found in '{apk_path.name}'.")
    if f"launchable-activity: name='{EXPECTED_LAUNCHABLE_ACTIVITY}'" not in badging:
        raise ValidationError(
            f"Expected launchable-activity '{EXPECTED_LAUNCHABLE_ACTIVITY}' not found in '{apk_path.name}'."
        )

    sha256_file = hashlib.sha256(apk_path.read_bytes()).hexdigest()
    return {
        "apk_path": str(apk_path),
        "apk_name": apk_path.name,
        "size_bytes": size_bytes,
        "sha256": sha256_file,
        "package_id": pkg_name,
        "version_code": version_code,
        "version_name": ver_name,
        "cert_sha256": apk_cert_sha256,
    }


def write_github_outputs(output_path: Path, metadata: dict) -> None:
    lines = [
        "apk_path={}".format(metadata["apk_path"]),
        "apk_name={}".format(metadata["apk_name"]),
        "apk_size={}".format(metadata["size_bytes"]),
        "apk_sha256={}".format(metadata["sha256"]),
        "apk_version_code={}".format(metadata["version_code"]),
        "apk_version_name={}".format(metadata["version_name"]),
    ]
    if "fallback_source" in metadata:
        lines.append("fallback_source={}".format(metadata["fallback_source"]))
    with output_path.open("a", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="MacroX Release APK selector and validator")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_cert = sub.add_parser("keystore-cert", help="Print production certificate SHA-256 hex from keystore")
    p_cert.add_argument("--keystore", required=True)
    p_cert.add_argument("--alias", required=True)
    p_cert.add_argument("--password-env", default="KEYSTORE_PASSWORD")

    for cmd_name in ("validate", "select-fallback"):
        p = sub.add_parser(cmd_name)
        if cmd_name == "validate":
            p.add_argument("--apk", required=True)
            p.add_argument("--exact-version-code", type=int, default=None)
        else:
            p.add_argument("--apk-dir", default="apk")
            p.add_argument("--configured-name", default="MacroX-release.apk")
            p.add_argument("--exact-version-code", type=int, default=None)
        p.add_argument("--sdk-root", default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
        p.add_argument("--expected-version", required=True)
        p.add_argument("--min-version-code", type=int, required=True)
        p.add_argument("--expected-cert-sha256", default=None)
        p.add_argument("--min-bytes", type=int, default=DEFAULT_MIN_APK_BYTES)
        p.add_argument("--stage-apk", default=None, help="Optional destination path to copy the validated APK")
        p.add_argument("--github-output", default=None, help="Optional GITHUB_OUTPUT file to append validated metadata")

    args = parser.parse_args(argv)
    try:
        if args.cmd == "keystore-cert":
            fp = extract_keystore_cert_sha256(Path(args.keystore), args.alias, args.password_env)
            print(fp)
            return 0

        bt = find_build_tools_dir(args.sdk_root)
        if args.cmd == "validate":
            res = validate_apk(
                apk_path=Path(args.apk),
                build_tools_dir=bt,
                expected_version=args.expected_version,
                min_version_code=args.min_version_code,
                exact_version_code=args.exact_version_code,
                expected_cert_sha256=args.expected_cert_sha256,
                min_bytes=args.min_bytes,
            )
        else:
            chosen = select_fallback_apk(Path(args.apk_dir), args.configured_name)
            res = validate_apk(
                apk_path=chosen,
                build_tools_dir=bt,
                expected_version=args.expected_version,
                min_version_code=args.min_version_code,
                exact_version_code=args.exact_version_code,
                expected_cert_sha256=args.expected_cert_sha256,
                min_bytes=args.min_bytes,
            )
            res["fallback_source"] = str(chosen)

        if args.stage_apk:
            dest = Path(args.stage_apk)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(Path(res["apk_path"]), dest)
            res["apk_path"] = str(dest)
            res["apk_name"] = dest.name

        if args.github_output:
            write_github_outputs(Path(args.github_output), res)

        print(json.dumps(res))
        return 0
    except ValidationError as exc:
        print("VALIDATION_ERROR: {}".format(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
