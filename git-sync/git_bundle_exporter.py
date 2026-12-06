#!/usr/bin/env python3
"""
Outer-network Git Bundle Exporter (Plan B).

Continuously fetches branches and tags (excluding platform hidden refs like
refs/pull/* or refs/merge-requests/*) from the source Git repository,
generates incremental `git bundle` + `manifest.json` `.zip` packets tracked via
`refs/sync-acked/*`, and writes them atomically to a ferry output directory
and/or uploads them to the intranet quick-deploy HTTP API.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from urllib.parse import quote, urlsplit, urlunsplit
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional

from git_sync_common import (
    GitAuthConfig,
    GitRunner,
    ensure_bare_repo,
    list_refs,
    matches_branch_filters,
    pack_zip_atomically,
    sha256_file,
    update_refs_batch,
)


@dataclass
class ExporterConfig:
    mirror_id: str
    source_url: str
    work_dir: Path
    output_dir: Path
    auth: GitAuthConfig = field(default_factory=GitAuthConfig)
    git_bin: str = "git"
    git_timeout_seconds: int = 600
    interval_seconds: int = 60
    sync_tags: bool = True
    branch_include_prefixes: List[str] = field(default_factory=list)
    branch_exclude_prefixes: List[str] = field(default_factory=list)
    upload_url: str = ""  # Optional HTTP/HTTPS URL ending in /api/git-mirrors/{mirrorId}/import.
    api_token: str = ""
    upload_timeout_seconds: int = 300
    api_client_jar: str = ""

    @classmethod
    def from_file(cls, config_path: Path) -> "ExporterConfig":
        raw = json.loads(config_path.read_text(encoding="utf-8"))
        mirror_id = str(raw["mirrorId"]).strip()
        work_dir = Path(raw.get("workDir") or f"./exporter-work/{mirror_id}").expanduser()
        output_dir = Path(raw.get("outputDir") or f"./exporter-out/{mirror_id}").expanduser()
        return cls(
            mirror_id=mirror_id,
            source_url=str(raw["sourceUrl"]).strip(),
            work_dir=work_dir,
            output_dir=output_dir,
            auth=GitAuthConfig.from_dict(raw.get("sourceAuth")),
            git_bin=str(raw.get("gitBin") or "git"),
            git_timeout_seconds=int(raw.get("gitTimeoutSeconds") or 600),
            interval_seconds=int(raw.get("intervalSeconds") or 60),
            sync_tags=bool(raw.get("syncTags", True)),
            branch_include_prefixes=list(raw.get("branchIncludePrefixes") or []),
            branch_exclude_prefixes=list(raw.get("branchExcludePrefixes") or []),
            upload_url=str(raw.get("uploadUrl") or "").strip(),
            api_token=str(raw.get("apiToken") or "").strip(),
            upload_timeout_seconds=int(raw.get("uploadTimeoutSeconds") or 300),
            api_client_jar=str(raw.get("apiClientJar") or os.environ.get("QUICK_DEPLOY_API_CLIENT") or ""),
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
                raise RuntimeError(f"Another exporter process holds lock: {self.lock_path}")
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


class GitBundleExporter:
    def __init__(self, config: ExporterConfig):
        self.config = config
        self.runner = GitRunner(
            git_bin=config.git_bin, timeout_seconds=config.git_timeout_seconds
        )
        self.repo_dir = config.work_dir / "repo.git"
        self.state_file = config.work_dir / "exporter-state.json"

    def _load_state(self) -> dict:
        if self.state_file.exists():
            return json.loads(self.state_file.read_text(encoding="utf-8"))
        return {"mirrorId": self.config.mirror_id, "lastSeq": 0, "exports": []}

    def _save_state(self, state: dict) -> None:
        self.config.work_dir.mkdir(parents=True, exist_ok=True)
        tmp = self.state_file.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(state, indent=2, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.state_file)

    def _configure_origin(self) -> None:
        ensure_bare_repo(self.runner, self.repo_dir)
        remotes = self.runner.run(["remote"], cwd=self.repo_dir).stdout.decode("utf-8").splitlines()
        if "origin" not in remotes:
            self.runner.run(
                ["remote", "add", "origin", self.config.source_url], cwd=self.repo_dir
            )
        else:
            self.runner.run(
                ["remote", "set-url", "origin", self.config.source_url], cwd=self.repo_dir
            )

        self.runner.run(
            ["config", "--replace-all", "remote.origin.fetch", "+refs/heads/*:refs/heads/*"],
            cwd=self.repo_dir,
        )
        if self.config.sync_tags:
            self.runner.run(
                ["config", "--add", "remote.origin.fetch", "+refs/tags/*:refs/tags/*"],
                cwd=self.repo_dir,
            )

    def _collect_filtered_refs(self) -> Dict[str, str]:
        prefixes = ["refs/heads/"]
        if self.config.sync_tags:
            prefixes.append("refs/tags/")
        raw_refs = list_refs(self.runner, self.repo_dir, prefixes)
        filtered: Dict[str, str] = {}
        for refname, oid in raw_refs.items():
            if refname.startswith("refs/heads/"):
                branch = refname[len("refs/heads/") :]
                if not matches_branch_filters(
                    branch,
                    self.config.branch_include_prefixes,
                    self.config.branch_exclude_prefixes,
                ):
                    continue
            filtered[refname] = oid
        return filtered

    def export_once(self, force_full: bool = False) -> Optional[Path]:
        with FileLock(self.config.work_dir / "exporter.lock"):
            self._configure_origin()
            fetch_args = ["fetch", "origin", "--prune"]
            if self.config.sync_tags:
                fetch_args.append("--prune-tags")
            else:
                fetch_args.append("--no-tags")
            self.runner.run(fetch_args, cwd=self.repo_dir, auth=self.config.auth)

            current_refs = self._collect_filtered_refs()
            acked_raw = list_refs(self.runner, self.repo_dir, ["refs/sync-acked/"])
            acked_refs = {
                "refs/" + k[len("refs/sync-acked/") :]: v for k, v in acked_raw.items()
            }

            if not current_refs and not acked_refs:
                return None

            if not force_full and current_refs == acked_refs:
                return None

            state = self._load_state()
            last_seq = int(state.get("lastSeq") or 0)
            next_seq = last_seq + 1
            is_full = force_full or (last_seq == 0 and not acked_refs)

            ref_args = sorted(current_refs.keys())
            new_objects = False
            if ref_args:
                rev_args = ["rev-list", "--objects"] + ref_args
                if not is_full and acked_refs:
                    rev_args.extend(["--not", "--glob=refs/sync-acked/*"])
                proc = self.runner.run(rev_args, cwd=self.repo_dir)
                new_objects = bool(proc.stdout.strip())

            new_commit_count = 0
            if ref_args:
                count_args = ["rev-list", "--count"] + ref_args
                if not is_full and acked_refs:
                    count_args.extend(["--not", "--glob=refs/sync-acked/*"])
                c_proc = self.runner.run(count_args, cwd=self.repo_dir)
                new_commit_count = int(c_proc.stdout.decode("utf-8").strip() or "0")

            with tempfile.TemporaryDirectory(prefix="git-export-") as tmp_dir_str:
                tmp_dir = Path(tmp_dir_str)
                files_to_zip: Dict[str, Path] = {}
                bundle_sha256 = ""

                if new_objects:
                    bundle_path = tmp_dir / "changes.bundle"
                    bundle_args = ["bundle", "create", str(bundle_path)] + ref_args
                    if not is_full and acked_refs:
                        bundle_args.extend(["--not", "--glob=refs/sync-acked/*"])
                    self.runner.run(bundle_args, cwd=self.repo_dir)
                    bundle_sha256 = sha256_file(bundle_path)
                    files_to_zip["changes.bundle"] = bundle_path

                now_iso = dt.datetime.now(dt.timezone.utc).astimezone().isoformat(timespec="seconds")
                manifest = {
                    "protocolVersion": 1,
                    "mirrorId": self.config.mirror_id,
                    "seq": next_seq,
                    "isFull": is_full,
                    "hasBundle": new_objects,
                    "bundleFileName": "changes.bundle" if new_objects else None,
                    "bundleSha256": bundle_sha256 or None,
                    "sourceUrl": self.config.source_url,
                    "createdAt": now_iso,
                    "commitCount": new_commit_count,
                    "refs": dict(sorted(current_refs.items())),
                }
                manifest_path = tmp_dir / "manifest.json"
                manifest_path.write_text(
                    json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8"
                )
                files_to_zip["manifest.json"] = manifest_path

                mode_tag = "full" if is_full else "inc"
                zip_name = f"sync-{next_seq:06d}-{mode_tag}.zip"
                dest_zip = self.config.output_dir / zip_name
                pack_zip_atomically(files_to_zip, dest_zip)

            # Upload through the encrypted console API if configured.
            if self.config.upload_url:
                self._upload_zip(dest_zip)

            # Advance symmetric refs/sync-acked/* baseline after packet is durably created/uploaded
            updates = {
                "refs/sync-acked/" + k[len("refs/") :]: v for k, v in current_refs.items()
            }
            deletes = [
                k for k in acked_raw.keys() if ("refs/" + k[len("refs/sync-acked/") :]) not in current_refs
            ]
            update_refs_batch(self.runner, self.repo_dir, updates, deletes)

            state["lastSeq"] = next_seq
            state["lastExportTime"] = now_iso
            history: List[dict] = list(state.get("exports") or [])
            history.append(
                {
                    "seq": next_seq,
                    "file": dest_zip.name,
                    "isFull": is_full,
                    "hasBundle": new_objects,
                    "commitCount": new_commit_count,
                    "refCount": len(current_refs),
                    "createdAt": now_iso,
                }
            )
            state["exports"] = history[-100:]
            self._save_state(state)

            return dest_zip

    def _upload_zip(self, zip_path: Path) -> None:
        url = urlsplit(self.config.upload_url.replace("{mirrorId}", quote(self.config.mirror_id, safe="")))
        api_start = url.path.rfind("/api/git-mirrors/")
        if url.scheme not in ("http", "https") or not url.hostname or url.username or url.password or url.fragment or api_start < 0:
            raise RuntimeError("uploadUrl must be an HTTP or HTTPS Quick-Deploy Git import URL")
        if not self.config.api_client_jar or not Path(self.config.api_client_jar).expanduser().is_file():
            raise RuntimeError("Set apiClientJar or QUICK_DEPLOY_API_CLIENT to quick-deploy-api-client.jar")
        command = {
            "baseUrl": urlunsplit((url.scheme, url.netloc, url.path[:api_start], "", "")),
            "method": "POST",
            "target": urlunsplit(("", "", url.path[api_start:], url.query, "")),
            "apiToken": self.config.api_token,
            "uploadFile": str(zip_path.resolve()),
            "timeoutSeconds": self.config.upload_timeout_seconds,
        }
        client = subprocess.run(
            ["java", "-jar", str(Path(self.config.api_client_jar).expanduser())],
            input=json.dumps(command), encoding="utf-8", capture_output=True,
            timeout=self.config.upload_timeout_seconds + 20,
        )
        if client.returncode:
            raise RuntimeError(f"Encrypted Git packet upload failed: {client.stderr.strip()}")
        http = json.loads(client.stdout)
        response = json.loads(http["body"])
        if not 200 <= http["status"] < 300 or response.get("code") != 200:
            raise RuntimeError(f"Encrypted Git packet upload failed ({http['status']}): {response.get('message', '')}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Outer-network incremental Git bundle exporter")
    parser.add_argument("--config", required=True, help="Path to exporter-config.json")
    sub = parser.add_subparsers(dest="command", required=True)

    p_export = sub.add_parser("export", help="Run one export cycle")
    p_export.add_argument("--full", action="store_true", help="Force full baseline bundle")

    p_watch = sub.add_parser("watch", help="Continuously poll source repo and export packets")
    p_watch.add_argument("--interval", type=int, default=None, help="Override poll interval seconds")

    sub.add_parser("status", help="Show exporter state")

    args = parser.parse_args()
    cfg = ExporterConfig.from_file(Path(args.config))
    exporter = GitBundleExporter(cfg)

    if args.command == "status":
        print(json.dumps(exporter._load_state(), indent=2, ensure_ascii=False))
        return 0

    if args.command == "export":
        out = exporter.export_once(force_full=args.full)
        if out:
            print(f"Exported: {out}")
        else:
            print("No changes detected since last export.")
        return 0

    if args.command == "watch":
        interval = args.interval or cfg.interval_seconds
        stop_requested = False

        def handle_signal(signum, frame):
            nonlocal stop_requested
            stop_requested = True

        signal.signal(signal.SIGINT, handle_signal)
        signal.signal(signal.SIGTERM, handle_signal)

        print(f"Watching [{cfg.source_url}] every {interval}s -> {cfg.output_dir}", flush=True)
        while not stop_requested:
            try:
                out = exporter.export_once(force_full=False)
                if out:
                    print(f"[{dt.datetime.now().isoformat(timespec='seconds')}] Exported: {out}", flush=True)
            except Exception as exc:
                print(f"[{dt.datetime.now().isoformat(timespec='seconds')}] Export error: {exc}", file=sys.stderr, flush=True)
            for _ in range(max(1, interval)):
                if stop_requested:
                    break
                time.sleep(1)
        return 0

    return 1


if __name__ == "__main__":
    sys.exit(main())
