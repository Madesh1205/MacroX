#!/usr/bin/env python3
"""
Automatic version & tag resolver for MacroX GitHub Releases.

Computes the next unique, strictly increasing Android versionCode, sequential
semantic versionName (X.Y.Z), and Git tag (vX.Y.Z) without committing changes
back to `main`.

Authoritative inputs:
1. Baseline `baseVersionCode` / `baseVersionName` (or `versionCode` / `versionName`)
   parsed from `app/build.gradle.kts` at the CI-verified commit.
2. All existing Git `v*` tags (including dereferenced commit SHAs and annotated
   `MacroX-Version-Code: <N>` trailers).
3. All existing GitHub Releases JSON (passed via `--releases-json` from `gh api`),
   including release tags, target commits, and recorded `versionCode` values.

Guarantees:
- Never publishes two releases for the same commit SHA (`already_released=true`).
- Never reuses any existing Git tag, GitHub Release tag, versionName, or versionCode.
- Never resets or decreases versionCode below the baseline or any prior release.
- Honors intentional manual minor/major bumps in `app/build.gradle.kts` while
  automatically incrementing patch versions (`1.3.5 -> 1.3.6 -> 1.3.7 ...`) and
  `versionCode` (`9 -> 10 -> 11 ...`) on every subsequent push to `main`.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path


SEMVER_RE = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)$")
TAG_CODE_RE = re.compile(r"MacroX-Version-Code:\s*(\d+)", re.IGNORECASE)
NOTES_CODE_RE = re.compile(r"versionCode[`'\":\s]+(\d+)", re.IGNORECASE)


@dataclass(frozen=True)
class ExistingTag:
    tag: str
    commit_sha: str
    annotation: str
    gradle_version_code: int | None = None


def parse_semver(value: str) -> tuple[int, int, int] | None:
    m = SEMVER_RE.match(value.strip())
    if not m:
        return None
    return (int(m.group(1)), int(m.group(2)), int(m.group(3)))


def format_semver(v: tuple[int, int, int]) -> str:
    return f"{v[0]}.{v[1]}.{v[2]}"


def parse_gradle_baseline(gradle_text: str) -> tuple[int, tuple[int, int, int]]:
    code_m = re.search(r"\bbaseVersionCode\s*=\s*(\d+)", gradle_text)
    if not code_m:
        code_m = re.search(r"\bversionCode\s*=\s*(\d+)", gradle_text)

    name_m = re.search(r'\bbaseVersionName\s*=\s*"([^"]+)"', gradle_text)
    if not name_m:
        name_m = re.search(r'\bversionName\s*=\s*"([^"]+)"', gradle_text)

    if not code_m or not name_m:
        raise ValueError("Could not parse baseline versionCode/versionName from app/build.gradle.kts")

    code = int(code_m.group(1))
    ver = parse_semver(name_m.group(1))
    if code < 1 or ver is None:
        raise ValueError(
            f"Invalid baseline version in app/build.gradle.kts: code={code_m.group(1)}, name={name_m.group(1)}"
        )
    return code, ver


def extract_version_code_from_text(text: str) -> int | None:
    if not text:
        return None
    m = TAG_CODE_RE.search(text)
    if m:
        return int(m.group(1))
    m = NOTES_CODE_RE.search(text)
    if m:
        return int(m.group(1))
    return None


def compute_next_release(
    target_sha: str,
    base_version_code: int,
    base_version_tuple: tuple[int, int, int],
    existing_tags: list[ExistingTag],
    existing_releases: list[dict],
    ancestor_tags: list[str] | None = None,
) -> dict:
    target_sha = target_sha.strip().lower()
    tag_by_name = {t.tag: t for t in existing_tags}

    # Map release tags that actually exist on GitHub
    published_release_tags: set[str] = set()
    for rel in existing_releases:
        tag_name = str(rel.get("tag_name") or "").strip()
        if not tag_name:
            continue
        published_release_tags.add(tag_name)

        # Duplicate commit check: check release tag's dereferenced commit SHA
        tag_obj = tag_by_name.get(tag_name)
        if tag_obj and tag_obj.commit_sha.lower() == target_sha:
            return {
                "already_released": True,
                "existing_tag": tag_name,
                "target_sha": target_sha,
            }
        # Fallback check if target_commitish itself is a full SHA matching target_sha
        commitish = str(rel.get("target_commitish") or "").strip().lower()
        if commitish == target_sha:
            return {
                "already_released": True,
                "existing_tag": tag_name,
                "target_sha": target_sha,
            }

    # Collect all known tags, semantic versions, and highest known versionCode
    all_taken_tags: set[str] = set(tag_by_name.keys()) | published_release_tags
    known_versions: list[tuple[int, int, int]] = []
    highest_released_code = base_version_code

    for t in existing_tags:
        sv = parse_semver(t.tag)
        if sv is not None:
            known_versions.append(sv)
        ann_code = extract_version_code_from_text(t.annotation)
        if ann_code is not None and ann_code > highest_released_code:
            highest_released_code = ann_code
        if t.gradle_version_code is not None and t.gradle_version_code > highest_released_code:
            highest_released_code = t.gradle_version_code

    for rel in existing_releases:
        tag_name = str(rel.get("tag_name") or "").strip()
        sv = parse_semver(tag_name)
        if sv is not None:
            known_versions.append(sv)
        rel_code = extract_version_code_from_text(str(rel.get("body") or ""))
        if rel_code is not None and rel_code > highest_released_code:
            highest_released_code = rel_code

    # Determine next sequential versionName and strictly increasing versionCode
    if not known_versions:
        # First automatic release: advance strictly past the existing app baseline
        # (e.g., 1.3.5 / versionCode 9 -> 1.3.6 / versionCode 10) so it always
        # upgrades cleanly over already-installed baseline builds.
        next_ver = (base_version_tuple[0], base_version_tuple[1], base_version_tuple[2] + 1)
        next_code = base_version_code + 1
    else:
        max_ver = max(known_versions)
        if base_version_tuple > max_ver:
            # Intentional manual minor/major bump in app/build.gradle.kts
            next_ver = base_version_tuple
            next_code = max(base_version_code, highest_released_code + 1)
        else:
            next_ver = (max_ver[0], max_ver[1], max_ver[2] + 1)
            next_code = max(base_version_code + 1, highest_released_code + 1)

    # Guarantee absolute tag uniqueness even if unexpected non-monotonic tags exist
    while f"v{format_semver(next_ver)}" in all_taken_tags:
        next_ver = (next_ver[0], next_ver[1], next_ver[2] + 1)

    next_version_name = format_semver(next_ver)
    next_tag = f"v{next_version_name}"

    # Pick the latest ancestor semver release tag for accurate changelog diff range
    prev_tag = ""
    candidates_for_prev = ancestor_tags if ancestor_tags is not None else list(tag_by_name.keys())
    scored_prev: list[tuple[tuple[int, int, int], str]] = []
    for tname in candidates_for_prev:
        if tname == next_tag:
            continue
        sv = parse_semver(tname)
        if sv is not None:
            scored_prev.append((sv, tname))
    if scored_prev:
        scored_prev.sort(key=lambda item: item[0])
        prev_tag = scored_prev[-1][1]

    return {
        "already_released": False,
        "target_sha": target_sha,
        "tag": next_tag,
        "version_name": next_version_name,
        "version_code": next_code,
        "min_version_code": next_code,
        "prev_tag": prev_tag,
        "baseline_version_code": base_version_code,
        "baseline_version_name": format_semver(base_version_tuple),
        "highest_previous_version_code": highest_released_code,
    }


def _git_output(repo_dir: Path, *args: str) -> str:
    return subprocess.check_output(
        ["git", *args],
        cwd=str(repo_dir),
        text=True,
        stderr=subprocess.DEVNULL,
    )


def collect_git_tags(repo_dir: Path) -> list[ExistingTag]:
    raw_names = _git_output(repo_dir, "tag", "-l", "v*").splitlines()
    tags: list[ExistingTag] = []
    for name in raw_names:
        name = name.strip()
        if not name:
            continue
        try:
            commit_sha = _git_output(repo_dir, "rev-parse", f"refs/tags/{name}^{{commit}}").strip()
        except subprocess.CalledProcessError:
            continue
        try:
            annotation = _git_output(
                repo_dir, "for-each-ref", "--format=%(contents)", f"refs/tags/{name}"
            )
        except subprocess.CalledProcessError:
            annotation = ""
        gradle_code: int | None = None
        try:
            gradle_src = _git_output(repo_dir, "show", f"refs/tags/{name}:app/build.gradle.kts")
            gradle_code, _ = parse_gradle_baseline(gradle_src)
        except (subprocess.CalledProcessError, ValueError):
            gradle_code = None
        tags.append(
            ExistingTag(
                tag=name,
                commit_sha=commit_sha,
                annotation=annotation,
                gradle_version_code=gradle_code,
            )
        )
    return tags


def collect_ancestor_tags(repo_dir: Path, target_sha: str) -> list[str]:
    try:
        out = _git_output(repo_dir, "tag", "-l", "v*", "--merged", target_sha)
    except subprocess.CalledProcessError:
        return []
    return [ln.strip() for ln in out.splitlines() if ln.strip()]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Resolve next automatic MacroX release version")
    parser.add_argument("--repo-dir", default=".")
    parser.add_argument("--gradle-file", default="app/build.gradle.kts")
    parser.add_argument("--target-sha", required=True)
    parser.add_argument("--releases-json", default=None, help="Path to JSON array from GitHub Releases API")
    args = parser.parse_args(argv)

    repo_dir = Path(args.repo_dir).resolve()
    gradle_path = Path(args.gradle_file)
    if not gradle_path.is_absolute():
        gradle_path = repo_dir / gradle_path

    base_code, base_ver = parse_gradle_baseline(gradle_path.read_text(encoding="utf-8"))
    existing_tags = collect_git_tags(repo_dir)
    ancestor_tags = collect_ancestor_tags(repo_dir, args.target_sha)

    existing_releases: list[dict] = []
    if args.releases_json:
        rel_path = Path(args.releases_json)
        if rel_path.is_file():
            loaded = json.loads(rel_path.read_text(encoding="utf-8"))
            if isinstance(loaded, list):
                existing_releases = loaded

    result = compute_next_release(
        target_sha=args.target_sha,
        base_version_code=base_code,
        base_version_tuple=base_ver,
        existing_tags=existing_tags,
        existing_releases=existing_releases,
        ancestor_tags=ancestor_tags,
    )
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
