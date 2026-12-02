#!/usr/bin/env python3
"""Unit tests for generate_release_notes.py."""

from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import generate_release_notes as grn


class ClassifyTests(unittest.TestCase):
    def test_explicit_label_overrides_branch_prefix(self) -> None:
        category = grn.classify(
            title="Fix crash on startup",
            branch="feat/startup-rework",
            labels={"bug"},
            author="contributor",
        )
        self.assertEqual(category, "fixes")

    def test_maintainer_label_overrides_auto_applied_branch_label(self) -> None:
        category = grn.classify(
            title="Fix startup regression",
            branch="feat/startup-rework",
            labels={"feature", "bug"},
            author="contributor",
        )
        self.assertEqual(category, "fixes")

    def test_skip_label_excludes_change(self) -> None:
        self.assertIsNone(
            grn.classify(
                title="Add new screen",
                branch="feat/new-screen",
                labels={"feature", "skip-changelog"},
                author="contributor",
            )
        )

    def test_conventional_commit_dependency_bumps_classify_as_dependencies(self) -> None:
        self.assertEqual(
            grn.classify("chore(deps): bump kotlin from 2.0 to 2.1", "", set(), "dev"),
            "dependencies",
        )
        self.assertEqual(
            grn.classify("build(deps-dev): update junit", "", set(), "dev"),
            "dependencies",
        )
        self.assertEqual(
            grn.classify("deps: upgrade okhttp to 5.0", "", set(), "dev"),
            "dependencies",
        )
        self.assertEqual(
            grn.classify("Bump versionName to 3.0", "", set(), "dev"),
            "maintenance",
        )

    def test_weblate_branch_matching_is_exact(self) -> None:
        self.assertEqual(
            grn.classify("Update strings", "weblate/main", set(), "dev"),
            "translations",
        )
        self.assertEqual(
            grn.classify("Update strings", "l10n_main", set(), "dev"),
            "translations",
        )
        self.assertNotEqual(
            grn.classify("Unrelated change", "weblatex-experiment", set(), "dev"),
            "translations",
        )


class ParsingAndVerificationTests(unittest.TestCase):
    def test_nul_framed_log_preserves_unicode_line_separators_and_unit_separators_in_body(self) -> None:
        raw = (
            "aaa111\x1fparent1\x1fFix crash\u2028in list\x1fAlice\x1fBody line 1\x1fwith unit sep\nBody line 2\x00"
            "bbb222\x1fparent2\x1fAdd export\x1fBob\x1f\x00"
        )
        commits = grn.parse_nul_git_log(raw)
        self.assertEqual(len(commits), 2)
        self.assertEqual(commits[0].sha, "aaa111")
        self.assertEqual(commits[0].subject, "Fix crash\u2028in list")
        self.assertEqual(commits[0].author, "Alice")
        self.assertIn("\x1fwith unit sep", commits[0].body)
        self.assertEqual(commits[1].sha, "bbb222")

    def test_unrelated_open_pr_with_skip_label_cannot_suppress_commit(self) -> None:
        commit = grn.GitCommit(
            sha="deadbeef",
            parents=["parent1"],
            subject="Fix critical wake crash (#999)",
            body="",
            author="Alice",
        )
        with (
            mock.patch.object(grn, "first_parent_commits", return_value=[commit]),
            mock.patch.object(grn, "fetch_prs_for_commit", return_value=[]),
            mock.patch.object(
                grn,
                "fetch_pr_metadata",
                return_value={
                    "number": 999,
                    "merged_at": None,
                    "title": "Unrelated open PR",
                    "labels": [{"name": "skip-changelog"}],
                },
            ),
        ):
            items = grn.collect_changes("owner/repo", "v1.0.0", "v1.0.1", token="dummy-token")

        self.assertEqual(len(items), 1)
        self.assertEqual(items[0].category, "fixes")
        self.assertIsNone(items[0].pr_number)
        self.assertIn("(#999)", items[0].title)

    def test_merge_commit_prefers_merge_body_over_child_tip_when_offline(self) -> None:
        merge_commit = grn.GitCommit(
            sha="111222",
            parents=["base1", "head2"],
            subject="Merge pull request #1712 from owner/feat/pure-foss",
            body="Remove closed-source Firebase dependencies\n\nDetailed body...",
            author="Maintainer",
        )
        with (
            mock.patch.object(grn, "first_parent_commits", return_value=[merge_commit]),
            mock.patch.object(grn, "merge_commit_first_child_subject", return_value="Address review nit"),
        ):
            items = grn.collect_changes("owner/repo", "v1.0.0", "v1.0.1", token=None)

        self.assertEqual(len(items), 1)
        self.assertEqual(items[0].title, "Remove closed-source Firebase dependencies")
        self.assertEqual(items[0].category, "features")
        # Offline mode does not claim an API-verified PR number.
        self.assertIsNone(items[0].pr_number)


class FormattingTests(unittest.TestCase):
    def test_markdown_and_newlines_are_escaped_in_github_notes(self) -> None:
        items = [
            grn.ChangeItem(
                title="Fix *bold* _it_ ~strike~ &amp; www.example.com [link](https://example.com) <img src=x> `code`\nsecond line",
                category="fixes",
                pr_number=42,
                author="alice",
            )
        ]
        notes = grn.format_github_notes(items, "owner/repo", "v1.0.0", "v1.0.1")
        self.assertIn(
            r"- Fix \*bold\* \_it\_ \~strike\~ \&amp; www\.example.com \[link\](https\://example.com) \<img src=x\> \`code\` second line (by @alice in #42)",
            notes,
        )
        self.assertNotIn("\nsecond line", notes)

    def test_play_whatsnew_respects_500_char_limit_without_mid_word_cut(self) -> None:
        items = [
            grn.ChangeItem(title=f"Feature number {i} with a reasonably descriptive user-facing summary", category="features")
            for i in range(20)
        ]
        whatsnew = grn.format_play_whatsnew(items)
        self.assertLessEqual(len(whatsnew), grn.PLAY_STORE_MAX_CHARS)
        self.assertTrue(whatsnew.endswith("- And more improvements..."))


class PreviousTagSelectionTests(unittest.TestCase):
    def _git(self, cwd: Path, *args: str) -> str:
        env = {
            **os.environ,
            "GIT_AUTHOR_NAME": "Test",
            "GIT_AUTHOR_EMAIL": "test@example.com",
            "GIT_COMMITTER_NAME": "Test",
            "GIT_COMMITTER_EMAIL": "test@example.com",
        }
        return subprocess.run(
            ["git", *args],
            cwd=cwd,
            env=env,
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ).stdout.strip()

    def test_previous_tag_excludes_same_commit_side_branch_and_newer_series(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            self._git(repo, "init", "-b", "main")
            (repo / "f.txt").write_text("1\n", encoding="utf-8")
            self._git(repo, "add", "f.txt")
            self._git(repo, "commit", "-m", "init")
            self._git(repo, "tag", "v2.0.4")

            # Maintenance branch off v2.0.4
            self._git(repo, "checkout", "-b", "release-2.0")
            (repo / "f.txt").write_text("2.0.5\n", encoding="utf-8")
            self._git(repo, "commit", "-am", "fix: hotfix")
            self._git(repo, "tag", "v2.0.5")
            self._git(repo, "tag", "v2.0.5-rc1")  # same commit tag

            # Main advances to v3.0.0 with a tagged side branch merged in
            self._git(repo, "checkout", "main")
            self._git(repo, "checkout", "-b", "side")
            (repo / "side.txt").write_text("side\n", encoding="utf-8")
            self._git(repo, "add", "side.txt")
            self._git(repo, "commit", "-m", "feat: side work")
            self._git(repo, "tag", "v2.9.9")  # side-branch tag, not first-parent

            self._git(repo, "checkout", "main")
            self._git(repo, "merge", "--no-ff", "side", "-m", "Merge pull request #10 from o/feat/side")
            self._git(repo, "tag", "v3.0.0")
            self._git(repo, "tag", "v3.0.0-fdroid")

            old_cwd = Path.cwd()
            try:
                os.chdir(repo)
                # Maintenance tag v2.0.5 finds v2.0.4 (ignores same-commit v2.0.5-rc1 and main's v3.0.0)
                self.assertEqual(grn.find_previous_tag("v2.0.5"), "v2.0.4")
                # Main tag v3.0.0 finds v2.0.4 on first-parent lineage (ignores side-branch v2.9.9 and -fdroid)
                self.assertEqual(grn.find_previous_tag("v3.0.0"), "v2.0.4")
                # Same-commit explicit override is rejected
                with self.assertRaises(ValueError):
                    grn.validate_previous_tag("v2.0.5-rc1", "v2.0.5")
            finally:
                os.chdir(old_cwd)


if __name__ == "__main__":
    unittest.main()
