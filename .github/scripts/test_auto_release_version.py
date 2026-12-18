#!/usr/bin/env python3
"""Unit tests for .github/scripts/auto_release_version.py."""

from __future__ import annotations

import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from auto_release_version import (
    ExistingTag,
    compute_next_release,
    parse_gradle_baseline,
)


SAMPLE_GRADLE = """
android {
  defaultConfig {
    applicationId = "com.aistudio.gamemacro.kqvnpx"
    val baseVersionCode = 9
    val baseVersionName = "1.3.5"
    versionCode = baseVersionCode
    versionName = baseVersionName
  }
}
"""


class AutoReleaseVersionTest(unittest.TestCase):
    def test_parse_gradle_baseline(self) -> None:
        code, ver = parse_gradle_baseline(SAMPLE_GRADLE)
        self.assertEqual(code, 9)
        self.assertEqual(ver, (1, 3, 5))

    def test_first_automatic_release_advances_past_baseline(self) -> None:
        res = compute_next_release(
            target_sha="a" * 40,
            base_version_code=9,
            base_version_tuple=(1, 3, 5),
            existing_tags=[],
            existing_releases=[],
            ancestor_tags=[],
        )
        self.assertFalse(res["already_released"])
        self.assertEqual(res["tag"], "v1.3.6")
        self.assertEqual(res["version_name"], "1.3.6")
        self.assertEqual(res["version_code"], 10)
        self.assertEqual(res["prev_tag"], "")

    def test_subsequent_automatic_releases_increment_sequentially_without_gradle_edits(self) -> None:
        t1 = ExistingTag(
            tag="v1.3.6",
            commit_sha="1" * 40,
            annotation="MacroX v1.3.6\n\nMacroX-Version-Code: 10\nMacroX-Version-Name: 1.3.6\n",
            gradle_version_code=9,
        )
        r1 = {"tag_name": "v1.3.6", "body": "- **Version:** `1.3.6` (`versionCode` `10`)"}
        res = compute_next_release(
            target_sha="2" * 40,
            base_version_code=9,
            base_version_tuple=(1, 3, 5),
            existing_tags=[t1],
            existing_releases=[r1],
            ancestor_tags=["v1.3.6"],
        )
        self.assertFalse(res["already_released"])
        self.assertEqual(res["tag"], "v1.3.7")
        self.assertEqual(res["version_name"], "1.3.7")
        self.assertEqual(res["version_code"], 11)
        self.assertEqual(res["prev_tag"], "v1.3.6")

    def test_duplicate_commit_is_skipped(self) -> None:
        sha = "deadbeef" * 5
        t1 = ExistingTag(
            tag="v1.3.6",
            commit_sha=sha,
            annotation="MacroX-Version-Code: 10",
            gradle_version_code=9,
        )
        r1 = {"tag_name": "v1.3.6", "body": "versionCode 10"}
        res = compute_next_release(
            target_sha=sha,
            base_version_code=9,
            base_version_tuple=(1, 3, 5),
            existing_tags=[t1],
            existing_releases=[r1],
            ancestor_tags=["v1.3.6"],
        )
        self.assertTrue(res["already_released"])
        self.assertEqual(res["existing_tag"], "v1.3.6")

    def test_manual_minor_bump_in_gradle_is_honored_without_version_code_regression(self) -> None:
        t1 = ExistingTag(
            tag="v1.3.8",
            commit_sha="3" * 40,
            annotation="MacroX-Version-Code: 12",
            gradle_version_code=9,
        )
        res = compute_next_release(
            target_sha="4" * 40,
            base_version_code=11,  # even if someone forgot to bump past 12
            base_version_tuple=(1, 4, 0),
            existing_tags=[t1],
            existing_releases=[{"tag_name": "v1.3.8", "body": "versionCode 12"}],
            ancestor_tags=["v1.3.8"],
        )
        self.assertFalse(res["already_released"])
        self.assertEqual(res["tag"], "v1.4.0")
        self.assertEqual(res["version_name"], "1.4.0")
        self.assertEqual(res["version_code"], 13)  # strictly > 12, never regresses!

    def test_v140_version_13_bump_over_v138_and_subsequent_increment(self) -> None:
        t_prev = ExistingTag(
            tag="v1.3.8",
            commit_sha="7" * 40,
            annotation="MacroX v1.3.8\n\nMacroX-Version-Code: 12\nMacroX-Version-Name: 1.3.8\n",
            gradle_version_code=9,
        )
        r_prev = {"tag_name": "v1.3.8", "body": "- **Version:** `1.3.8` (`versionCode` `12`)"}

        # First push after setting baseVersionName="1.4.0", baseVersionCode=13 -> exact v1.4.0 / 13
        res_140 = compute_next_release(
            target_sha="8" * 40,
            base_version_code=13,
            base_version_tuple=(1, 4, 0),
            existing_tags=[t_prev],
            existing_releases=[r_prev],
            ancestor_tags=["v1.3.8"],
        )
        self.assertFalse(res_140["already_released"])
        self.assertEqual(res_140["tag"], "v1.4.0")
        self.assertEqual(res_140["version_name"], "1.4.0")
        self.assertEqual(res_140["version_code"], 13)
        self.assertEqual(res_140["prev_tag"], "v1.3.8")

        # Subsequent push without touching Gradle -> increments automatically to v1.4.1 / 14
        t_140 = ExistingTag(
            tag="v1.4.0",
            commit_sha="8" * 40,
            annotation="MacroX v1.4.0\n\nMacroX-Version-Code: 13\nMacroX-Version-Name: 1.4.0\n",
            gradle_version_code=13,
        )
        r_140 = {"tag_name": "v1.4.0", "body": "- **Version:** `1.4.0` (`versionCode` `13`)"}
        res_141 = compute_next_release(
            target_sha="9" * 40,
            base_version_code=13,
            base_version_tuple=(1, 4, 0),
            existing_tags=[t_prev, t_140],
            existing_releases=[r_prev, r_140],
            ancestor_tags=["v1.3.8", "v1.4.0"],
        )
        self.assertFalse(res_141["already_released"])
        self.assertEqual(res_141["tag"], "v1.4.1")
        self.assertEqual(res_141["version_name"], "1.4.1")
        self.assertEqual(res_141["version_code"], 14)

    def test_deleted_release_or_orphan_tag_never_reuses_version(self) -> None:
        # Tag v1.3.6 exists (even without GitHub release) and Release v1.3.7 exists (even without Git tag)
        t_orphan = ExistingTag(
            tag="v1.3.6",
            commit_sha="5" * 40,
            annotation="MacroX-Version-Code: 10",
            gradle_version_code=9,
        )
        r_orphan = {"tag_name": "v1.3.7", "body": "- **Version:** `1.3.7` (`versionCode` `11`)"}
        res = compute_next_release(
            target_sha="6" * 40,
            base_version_code=9,
            base_version_tuple=(1, 3, 5),
            existing_tags=[t_orphan],
            existing_releases=[r_orphan],
            ancestor_tags=["v1.3.6"],
        )
        self.assertFalse(res["already_released"])
        self.assertEqual(res["tag"], "v1.3.8")
        self.assertEqual(res["version_code"], 12)

    def test_cli_end_to_end_with_real_git_repo(self) -> None:
        with tempfile.TemporaryDirectory(prefix="macrox-ver-test-") as td:
            repo = Path(td)
            subprocess.run(["git", "init", "-b", "main"], cwd=repo, check=True, stdout=subprocess.DEVNULL)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=repo, check=True)
            (repo / "app").mkdir()
            (repo / "app/build.gradle.kts").write_text(SAMPLE_GRADLE, encoding="utf-8")
            subprocess.run(["git", "add", "."], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-m", "Initial baseline"], cwd=repo, check=True, stdout=subprocess.DEVNULL)
            sha1 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

            rel_json = repo / "releases.json"
            rel_json.write_text("[]", encoding="utf-8")

            script = Path(__file__).resolve().parent / "auto_release_version.py"
            out1 = json.loads(
                subprocess.check_output(
                    ["python3", str(script), "--repo-dir", str(repo), "--target-sha", sha1, "--releases-json", str(rel_json)],
                    text=True,
                )
            )
            self.assertFalse(out1["already_released"])
            self.assertEqual(out1["tag"], "v1.3.6")
            self.assertEqual(out1["version_code"], 10)

            # Simulate annotated tag & GitHub release creation for sha1
            subprocess.run(
                ["git", "tag", "-a", "v1.3.6", sha1, "-m", "MacroX v1.3.6", "-m", "MacroX-Version-Code: 10"],
                cwd=repo,
                check=True,
            )
            rel_json.write_text(
                json.dumps([{"tag_name": "v1.3.6", "body": "`1.3.6` (`versionCode` `10`)"}]),
                encoding="utf-8",
            )

            # Re-running on sha1 must skip duplicate publication
            out_dup = json.loads(
                subprocess.check_output(
                    ["python3", str(script), "--repo-dir", str(repo), "--target-sha", sha1, "--releases-json", str(rel_json)],
                    text=True,
                )
            )
            self.assertTrue(out_dup["already_released"])
            self.assertEqual(out_dup["existing_tag"], "v1.3.6")

            # New commit without changing app/build.gradle.kts must advance to v1.3.7 (versionCode 11)
            (repo / "README.md").write_text("update\n", encoding="utf-8")
            subprocess.run(["git", "add", "."], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-m", "feat: add change"], cwd=repo, check=True, stdout=subprocess.DEVNULL)
            sha2 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

            out2 = json.loads(
                subprocess.check_output(
                    ["python3", str(script), "--repo-dir", str(repo), "--target-sha", sha2, "--releases-json", str(rel_json)],
                    text=True,
                )
            )
            self.assertFalse(out2["already_released"])
            self.assertEqual(out2["tag"], "v1.3.7")
            self.assertEqual(out2["version_name"], "1.3.7")
            self.assertEqual(out2["version_code"], 11)
            self.assertEqual(out2["prev_tag"], "v1.3.6")


if __name__ == "__main__":
    unittest.main()
