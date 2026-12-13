#!/usr/bin/env python3
"""
Regression test verifying Python 3.8-3.11 syntax compatibility across all
.github/scripts/*.py files and all inline Python snippets embedded in
.github/workflows/*.yml, plus release workflow fallback control-flow invariants.
"""

from __future__ import annotations

import ast
import re
import tempfile
import textwrap
import unittest
from pathlib import Path

from release_apk_validator import write_github_outputs


REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
SCRIPTS_DIR = REPO_ROOT / ".github" / "scripts"
COMPAT_VERSIONS = ((3, 8), (3, 10), (3, 11))


def extract_inline_python_snippets(workflow_text: str) -> list[tuple[str, str]]:
    snippets: list[tuple[str, str]] = []

    # 1. Single-quoted inline `python3 -c '...'` snippets
    for idx, match in enumerate(re.finditer(r"python3\s+-c\s+'([^']*)'", workflow_text), start=1):
        snippets.append(("python3 -c #{}".format(idx), match.group(1)))

    # 2. Heredoc `python3 - ... <<'PY' ... PY` blocks
    heredoc_pattern = re.compile(r"<<'PY'\n(.*?)\n[ \t]*PY\b", re.DOTALL)
    for idx, match in enumerate(heredoc_pattern.finditer(workflow_text), start=1):
        snippets.append(("heredoc PY #{}".format(idx), textwrap.dedent(match.group(1))))

    return snippets


class WorkflowPythonCompatTest(unittest.TestCase):
    def test_all_script_files_parse_on_python_38_to_311(self) -> None:
        script_files = sorted(SCRIPTS_DIR.glob("*.py"))
        self.assertTrue(script_files, "Expected Python scripts under .github/scripts/")
        for script_path in script_files:
            source = script_path.read_text(encoding="utf-8")
            for py_ver in COMPAT_VERSIONS:
                try:
                    ast.parse(source, filename=str(script_path), feature_version=py_ver)
                except SyntaxError as exc:
                    self.fail(
                        "{} failed syntax check for Python {}.{}: {}".format(
                            script_path.name, py_ver[0], py_ver[1], exc
                        )
                    )

    def test_all_workflow_inline_python_parses_on_python_38_to_311(self) -> None:
        workflow_files = sorted(WORKFLOWS_DIR.glob("*.yml"))
        self.assertTrue(workflow_files, "Expected workflow files under .github/workflows/")
        found_any_snippet = False
        for wf_path in workflow_files:
            text = wf_path.read_text(encoding="utf-8")
            snippets = extract_inline_python_snippets(text)
            for label, code in snippets:
                found_any_snippet = True
                for py_ver in COMPAT_VERSIONS:
                    try:
                        ast.parse(code, filename="{}:{}".format(wf_path.name, label), feature_version=py_ver)
                    except SyntaxError as exc:
                        self.fail(
                            "{} ({}) failed syntax check for Python {}.{}: {}\nCode:\n{}".format(
                                wf_path.name, label, py_ver[0], py_ver[1], exc, code
                            )
                        )
        self.assertTrue(found_any_snippet, "Expected to inspect inline Python blocks in release.yml")

    def test_release_workflow_has_no_escaped_quote_fstrings_and_guards_fallback(self) -> None:
        release_yml = (WORKFLOWS_DIR / "release.yml").read_text(encoding="utf-8")
        # Ensure the exact broken f-string pattern can never return
        self.assertNotIn(r'd[\"size_bytes\"]', release_yml)
        self.assertNotIn(r'd[\"apk_path\"]', release_yml)
        self.assertNotRegex(release_yml, r'f"[^"]*\\["\'][^"]*"')

        # Ensure fallback step is skipped whenever both primary_build and primary_validate succeed
        self.assertIn(
            "if: steps.meta.outputs.should_release == 'true' && "
            "(steps.primary_build.outcome != 'success' || steps.primary_validate.outcome != 'success')",
            release_yml,
        )
        # Ensure primary validation stages and writes GITHUB_OUTPUT via release_apk_validator.py
        self.assertIn("--stage-apk", release_yml)
        self.assertIn("--github-output", release_yml)

    def test_write_github_outputs_formats_metadata_safely(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_file = Path(td) / "github_output"
            write_github_outputs(
                out_file,
                {
                    "apk_path": "/tmp/MacroX-v1.3.6-release.apk",
                    "apk_name": "MacroX-v1.3.6-release.apk",
                    "size_bytes": 9574182,
                    "sha256": "a" * 64,
                    "version_code": 10,
                    "version_name": "1.3.6",
                },
            )
            lines = out_file.read_text(encoding="utf-8").splitlines()
            self.assertEqual(
                lines,
                [
                    "apk_path=/tmp/MacroX-v1.3.6-release.apk",
                    "apk_name=MacroX-v1.3.6-release.apk",
                    "apk_size=9574182",
                    "apk_sha256=" + ("a" * 64),
                    "apk_version_code=10",
                    "apk_version_name=1.3.6",
                ],
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
