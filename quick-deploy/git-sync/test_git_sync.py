#!/usr/bin/env python3
"""End-to-end integration tests for Plan B incremental git bundle export,
email replacement, and private Git mirror push."""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from git_bundle_exporter import ExporterConfig, GitBundleExporter
from git_bundle_importer import GitBundleImporter, ImporterConfig
from git_sync_common import EmailIdentity, EmailRewriteRule, GitRunner


def run_git(repo: Path, args: list[str], env_extra: dict | None = None) -> str:
    env = os.environ.copy()
    if env_extra:
        env.update(env_extra)
    proc = subprocess.run(
        ["git"] + args,
        cwd=str(repo),
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    return proc.stdout.strip()


class TestPlanBGitSync(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="git-sync-e2e-")
        self.root = Path(self.tmp.name)

        self.origin_git = self.root / "origin.git"
        self.private_git = self.root / "private.git"
        self.work_ext = self.root / "work_ext"
        self.ferry_dir = self.root / "ferry_inbox"
        self.exp_work = self.root / "exporter_work"
        self.imp_work = self.root / "importer_work"

        run_git(self.root, ["init", "--bare", str(self.origin_git)])
        run_git(self.root, ["init", "--bare", str(self.private_git)])
        run_git(self.root, ["clone", str(self.origin_git), str(self.work_ext)])

        self.email_rule = EmailRewriteRule(
            exact_email_map={
                "alice@gmail.com": EmailIdentity(
                    email="alice.zhang@corp.internal", name="Alice Zhang"
                )
            },
            domain_map={"vendor.io": "corp.internal"},
            fallback_mode="REPLACE_DOMAIN",
            fallback_domain="sync.corp.internal",
            rewrite_author=True,
            rewrite_committer=True,
            rewrite_tagger=True,
            rewrite_trailers=True,
        )

        self.exporter = GitBundleExporter(
            ExporterConfig(
                mirror_id="demo-repo",
                source_url=str(self.origin_git),
                work_dir=self.exp_work,
                output_dir=self.ferry_dir,
                sync_tags=True,
            )
        )
        self.importer = GitBundleImporter(
            ImporterConfig(
                mirror_id="demo-repo",
                target_repo_url=str(self.private_git),
                work_dir=self.imp_work,
                inbox_dir=self.ferry_dir,
                email_rewrite_rule=self.email_rule,
                sync_tags=True,
                prune_target_refs=True,
                force_push=True,
            )
        )

    def tearDown(self):
        self.tmp.cleanup()

    def _commit(
        self,
        filename: str,
        content: str,
        msg: str,
        name: str,
        email: str,
        date: str = "2026-10-01T10:00:00+08:00",
    ) -> str:
        (self.work_ext / filename).write_text(content, encoding="utf-8")
        run_git(self.work_ext, ["add", filename])
        env = {
            "GIT_AUTHOR_NAME": name,
            "GIT_AUTHOR_EMAIL": email,
            "GIT_AUTHOR_DATE": date,
            "GIT_COMMITTER_NAME": name,
            "GIT_COMMITTER_EMAIL": email,
            "GIT_COMMITTER_DATE": date,
        }
        run_git(self.work_ext, ["commit", "-m", msg], env_extra=env)
        return run_git(self.work_ext, ["rev-parse", "HEAD"])

    def test_full_incremental_email_rewrite_and_edge_cases(self):
        # 1. Create initial history on main + dev + merge + tags + simulated gpgsig + hidden PR ref
        c1 = self._commit(
            "README.md",
            "hello\n",
            "初始提交\n\nSigned-off-by: Alice <alice@gmail.com>",
            "Alice",
            "alice@gmail.com",
            "2026-10-01T09:00:00+08:00",
        )
        run_git(self.work_ext, ["branch", "-M", "main"])
        run_git(self.work_ext, ["checkout", "-b", "dev"])
        c2 = self._commit(
            "feature.txt",
            "feat1\n",
            "dev feature",
            "Bob",
            "bob@vendor.io",
            "2026-10-01T10:00:00+08:00",
        )
        run_git(self.work_ext, ["checkout", "main"])
        c3 = self._commit(
            "app.txt",
            "v1\n",
            "main commit by contributor",
            "Carol",
            "carol@opensource.org",
            "2026-10-01T11:00:00+08:00",
        )
        # Merge dev into main
        merge_env = {
            "GIT_AUTHOR_NAME": "Alice",
            "GIT_AUTHOR_EMAIL": "alice@gmail.com",
            "GIT_AUTHOR_DATE": "2026-10-01T12:00:00+08:00",
            "GIT_COMMITTER_NAME": "Bob",
            "GIT_COMMITTER_EMAIL": "bob@vendor.io",
            "GIT_COMMITTER_DATE": "2026-10-01T12:00:00+08:00",
        }
        run_git(self.work_ext, ["merge", "--no-ff", "dev", "-m", "Merge dev into main"], env_extra=merge_env)

        # Also fabricate a commit with a gpgsig header directly in origin.git on branch signed-br
        runner = GitRunner()
        base_tree = run_git(self.work_ext, ["rev-parse", "HEAD^{tree}"])
        signed_raw = (
            f"tree {base_tree}\n"
            f"parent {c3}\n"
            "author Alice <alice@gmail.com> 1790000000 +0800\n"
            "committer Alice <alice@gmail.com> 1790000000 +0800\n"
            "gpgsig -----BEGIN PGP SIGNATURE-----\n"
            " iQEzBAABCAAdFiEEFAKE\n"
            " -----END PGP SIGNATURE-----\n"
            "\n"
            "signed commit\n"
        ).encode("utf-8")
        run_git(self.work_ext, ["push", "origin", "main", "dev"])
        signed_oid = runner.run(
            ["hash-object", "-t", "commit", "-w", "--stdin"],
            cwd=self.origin_git,
            input_bytes=signed_raw,
        ).stdout.decode("ascii").strip()
        run_git(self.origin_git, ["update-ref", "refs/heads/signed-br", signed_oid])

        # Create lightweight tag + annotated tag + nested annotated tag + platform hidden ref
        run_git(self.work_ext, ["tag", "v0.1-light", c1])
        run_git(
            self.work_ext,
            ["tag", "-a", "v1.0", "-m", "Release 1.0"],
            env_extra={
                "GIT_COMMITTER_NAME": "Alice",
                "GIT_COMMITTER_EMAIL": "alice@gmail.com",
                "GIT_COMMITTER_DATE": "2026-10-01T13:00:00+08:00",
            },
        )
        run_git(self.work_ext, ["push", "origin", "--tags"])
        # Nested annotated tag pointing to v1.0 tag object
        v1_tag_oid = run_git(self.origin_git, ["rev-parse", "refs/tags/v1.0"])
        nested_tag_raw = (
            f"object {v1_tag_oid}\n"
            "type tag\n"
            "tag v1.0-nested\n"
            "tagger Bob <bob@vendor.io> 1790001000 +0800\n"
            "\n"
            "nested tag\n"
            "-----BEGIN PGP SIGNATURE-----\n"
            "FAKE_TAG_SIG\n"
            "-----END PGP SIGNATURE-----\n"
        ).encode("utf-8")
        nested_oid = runner.run(
            ["hash-object", "-t", "tag", "-w", "--stdin"],
            cwd=self.origin_git,
            input_bytes=nested_tag_raw,
        ).stdout.decode("ascii").strip()
        run_git(self.origin_git, ["update-ref", "refs/tags/v1.0-nested", nested_oid])
        # Simulate GitHub PR hidden ref in origin.git (must NOT be synced)
        run_git(self.origin_git, ["update-ref", "refs/pull/1/head", c2])

        # --- Sync #1: Full initial sync ---
        zip1 = self.exporter.export_once()
        self.assertIsNotNone(zip1)
        self.assertIn("000001-full", zip1.name)

        recs1 = self.importer.scan_inbox_once()
        self.assertEqual(len(recs1), 1)
        self.assertEqual(recs1[0]["seq"], 1)
        self.assertTrue(recs1[0]["isFull"])

        # Verify private.git has NO external emails, NO hidden refs, NO gpgsig
        priv_refs = run_git(self.private_git, ["show-ref"])
        self.assertNotIn("refs/pull/", priv_refs)
        self.assertNotIn("refs/upstream/", priv_refs)
        self.assertIn("refs/heads/main", priv_refs)
        self.assertIn("refs/heads/dev", priv_refs)
        self.assertIn("refs/heads/signed-br", priv_refs)
        self.assertIn("refs/tags/v1.0", priv_refs)
        self.assertIn("refs/tags/v1.0-nested", priv_refs)
        self.assertIn("refs/tags/v0.1-light", priv_refs)

        all_emails_dump = run_git(
            self.private_git,
            ["log", "--all", "--format=%an <%ae> | %cn <%ce> | %B"],
        )
        self.assertNotIn("alice@gmail.com", all_emails_dump)
        self.assertNotIn("bob@vendor.io", all_emails_dump)
        self.assertNotIn("carol@opensource.org", all_emails_dump)
        self.assertIn("Alice Zhang <alice.zhang@corp.internal>", all_emails_dump)
        self.assertIn("Signed-off-by: Alice Zhang <alice.zhang@corp.internal>", all_emails_dump)
        self.assertIn("Bob <bob@corp.internal>", all_emails_dump)
        self.assertIn("Carol <carol@sync.corp.internal>", all_emails_dump)
        self.assertIn("初始提交", all_emails_dump)

        # Verify gpgsig was stripped on signed-br
        signed_priv_raw = run_git(self.private_git, ["cat-file", "commit", "refs/heads/signed-br"])
        self.assertNotIn("gpgsig", signed_priv_raw)

        # Verify annotated tagger emails replaced and PGP signature stripped
        v1_priv_raw = run_git(self.private_git, ["cat-file", "tag", "refs/tags/v1.0"])
        self.assertIn("Alice Zhang <alice.zhang@corp.internal>", v1_priv_raw)
        nested_priv_raw = run_git(self.private_git, ["cat-file", "tag", "refs/tags/v1.0-nested"])
        self.assertIn("Bob <bob@corp.internal>", nested_priv_raw)
        self.assertNotIn("BEGIN PGP SIGNATURE", nested_priv_raw)

        # Verify file tree in private.git matches origin.git identically
        orig_main_tree = run_git(self.origin_git, ["rev-parse", "refs/heads/main^{tree}"])
        priv_main_tree = run_git(self.private_git, ["rev-parse", "refs/heads/main^{tree}"])
        self.assertEqual(orig_main_tree, priv_main_tree)

        # Record private main SHA before incremental sync
        priv_main_sha_seq1 = run_git(self.private_git, ["rev-parse", "refs/heads/main"])

        # --- Sync #2: Incremental commit on main ---
        self._commit(
            "app.txt",
            "v2\n",
            "incremental commit",
            "Alice",
            "alice@gmail.com",
            "2026-10-02T09:00:00+08:00",
        )
        run_git(self.work_ext, ["push", "origin", "main"])

        # No-op check before commit? Right now we pushed 1 commit -> export seq 2
        zip2 = self.exporter.export_once()
        self.assertIsNotNone(zip2)
        self.assertIn("000002-inc", zip2.name)
        recs2 = self.importer.scan_inbox_once()
        self.assertEqual(recs2[0]["seq"], 2)
        self.assertEqual(recs2[0]["rewrittenCommits"], 1)

        # CRITICAL INVARIANT: Parent of new private main MUST equal priv_main_sha_seq1!
        priv_main_parent_seq2 = run_git(self.private_git, ["rev-parse", "refs/heads/main^1"])
        self.assertEqual(priv_main_sha_seq1, priv_main_parent_seq2)

        # --- No-op export returns None ---
        self.assertIsNone(self.exporter.export_once())

        # --- Sync #3: Zero-new-object branch creation + branch deletion ---
        run_git(self.work_ext, ["push", "origin", "HEAD~1:refs/heads/release-1.0"])
        run_git(self.work_ext, ["push", "origin", ":dev"])
        zip3 = self.exporter.export_once()
        self.assertIsNotNone(zip3)
        recs3 = self.importer.scan_inbox_once()
        self.assertEqual(recs3[0]["seq"], 3)
        self.assertFalse(recs3[0]["hasBundle"])

        priv_refs3 = run_git(self.private_git, ["show-ref"])
        self.assertIn("refs/heads/release-1.0", priv_refs3)
        self.assertNotIn("refs/heads/dev", priv_refs3)
        self.assertEqual(
            run_git(self.private_git, ["rev-parse", "refs/heads/release-1.0"]),
            priv_main_sha_seq1,
        )

        # --- Sync #4: Force-push reset backward on main ---
        run_git(self.work_ext, ["reset", "--hard", "HEAD~1"])
        run_git(self.work_ext, ["push", "--force", "origin", "main"])
        zip4 = self.exporter.export_once()
        self.assertIsNotNone(zip4)
        recs4 = self.importer.scan_inbox_once()
        self.assertEqual(recs4[0]["seq"], 4)
        self.assertEqual(
            run_git(self.private_git, ["rev-parse", "refs/heads/main"]),
            priv_main_sha_seq1,
        )

        # --- Sync #5: Rebuild after updating email mapping for Carol ---
        self.importer.config.email_rewrite_rule.exact_email_map["carol@opensource.org"] = (
            EmailIdentity(email="carol.li@corp.internal", name="Carol Li")
        )
        rebuild_stats = self.importer.rebuild_and_push()
        self.assertGreater(rebuild_stats["rewrittenCommits"], 0)
        rebuilt_dump = run_git(self.private_git, ["log", "--all", "--format=%an <%ae>"])
        self.assertIn("Carol Li <carol.li@corp.internal>", rebuilt_dump)
        self.assertNotIn("carol@sync.corp.internal", rebuilt_dump)

        # --- Sync #6: Out-of-order rejection, healed by --full ---
        self._commit("inc.txt", "inc\n", "c5", "Bob", "bob@vendor.io", "2026-10-03T09:00:00+08:00")
        run_git(self.work_ext, ["push", "origin", "main"])
        lost_zip = self.exporter.export_once()
        self.assertIsNotNone(lost_zip)
        lost_zip.unlink()  # simulate lost ferry packet seq=5

        self._commit("inc2.txt", "inc2\n", "c6", "Bob", "bob@vendor.io", "2026-10-03T10:00:00+08:00")
        run_git(self.work_ext, ["push", "origin", "main"])
        bad_zip = self.exporter.export_once()  # seq=6 incremental
        with self.assertRaises(RuntimeError):
            self.importer.scan_inbox_once()
        # Move failed file aside happened automatically; now force full recovery packet seq=7
        self._commit("inc3.txt", "inc3\n", "c7", "Bob", "bob@vendor.io", "2026-10-03T11:00:00+08:00")
        run_git(self.work_ext, ["push", "origin", "main"])
        full_recovery = self.exporter.export_once(force_full=True)
        self.assertIn("000007-full", full_recovery.name)
        recs_heal = self.importer.scan_inbox_once()
        self.assertEqual(recs_heal[0]["seq"], 7)
        self.assertEqual(
            run_git(self.origin_git, ["rev-parse", "refs/heads/main^{tree}"]),
            run_git(self.private_git, ["rev-parse", "refs/heads/main^{tree}"]),
        )

    def test_branch_filter_preserves_internal_branches(self):
        self._commit("f.txt", "1\n", "init", "Bob", "bob@vendor.io")
        run_git(self.work_ext, ["branch", "-M", "main"])
        run_git(self.work_ext, ["checkout", "-b", "feature/wip"])
        self._commit("w.txt", "2\n", "wip", "Bob", "bob@vendor.io")
        run_git(self.work_ext, ["push", "origin", "main", "feature/wip"])

        # Seed an internal-only branch in private.git
        run_git(self.work_ext, ["push", str(self.private_git), "main:refs/heads/internal/deploy-cfg"])

        filtered_importer = GitBundleImporter(
            ImporterConfig(
                mirror_id="demo-repo",
                target_repo_url=str(self.private_git),
                work_dir=self.imp_work,
                inbox_dir=self.ferry_dir,
                email_rewrite_rule=self.email_rule,
                sync_tags=True,
                prune_target_refs=True,
                force_push=True,
                branch_include_prefixes=["main"],
            )
        )
        self.exporter.export_once()
        filtered_importer.scan_inbox_once()

        priv_refs = run_git(self.private_git, ["show-ref"])
        self.assertIn("refs/heads/main", priv_refs)
        self.assertIn("refs/heads/internal/deploy-cfg", priv_refs)
        self.assertNotIn("refs/heads/feature/wip", priv_refs)

    def test_batch_inbox_ordering_with_numeric_prefix_in_filename(self):
        self._commit("a.txt", "1\n", "c1", "Alice", "alice@gmail.com", "2026-10-01T09:00:00+08:00")
        run_git(self.work_ext, ["branch", "-M", "main"])
        run_git(self.work_ext, ["push", "origin", "main"])
        z1 = self.exporter.export_once()

        self._commit("b.txt", "2\n", "c2", "Alice", "alice@gmail.com", "2026-10-01T10:00:00+08:00")
        run_git(self.work_ext, ["push", "origin", "main"])
        z2 = self.exporter.export_once()

        # Rename both packets with a leading numeric suffix in mirror prefix to verify rightmost seq sort
        z1.rename(z1.parent / f"app-99-{z1.name}")
        z2.rename(z2.parent / f"app-99-{z2.name}")

        recs = self.importer.scan_inbox_once()
        self.assertEqual([r["seq"] for r in recs], [1, 2])


if __name__ == "__main__":
    unittest.main(verbosity=2)
