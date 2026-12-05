#!/usr/bin/env python3
"""
Intranet Git Bundle Importer, Incremental Email Rewriter & Private Git Pusher (Plan B).

Receives sync-*.zip packets produced by `git_bundle_exporter.py`, unpacks commits
into an isolated `refs/upstream/*` namespace inside a bare staging repository,
incrementally rewrites only newly added commits and annotated tags according to
EmailRewriteRule (persisting `orig_sha -> rewritten_sha` in `sha-map.tsv` so
previously synced commit SHAs never change), updates `refs/rewritten/*`, and
pushes ONLY the rewritten branches/tags to the private intranet Git repository.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import shutil
import signal
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

from git_sync_common import (
    EmailRewriteRule,
    GitAuthConfig,
    GitRunner,
    ensure_bare_repo,
    extract_zip_safely,
    list_refs,
    matches_branch_filters,
    parse_commit_raw,
    read_git_objects_batch,
    rewrite_annotated_tag_raw,
    rewrite_ident_line,
    update_refs_batch,
)


@dataclass
class ImporterConfig:
    mirror_id: str
    target_repo_url: str
    work_dir: Path
    inbox_dir: Path
    auth: GitAuthConfig = field(default_factory=GitAuthConfig)
    email_rewrite_rule: EmailRewriteRule = field(default_factory=EmailRewriteRule)
    git_bin: str = "git"
    git_timeout_seconds: int = 600
    interval_seconds: int = 10
    sync_tags: bool = True
    prune_target_refs: bool = True
    force_push: bool = True
    branch_include_prefixes: List[str] = field(default_factory=list)
    branch_exclude_prefixes: List[str] = field(default_factory=list)

    @classmethod
    def from_file(cls, config_path: Path) -> "ImporterConfig":
        raw = json.loads(config_path.read_text(encoding="utf-8"))
        mirror_id = str(raw["mirrorId"]).strip()
        work_dir = Path(raw.get("workDir") or f"./workspaces/git-mirrors/{mirror_id}").expanduser()
        inbox_dir = Path(raw.get("inboxDir") or (work_dir / "inbox")).expanduser()
        return cls(
            mirror_id=mirror_id,
            target_repo_url=str(raw["targetRepoUrl"]).strip(),
            work_dir=work_dir,
            inbox_dir=inbox_dir,
            auth=GitAuthConfig.from_dict(raw.get("targetAuth")),
            email_rewrite_rule=EmailRewriteRule.from_dict(raw.get("emailRewriteRule")),
            git_bin=str(raw.get("gitBin") or "git"),
            git_timeout_seconds=int(raw.get("gitTimeoutSeconds") or 600),
            interval_seconds=int(raw.get("intervalSeconds") or 10),
            sync_tags=bool(raw.get("syncTags", True)),
            prune_target_refs=bool(raw.get("pruneTargetRefs", True)),
            force_push=bool(raw.get("forcePush", True)),
            branch_include_prefixes=list(raw.get("branchIncludePrefixes") or []),
            branch_exclude_prefixes=list(raw.get("branchExcludePrefixes") or []),
        )


class FileLock:
    def __init__(self, lock_path: Path):
        self.lock_path = lock_path
        self._fp = None

    def __enter__(self):
        self.lock_path.parent.mkdir(parents=True, exist_ok=True)
        self._fp = self.lock_path.open("w", encoding="utf-8")
        if os.name != "nt":
            import fcntl

            try:
                fcntl.flock(self._fp.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                self._fp.close()
                raise RuntimeError(f"Another importer process holds lock: {self.lock_path}")
        return self

    def __exit__(self, exc_type, exc_val, exc_tb):
        if self._fp is not None:
            if os.name != "nt":
                import fcntl

                try:
                    fcntl.flock(self._fp.fileno(), fcntl.LOCK_UN)
                except OSError:
                    pass
            self._fp.close()
            self._fp = None


class GitBundleImporter:
    def __init__(self, config: ImporterConfig):
        self.config = config
        self.runner = GitRunner(
            git_bin=config.git_bin, timeout_seconds=config.git_timeout_seconds
        )
        self.repo_dir = config.work_dir / "repo.git"
        self.sha_map_file = config.work_dir / "sha-map.tsv"
        self.state_file = config.work_dir / "importer-state.json"

    def _load_state(self) -> dict:
        if self.state_file.exists():
            return json.loads(self.state_file.read_text(encoding="utf-8"))
        return {"mirrorId": self.config.mirror_id, "lastAppliedSeq": 0, "imports": []}

    def _save_state(self, state: dict) -> None:
        self.config.work_dir.mkdir(parents=True, exist_ok=True)
        tmp = self.state_file.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(state, indent=2, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.state_file)

    def _load_sha_map(self) -> Dict[str, str]:
        mapping: Dict[str, str] = {}
        if not self.sha_map_file.exists():
            return mapping
        with self.sha_map_file.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                orig_sha, new_sha = line.split("\t", 1)
                mapping[orig_sha] = new_sha
        return mapping

    def _append_sha_map(self, new_entries: List[Tuple[str, str]]) -> None:
        if not new_entries:
            return
        self.sha_map_file.parent.mkdir(parents=True, exist_ok=True)
        with self.sha_map_file.open("a", encoding="utf-8") as f:
            for orig_sha, new_sha in new_entries:
                f.write(f"{orig_sha}\t{new_sha}\n")

    def _write_full_sha_map(self, sha_map: Dict[str, str]) -> None:
        self.sha_map_file.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.sha_map_file.with_suffix(".tsv.tmp")
        with tmp.open("w", encoding="utf-8") as f:
            for orig_sha, new_sha in sha_map.items():
                f.write(f"{orig_sha}\t{new_sha}\n")
        tmp.replace(self.sha_map_file)

    def import_zip(self, zip_path: Path) -> dict:
        with FileLock(self.config.work_dir / "importer.lock"):
            return self._import_zip_locked(zip_path)

    def _import_zip_locked(self, zip_path: Path) -> dict:
        ensure_bare_repo(self.runner, self.repo_dir)
        state = self._load_state()
        last_seq = int(state.get("lastAppliedSeq") or 0)

        with tempfile.TemporaryDirectory(prefix="git-import-") as tmp_dir_str:
            tmp_dir = Path(tmp_dir_str)
            extract_zip_safely(zip_path, tmp_dir)

            manifest_path = tmp_dir / "manifest.json"
            if not manifest_path.exists():
                raise ValueError(f"manifest.json missing in sync packet: {zip_path}")
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))

            pkg_mirror_id = str(manifest.get("mirrorId") or "")
            if pkg_mirror_id and pkg_mirror_id != self.config.mirror_id:
                raise ValueError(
                    f"Packet mirrorId [{pkg_mirror_id}] does not match [{self.config.mirror_id}]"
                )

            seq = int(manifest["seq"])
            is_full = bool(manifest.get("isFull", False))
            has_bundle = bool(manifest.get("hasBundle", False))

            if seq <= last_seq:
                raise ValueError(
                    f"Duplicate or stale packet seq={seq} (lastAppliedSeq={last_seq})"
                )
            if not is_full and seq != last_seq + 1:
                raise ValueError(
                    f"Out-of-order incremental packet: expected seq={last_seq + 1}, got seq={seq}. "
                    "Supply missing packets or generate a --full baseline packet."
                )

            if has_bundle:
                bundle_name = str(manifest.get("bundleFileName") or "changes.bundle")
                bundle_path = tmp_dir / bundle_name
                if not bundle_path.exists():
                    raise ValueError(f"Bundle file [{bundle_name}] missing in {zip_path}")
                # Verify prerequisites and unpack objects cleanly without modifying refs yet
                self.runner.run(["bundle", "verify", str(bundle_path)], cwd=self.repo_dir)
                self.runner.run(["bundle", "unbundle", str(bundle_path)], cwd=self.repo_dir)

            upstream_refs: Dict[str, str] = dict(manifest.get("refs") or {})
            # Verify all target OIDs in manifest exist in object store
            if upstream_refs:
                check_input = ("\n".join(sorted(set(upstream_refs.values()))) + "\n").encode("ascii")
                proc = self.runner.run(
                    ["cat-file", "--batch-check=%(objectname) %(objecttype)"],
                    cwd=self.repo_dir,
                    input_bytes=check_input,
                )
                for line in proc.stdout.decode("utf-8").splitlines():
                    if line.endswith(" missing"):
                        raise RuntimeError(f"Missing Git object referenced in manifest: {line}")

            # Update refs/upstream/*
            existing_upstream = list_refs(self.runner, self.repo_dir, ["refs/upstream/"])
            desired_upstream = {
                "refs/upstream/" + k[len("refs/") :]: v
                for k, v in upstream_refs.items()
                if k.startswith("refs/heads/") or k.startswith("refs/tags/")
            }
            deletes = [k for k in existing_upstream.keys() if k not in desired_upstream]
            update_refs_batch(self.runner, self.repo_dir, desired_upstream, deletes)

            stats = self._rewrite_and_push(incremental=True)

        now_iso = dt.datetime.now(dt.timezone.utc).astimezone().isoformat(timespec="seconds")
        state["lastAppliedSeq"] = seq
        state["lastSyncTime"] = now_iso
        history: List[dict] = list(state.get("imports") or [])
        record = {
            "seq": seq,
            "file": zip_path.name,
            "isFull": is_full,
            "hasBundle": has_bundle,
            "importedAt": now_iso,
            **stats,
        }
        history.append(record)
        state["imports"] = history[-100:]
        self._save_state(state)
        return record

    def rebuild_and_push(self) -> dict:
        """Replays all commits/tags from refs/upstream/* with current email rules."""
        with FileLock(self.config.work_dir / "importer.lock"):
            ensure_bare_repo(self.runner, self.repo_dir)
            stats = self._rewrite_and_push(incremental=False)
            state = self._load_state()
            state["lastRebuildTime"] = (
                dt.datetime.now(dt.timezone.utc).astimezone().isoformat(timespec="seconds")
            )
            self._save_state(state)
            return stats

    def _rewrite_and_push(self, incremental: bool) -> dict:
        upstream_heads = list_refs(self.runner, self.repo_dir, ["refs/upstream/heads/"])
        upstream_tags = (
            list_refs(self.runner, self.repo_dir, ["refs/upstream/tags/"])
            if self.config.sync_tags
            else {}
        )
        all_upstream = {**upstream_heads, **upstream_tags}

        sha_map: Dict[str, str] = self._load_sha_map() if incremental else {}
        if not incremental:
            # Clear sync-mapped baseline when rebuilding from scratch
            mapped_refs = list_refs(self.runner, self.repo_dir, ["refs/sync-mapped/"])
            update_refs_batch(self.runner, self.repo_dir, {}, mapped_refs.keys())

        rewritten_commits_count = 0
        rewritten_tags_count = 0
        new_map_entries: List[Tuple[str, str]] = []

        if all_upstream:
            # 1. Identify target commits reachable from upstream heads and tags
            rev_args = ["rev-list", "--topo-order", "--reverse"] + sorted(all_upstream.keys())
            if incremental:
                mapped_refs = list_refs(self.runner, self.repo_dir, ["refs/sync-mapped/"])
                if mapped_refs:
                    rev_args.extend(["--not", "--glob=refs/sync-mapped/*"])
            rev_proc = self.runner.run(rev_args, cwd=self.repo_dir)
            candidate_commits = [
                c.strip()
                for c in rev_proc.stdout.decode("ascii").splitlines()
                if c.strip() and c.strip() not in sha_map
            ]

            if candidate_commits:
                rewritten_commits_count, commit_entries = self._rewrite_commits_batch(
                    candidate_commits, sha_map
                )
                new_map_entries.extend(commit_entries)

            # 2. Process tags (annotated tags + lightweight tags)
            if upstream_tags:
                rewritten_tags_count, tag_entries = self._rewrite_tags(upstream_tags, sha_map)
                new_map_entries.extend(tag_entries)

        if incremental:
            self._append_sha_map(new_map_entries)
        else:
            self._write_full_sha_map(sha_map)

        # 3. Update refs/rewritten/* and refs/sync-mapped/*
        desired_rewritten: Dict[str, str] = {}
        for refname, orig_oid in upstream_heads.items():
            branch = refname[len("refs/upstream/heads/") :]
            if not matches_branch_filters(
                branch,
                self.config.branch_include_prefixes,
                self.config.branch_exclude_prefixes,
            ):
                continue
            if orig_oid not in sha_map:
                raise RuntimeError(f"Missing rewritten SHA for branch {branch} ({orig_oid})")
            desired_rewritten[f"refs/rewritten/heads/{branch}"] = sha_map[orig_oid]

        for refname, orig_oid in upstream_tags.items():
            tag_name = refname[len("refs/upstream/tags/") :]
            if orig_oid not in sha_map:
                raise RuntimeError(f"Missing rewritten SHA for tag {tag_name} ({orig_oid})")
            desired_rewritten[f"refs/rewritten/tags/{tag_name}"] = sha_map[orig_oid]

        existing_rewritten = list_refs(self.runner, self.repo_dir, ["refs/rewritten/"])
        rewritten_deletes = [k for k in existing_rewritten if k not in desired_rewritten]
        update_refs_batch(self.runner, self.repo_dir, desired_rewritten, rewritten_deletes)

        # Update refs/sync-mapped/* so next incremental run skips already-processed subgraphs
        desired_mapped = {
            "refs/sync-mapped/" + k[len("refs/upstream/") :]: v
            for k, v in all_upstream.items()
        }
        existing_mapped = list_refs(self.runner, self.repo_dir, ["refs/sync-mapped/"])
        mapped_deletes = [k for k in existing_mapped if k not in desired_mapped]
        update_refs_batch(self.runner, self.repo_dir, desired_mapped, mapped_deletes)

        # 4. Push ONLY refs/rewritten/* to target private Git repository
        pushed_refs, deleted_remote_refs = self._push_to_private_repo(
            desired_rewritten, force_override=not incremental
        )

        return {
            "rewrittenCommits": rewritten_commits_count,
            "rewrittenTags": rewritten_tags_count,
            "targetBranches": sum(1 for k in desired_rewritten if k.startswith("refs/rewritten/heads/")),
            "targetTags": sum(1 for k in desired_rewritten if k.startswith("refs/rewritten/tags/")),
            "pushedRefs": pushed_refs,
            "deletedRemoteRefs": deleted_remote_refs,
        }

    def _rewrite_commits_batch(
        self, commit_oids: List[str], sha_map: Dict[str, str]
    ) -> Tuple[int, List[Tuple[str, str]]]:
        """
        Streams standard commit rewrites through `git fast-import` using existing
        tree OIDs (zero blob/tree re-serialization), falling back to `git hash-object`
        only if a commit has non-standard custom headers.
        """
        raw_objects = read_git_objects_batch(self.runner, self.repo_dir, commit_oids)
        rule = self.config.email_rewrite_rule

        fast_import_chunks: List[bytes] = []
        marked_commits: List[Tuple[int, str]] = []  # (mark_num, orig_oid)
        mark_by_orig: Dict[str, int] = {}
        new_entries: List[Tuple[str, str]] = []
        rewritten_count = 0

        stage_ref = "refs/rewritten/_import_stage"

        def flush_fast_import() -> None:
            nonlocal fast_import_chunks, marked_commits
            if not fast_import_chunks:
                return
            with tempfile.NamedTemporaryFile(prefix="fi-marks-", suffix=".txt", delete=False) as mf:
                marks_path = Path(mf.name)
            try:
                stream = b"".join(fast_import_chunks)
                self.runner.run(
                    ["fast-import", "--quiet", f"--export-marks={marks_path}"],
                    cwd=self.repo_dir,
                    input_bytes=stream,
                )
                mark_to_new_oid: Dict[int, str] = {}
                for line in marks_path.read_text(encoding="ascii").splitlines():
                    line = line.strip()
                    if not line:
                        continue
                    mark_str, oid = line.split(" ", 1)
                    mark_to_new_oid[int(mark_str.lstrip(":"))] = oid

                for mark_num, orig in marked_commits:
                    new_oid = mark_to_new_oid[mark_num]
                    sha_map[orig] = new_oid
                    new_entries.append((orig, new_oid))
            finally:
                marks_path.unlink(missing_ok=True)
                self.runner.run(
                    ["update-ref", "-d", stage_ref], cwd=self.repo_dir, check=False
                )
                fast_import_chunks = []
                marked_commits = []
                mark_by_orig.clear()

        next_mark = 1
        for orig_oid in commit_oids:
            obj_type, raw_bytes = raw_objects[orig_oid]
            if obj_type != "commit":
                raise RuntimeError(f"Expected commit object for {orig_oid}, got {obj_type}")

            parsed = parse_commit_raw(raw_bytes)
            parents: List[str] = parsed["parents"]
            for p in parents:
                if p not in sha_map and p not in mark_by_orig:
                    raise RuntimeError(
                        f"Parent commit {p} of {orig_oid} not yet mapped. Topology invariant broken."
                    )

            new_author, author_changed = rewrite_ident_line(
                parsed["author_line"], "author", rule, rule.rewrite_author
            )
            new_committer, committer_changed = rewrite_ident_line(
                parsed["committer_line"], "committer", rule, rule.rewrite_committer
            )
            new_msg_bytes, msg_changed = rule.rewrite_message_trailers(parsed["message_bytes"])

            parents_changed = any(
                (p in mark_by_orig) or (sha_map[p] != p) for p in parents
            )

            # Skip rewrite if commit is completely identical (no parent/email/sig/trailer change)
            if (
                not parents_changed
                and not author_changed
                and not committer_changed
                and not parsed["had_gpgsig"]
                and not msg_changed
            ):
                sha_map[orig_oid] = orig_oid
                new_entries.append((orig_oid, orig_oid))
                continue

            rewritten_count += 1

            # Check for rare non-standard custom commit headers (other than mergetag which is PGP-signed)
            non_mergetag_extra = [
                h for h in parsed["extra_headers"] if not h.startswith(b"mergetag ") and not h.startswith(b" ")
            ]
            if non_mergetag_extra:
                # Flush pending fast-import batch so parent OIDs are resolved in sha_map
                flush_fast_import()
                new_oid = self._hash_object_commit(
                    parsed, parents, sha_map, new_author, new_committer, new_msg_bytes
                )
                sha_map[orig_oid] = new_oid
                new_entries.append((orig_oid, new_oid))
                continue

            mark_num = next_mark
            next_mark += 1
            mark_by_orig[orig_oid] = mark_num
            marked_commits.append((mark_num, orig_oid))

            parts: List[bytes] = [
                f"reset {stage_ref}\n".encode("utf-8"),
                f"commit {stage_ref}\n".encode("utf-8"),
                f"mark :{mark_num}\n".encode("ascii"),
                f"{new_author}\n".encode("utf-8", errors="surrogateescape"),
                f"{new_committer}\n".encode("utf-8", errors="surrogateescape"),
            ]
            if parsed["encoding"]:
                parts.append(f"encoding {parsed['encoding']}\n".encode("utf-8"))
            parts.append(f"data {len(new_msg_bytes)}\n".encode("ascii"))
            parts.append(new_msg_bytes)
            parts.append(b"\n")

            if parents:
                first_p = parents[0]
                first_ref = f":{mark_by_orig[first_p]}" if first_p in mark_by_orig else sha_map[first_p]
                parts.append(f"from {first_ref}\n".encode("ascii"))
                for extra_p in parents[1:]:
                    extra_ref = f":{mark_by_orig[extra_p]}" if extra_p in mark_by_orig else sha_map[extra_p]
                    parts.append(f"merge {extra_ref}\n".encode("ascii"))

            parts.append(f"M 040000 {parsed['tree']} \n\n".encode("ascii"))
            fast_import_chunks.extend(parts)

        flush_fast_import()
        return rewritten_count, new_entries

    def _hash_object_commit(
        self,
        parsed: dict,
        parents: List[str],
        sha_map: Dict[str, str],
        new_author: str,
        new_committer: str,
        new_msg_bytes: bytes,
    ) -> str:
        header_lines: List[bytes] = [f"tree {parsed['tree']}".encode("ascii")]
        for p in parents:
            header_lines.append(f"parent {sha_map[p]}".encode("ascii"))
        header_lines.append(new_author.encode("utf-8", errors="surrogateescape"))
        header_lines.append(new_committer.encode("utf-8", errors="surrogateescape"))
        if parsed["encoding"]:
            header_lines.append(f"encoding {parsed['encoding']}".encode("utf-8"))
        for h in parsed["extra_headers"]:
            if not h.startswith(b"mergetag "):
                header_lines.append(h)

        raw = b"\n".join(header_lines) + b"\n\n" + new_msg_bytes
        proc = self.runner.run(
            ["hash-object", "-t", "commit", "-w", "--stdin"],
            cwd=self.repo_dir,
            input_bytes=raw,
        )
        return proc.stdout.decode("ascii").strip()

    def _rewrite_tags(
        self, upstream_tags: Dict[str, str], sha_map: Dict[str, str]
    ) -> Tuple[int, List[Tuple[str, str]]]:
        tag_oids = sorted({oid for oid in upstream_tags.values() if oid not in sha_map})
        if not tag_oids:
            return 0, []

        # Fetch all tag objects (following nested tags if any)
        loaded: Dict[str, Tuple[str, bytes]] = {}
        pending = list(tag_oids)
        while pending:
            batch = [o for o in pending if o not in loaded]
            if not batch:
                break
            objs = read_git_objects_batch(self.runner, self.repo_dir, batch)
            loaded.update(objs)
            pending = []
            for oid, (obj_type, body) in objs.items():
                if obj_type == "tag":
                    for line in body.split(b"\n\n", 1)[0].decode("utf-8", errors="surrogateescape").splitlines():
                        if line.startswith("object "):
                            inner = line.split(" ", 1)[1].strip()
                            if inner not in sha_map and inner not in loaded:
                                pending.append(inner)
                            break

        new_entries: List[Tuple[str, str]] = []
        rewritten_count = 0
        visiting: Set[str] = set()

        def resolve_tag(oid: str) -> str:
            nonlocal rewritten_count
            if oid in sha_map:
                return sha_map[oid]
            if oid in visiting:
                raise RuntimeError(f"Cycle detected in tag objects at {oid}")
            visiting.add(oid)
            obj_type, raw_bytes = loaded[oid]
            if obj_type in ("commit", "tree", "blob"):
                if oid not in sha_map:
                    sha_map[oid] = oid
                    new_entries.append((oid, oid))
                visiting.remove(oid)
                return sha_map[oid]

            if obj_type != "tag":
                raise RuntimeError(f"Unexpected tag target type {obj_type} for {oid}")

            # Resolve nested target tag first if target is also a tag
            header_text = raw_bytes.split(b"\n\n", 1)[0].decode("utf-8", errors="surrogateescape")
            inner_oid = ""
            inner_type = ""
            for line in header_text.splitlines():
                if line.startswith("object "):
                    inner_oid = line.split(" ", 1)[1].strip()
                elif line.startswith("type "):
                    inner_type = line.split(" ", 1)[1].strip()
            if inner_type == "tag" and inner_oid not in sha_map:
                resolve_tag(inner_oid)

            new_raw, changed = rewrite_annotated_tag_raw(
                raw_bytes, sha_map, self.config.email_rewrite_rule
            )
            if not changed:
                sha_map[oid] = oid
                new_entries.append((oid, oid))
            else:
                proc = self.runner.run(
                    ["hash-object", "-t", "tag", "-w", "--stdin"],
                    cwd=self.repo_dir,
                    input_bytes=new_raw,
                )
                new_oid = proc.stdout.decode("ascii").strip()
                sha_map[oid] = new_oid
                new_entries.append((oid, new_oid))
                rewritten_count += 1
            visiting.remove(oid)
            return sha_map[oid]

        for oid in tag_oids:
            resolve_tag(oid)

        return rewritten_count, new_entries

    def _push_to_private_repo(
        self, desired_rewritten: Dict[str, str], force_override: bool = False
    ) -> Tuple[int, int]:
        force_prefix = "+" if (self.config.force_push or force_override) else ""
        has_branch_filter = bool(
            self.config.branch_include_prefixes or self.config.branch_exclude_prefixes
        )

        has_heads = any(k.startswith("refs/rewritten/heads/") for k in desired_rewritten)
        has_tags = any(k.startswith("refs/rewritten/tags/") for k in desired_rewritten)
        both_wildcards_present = has_heads and (has_tags or not self.config.sync_tags)

        # Query remote refs when filtering branches or when wildcard --prune cannot cover an empty ref namespace
        remote_heads: Dict[str, str] = {}
        remote_tags: Dict[str, str] = {}
        if has_branch_filter or (self.config.prune_target_refs and not both_wildcards_present):
            ls_proc = self.runner.run(
                ["ls-remote", "--heads", "--tags", self.config.target_repo_url],
                cwd=self.repo_dir,
                auth=self.config.auth,
            )
            for line in ls_proc.stdout.decode("utf-8").splitlines():
                line = line.strip()
                if not line:
                    continue
                oid, refname = line.split("\t", 1)
                if refname.endswith("^{}"):
                    continue
                if refname.startswith("refs/heads/"):
                    remote_heads[refname] = oid
                elif refname.startswith("refs/tags/"):
                    remote_tags[refname] = oid

        refspecs: List[str] = []
        pushed_count = 0
        deleted_count = 0

        if not has_branch_filter:
            if has_heads:
                refspecs.append(f"{force_prefix}refs/rewritten/heads/*:refs/heads/*")
            if self.config.sync_tags and has_tags:
                refspecs.append(f"{force_prefix}refs/rewritten/tags/*:refs/tags/*")

            if self.config.prune_target_refs and not both_wildcards_present:
                for rh in remote_heads:
                    branch = rh[len("refs/heads/") :]
                    if f"refs/rewritten/heads/{branch}" not in desired_rewritten:
                        refspecs.append(f":{rh}")
                        deleted_count += 1
                if self.config.sync_tags:
                    for rt in remote_tags:
                        tag = rt[len("refs/tags/") :]
                        if f"refs/rewritten/tags/{tag}" not in desired_rewritten:
                            refspecs.append(f":{rt}")
                            deleted_count += 1

            if refspecs:
                push_args = ["push"]
                if self.config.prune_target_refs and both_wildcards_present:
                    push_args.append("--prune")
                push_args.append(self.config.target_repo_url)
                push_args.extend(refspecs)
                self.runner.run(push_args, cwd=self.repo_dir, auth=self.config.auth)
                pushed_count = len(desired_rewritten)
        else:
            for k in sorted(desired_rewritten.keys()):
                if k.startswith("refs/rewritten/heads/"):
                    branch = k[len("refs/rewritten/heads/") :]
                    refspecs.append(f"{force_prefix}{k}:refs/heads/{branch}")
                    pushed_count += 1
                elif k.startswith("refs/rewritten/tags/") and self.config.sync_tags:
                    tag = k[len("refs/rewritten/tags/") :]
                    refspecs.append(f"{force_prefix}{k}:refs/tags/{tag}")
                    pushed_count += 1

            if self.config.prune_target_refs:
                for rh in sorted(remote_heads.keys()):
                    branch = rh[len("refs/heads/") :]
                    if matches_branch_filters(
                        branch,
                        self.config.branch_include_prefixes,
                        self.config.branch_exclude_prefixes,
                    ) and f"refs/rewritten/heads/{branch}" not in desired_rewritten:
                        refspecs.append(f":{rh}")
                        deleted_count += 1
                if self.config.sync_tags:
                    for rt in sorted(remote_tags.keys()):
                        tag = rt[len("refs/tags/") :]
                        if f"refs/rewritten/tags/{tag}" not in desired_rewritten:
                            refspecs.append(f":{rt}")
                            deleted_count += 1

            if refspecs:
                push_args = ["push", self.config.target_repo_url] + refspecs
                self.runner.run(push_args, cwd=self.repo_dir, auth=self.config.auth)

        return pushed_count, deleted_count

    def scan_inbox_once(self) -> List[dict]:
        inbox = self.config.inbox_dir
        if not inbox.exists():
            return []
        with FileLock(self.config.work_dir / "importer.lock"):
            processed_dir = self.config.work_dir / "processed"
            failed_dir = self.config.work_dir / "failed"
            processed_dir.mkdir(parents=True, exist_ok=True)
            failed_dir.mkdir(parents=True, exist_ok=True)

            candidates = []
            for p in sorted(inbox.iterdir()):
                if p.is_file() and p.name.endswith(".zip") and not p.name.endswith(".tmp"):
                    candidates.append(p)

            def sort_key(p: Path) -> Tuple[int, str]:
                # Extract sequence number from sync-000001-inc.zip (rightmost numeric segment)
                parts = p.stem.split("-")
                for part in reversed(parts):
                    if part.isdigit():
                        return (int(part), p.name)
                return (sys.maxsize, p.name)

            results: List[dict] = []
            for zip_path in sorted(candidates, key=sort_key):
                try:
                    rec = self._import_zip_locked(zip_path)
                    shutil.move(str(zip_path), str(processed_dir / zip_path.name))
                    results.append(rec)
                except Exception as exc:
                    shutil.move(str(zip_path), str(failed_dir / zip_path.name))
                    raise RuntimeError(f"Failed importing {zip_path.name}: {exc}") from exc
            return results


def main() -> int:
    parser = argparse.ArgumentParser(description="Intranet Git bundle importer & email rewriter")
    parser.add_argument("--config", required=True, help="Path to importer-config.json")
    sub = parser.add_subparsers(dest="command", required=True)

    p_import = sub.add_parser("import-zip", help="Import a single sync-*.zip packet")
    p_import.add_argument("zip_path", help="Path to sync-*.zip")

    sub.add_parser("scan-inbox", help="Scan inbox directory once and import pending packets")
    p_watch = sub.add_parser("watch-inbox", help="Continuously watch inbox directory")
    p_watch.add_argument("--interval", type=int, default=None, help="Override poll interval seconds")

    sub.add_parser("rebuild", help="Rebuild all rewritten commits from refs/upstream/*")
    sub.add_parser("status", help="Show importer state")

    args = parser.parse_args()
    cfg = ImporterConfig.from_file(Path(args.config))
    importer = GitBundleImporter(cfg)

    if args.command == "status":
        print(json.dumps(importer._load_state(), indent=2, ensure_ascii=False))
        return 0

    if args.command == "import-zip":
        rec = importer.import_zip(Path(args.zip_path))
        print(json.dumps(rec, indent=2, ensure_ascii=False))
        return 0

    if args.command == "scan-inbox":
        recs = importer.scan_inbox_once()
        print(json.dumps(recs, indent=2, ensure_ascii=False))
        return 0

    if args.command == "rebuild":
        rec = importer.rebuild_and_push()
        print(json.dumps(rec, indent=2, ensure_ascii=False))
        return 0

    if args.command == "watch-inbox":
        interval = args.interval or cfg.interval_seconds
        stop_requested = False

        def handle_signal(signum, frame):
            nonlocal stop_requested
            stop_requested = True

        signal.signal(signal.SIGINT, handle_signal)
        signal.signal(signal.SIGTERM, handle_signal)

        print(f"Watching inbox [{cfg.inbox_dir}] every {interval}s -> {cfg.target_repo_url}", flush=True)
        while not stop_requested:
            try:
                recs = importer.scan_inbox_once()
                for r in recs:
                    print(f"[{dt.datetime.now().isoformat(timespec='seconds')}] Imported: {json.dumps(r)}", flush=True)
            except Exception as exc:
                print(f"[{dt.datetime.now().isoformat(timespec='seconds')}] Import error: {exc}", file=sys.stderr, flush=True)
            for _ in range(max(1, interval)):
                if stop_requested:
                    break
                time.sleep(1)
        return 0

    return 1


if __name__ == "__main__":
    sys.exit(main())
