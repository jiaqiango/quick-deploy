#!/usr/bin/env python3
"""
Shared Git CLI utilities, authentication helpers, manifest/zip helpers,
and email rewriting rules for Plan B (air-gapped incremental git bundle sync).
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shlex
import stat
import subprocess
import tempfile
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Dict, Iterable, List, Optional, Tuple

IDENT_LINE_RE = re.compile(
    r"^(author|committer|tagger) (.*) <([^<>]*)> (-?\d+ [+-]\d{4})$"
)
TRAILER_LINE_RE = re.compile(
    r"^((?:Signed-off-by|Co-authored-by|Acked-by|Reviewed-by|Tested-by):\s*)(.*?)\s*<([^<>]+)>\s*$",
    re.IGNORECASE,
)
PGP_TAG_SIG_RE = re.compile(
    r"\r?\n-----BEGIN PGP SIGNATURE-----.*?-----END PGP SIGNATURE-----\r?\n?",
    re.DOTALL,
)
NULL_OID = "0" * 40


@dataclass
class GitAuthConfig:
    auth_type: str = "NONE"  # NONE | SSH_KEY | HTTPS_TOKEN
    ssh_private_key_path: str = ""
    ssh_private_key_passphrase: str = ""
    https_username: str = "git"
    https_token: str = ""

    @classmethod
    def from_dict(cls, data: Optional[dict]) -> "GitAuthConfig":
        if not data:
            return cls()
        return cls(
            auth_type=str(data.get("authType") or data.get("auth_type") or "NONE").upper(),
            ssh_private_key_path=str(
                data.get("sshPrivateKeyPath") or data.get("ssh_private_key_path") or ""
            ),
            ssh_private_key_passphrase=str(
                data.get("sshPrivateKeyPassphrase")
                or data.get("ssh_private_key_passphrase")
                or ""
            ),
            https_username=str(
                data.get("httpsUsername") or data.get("https_username") or "git"
            ),
            https_token=str(data.get("httpsToken") or data.get("https_token") or ""),
        )


@dataclass
class EmailIdentity:
    email: str
    name: str = ""


@dataclass
class EmailRewriteRule:
    exact_email_map: Dict[str, EmailIdentity] = field(default_factory=dict)
    domain_map: Dict[str, str] = field(default_factory=dict)
    fallback_mode: str = "REPLACE_DOMAIN"  # REPLACE_DOMAIN | FIXED | KEEP
    fallback_domain: str = ""
    fallback_email: str = ""
    fallback_name: str = ""
    rewrite_author: bool = True
    rewrite_committer: bool = True
    rewrite_tagger: bool = True
    rewrite_trailers: bool = False

    @classmethod
    def from_dict(cls, data: Optional[dict]) -> "EmailRewriteRule":
        if not data:
            return cls(fallback_mode="KEEP")

        raw_exact = data.get("exactEmailMap") or data.get("exact_email_map") or {}
        exact_map: Dict[str, EmailIdentity] = {}
        for k, v in raw_exact.items():
            key = str(k).strip().lower()
            if not key:
                continue
            if isinstance(v, str):
                exact_map[key] = EmailIdentity(email=v.strip())
            elif isinstance(v, dict):
                exact_map[key] = EmailIdentity(
                    email=str(v.get("email") or "").strip(),
                    name=str(v.get("name") or "").strip(),
                )

        raw_domain = data.get("domainMap") or data.get("domain_map") or {}
        domain_map: Dict[str, str] = {}
        for k, v in raw_domain.items():
            old_dom = str(k).strip().lstrip("@").lower()
            new_dom = str(v).strip().lstrip("@")
            if old_dom and new_dom:
                domain_map[old_dom] = new_dom

        return cls(
            exact_email_map=exact_map,
            domain_map=domain_map,
            fallback_mode=str(
                data.get("fallbackMode") or data.get("fallback_mode") or "KEEP"
            ).upper(),
            fallback_domain=str(
                data.get("fallbackDomain") or data.get("fallback_domain") or ""
            )
            .strip()
            .lstrip("@"),
            fallback_email=str(
                data.get("fallbackEmail") or data.get("fallback_email") or ""
            ).strip(),
            fallback_name=str(
                data.get("fallbackName") or data.get("fallback_name") or ""
            ).strip(),
            rewrite_author=bool(data.get("rewriteAuthor", data.get("rewrite_author", True))),
            rewrite_committer=bool(
                data.get("rewriteCommitter", data.get("rewrite_committer", True))
            ),
            rewrite_tagger=bool(data.get("rewriteTagger", data.get("rewrite_tagger", True))),
            rewrite_trailers=bool(
                data.get("rewriteTrailers", data.get("rewrite_trailers", False))
            ),
        )

    def resolve_identity(self, orig_name: str, orig_email: str) -> Tuple[str, str]:
        normalized = orig_email.strip().lower()

        # 1. Exact email mapping
        if normalized in self.exact_email_map:
            mapped = self.exact_email_map[normalized]
            new_email = mapped.email or orig_email
            new_name = mapped.name or orig_name
            return new_name, new_email

        # 2. Domain mapping
        if "@" in orig_email:
            local_part, domain = orig_email.rsplit("@", 1)
            dom_lower = domain.strip().lower()
            if dom_lower in self.domain_map:
                return orig_name, f"{local_part}@{self.domain_map[dom_lower]}"

        # 3. Fallback policy
        if self.fallback_mode == "REPLACE_DOMAIN":
            if "@" in orig_email and self.fallback_domain:
                local_part = orig_email.rsplit("@", 1)[0]
                return orig_name, f"{local_part}@{self.fallback_domain}"
            if self.fallback_email:
                return self.fallback_name or orig_name, self.fallback_email
        elif self.fallback_mode == "FIXED":
            if self.fallback_email:
                return self.fallback_name or orig_name, self.fallback_email

        return orig_name, orig_email

    def rewrite_message_trailers(self, message_bytes: bytes) -> Tuple[bytes, bool]:
        if not self.rewrite_trailers or not message_bytes:
            return message_bytes, False

        text = message_bytes.decode("utf-8", errors="surrogateescape")
        lines = text.splitlines(keepends=True)
        changed = False
        out_lines: List[str] = []
        for line in lines:
            ending = ""
            body = line
            if line.endswith("\r\n"):
                ending = "\r\n"
                body = line[:-2]
            elif line.endswith("\n"):
                ending = "\n"
                body = line[:-1]
            m = TRAILER_LINE_RE.match(body)
            if m:
                prefix, name, email = m.group(1), m.group(2), m.group(3)
                new_name, new_email = self.resolve_identity(name, email)
                if new_name != name or new_email != email:
                    name_part = f"{new_name} " if new_name else ""
                    out_lines.append(f"{prefix}{name_part}<{new_email}>{ending}")
                    changed = True
                    continue
            out_lines.append(line)

        if not changed:
            return message_bytes, False
        return "".join(out_lines).encode("utf-8", errors="surrogateescape"), True


class GitRunner:
    """Executes git CLI commands with safe credential injection via env/temp scripts."""

    def __init__(self, git_bin: str = "git", timeout_seconds: int = 600):
        self.git_bin = git_bin
        self.timeout_seconds = timeout_seconds

    def run(
        self,
        args: List[str],
        cwd: Optional[Path] = None,
        auth: Optional[GitAuthConfig] = None,
        input_bytes: Optional[bytes] = None,
        check: bool = True,
    ) -> subprocess.CompletedProcess:
        env = os.environ.copy()
        env["GIT_TERMINAL_PROMPT"] = "0"

        temp_files: List[Path] = []
        try:
            if auth and auth.auth_type == "SSH_KEY":
                if not auth.ssh_private_key_path:
                    raise ValueError("sshPrivateKeyPath is required for SSH_KEY auth")
                key_path = auth.ssh_private_key_path.replace("\\", "/")
                env["GIT_SSH_COMMAND"] = (
                    f"ssh -i {shlex.quote(key_path)} "
                    "-o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"
                )
                if auth.ssh_private_key_passphrase:
                    askpass = self._create_askpass_script(
                        "", auth.ssh_private_key_passphrase, temp_files
                    )
                    env["SSH_ASKPASS"] = str(askpass)
                    env["SSH_ASKPASS_REQUIRE"] = "force"
                    env.setdefault("DISPLAY", "none")
            elif auth and auth.auth_type == "HTTPS_TOKEN":
                if not auth.https_token:
                    raise ValueError("httpsToken is required for HTTPS_TOKEN auth")
                askpass = self._create_askpass_script(
                    auth.https_username or "git", auth.https_token, temp_files
                )
                env["GIT_ASKPASS"] = str(askpass)
                env["GCM_INTERACTIVE"] = "never"

            cmd = [self.git_bin] + args
            proc = subprocess.run(
                cmd,
                cwd=str(cwd) if cwd else None,
                env=env,
                input=input_bytes,
                capture_output=True,
                timeout=self.timeout_seconds,
            )
            if check and proc.returncode != 0:
                stderr = proc.stderr.decode("utf-8", errors="replace").strip()
                stdout = proc.stdout.decode("utf-8", errors="replace").strip()
                raise RuntimeError(
                    f"git {' '.join(args)} failed (code={proc.returncode}): {stderr or stdout}"
                )
            return proc
        finally:
            for p in temp_files:
                try:
                    p.unlink(missing_ok=True)
                except OSError:
                    pass

    @staticmethod
    def _create_askpass_script(
        username: str, secret: str, temp_files: List[Path]
    ) -> Path:
        is_win = os.name == "nt"
        suffix = ".cmd" if is_win else ".sh"
        fd, path_str = tempfile.mkstemp(prefix="git-askpass-", suffix=suffix)
        os.close(fd)
        p = Path(path_str)
        temp_files.append(p)
        if is_win:
            safe_user = username.replace('"', "")
            safe_sec = secret.replace('"', "")
            content = (
                "@echo off\r\n"
                'echo %~1 | findstr /I "username" >nul\r\n'
                "if %errorlevel%==0 (\r\n"
                f"  echo {safe_user}\r\n"
                ") else (\r\n"
                f"  echo {safe_sec}\r\n"
                ")\r\n"
            )
            p.write_text(content, encoding="utf-8")
        else:
            # Avoid embedding secrets directly via echo expansion issues by single-quoting
            q_user = "'" + username.replace("'", "'\"'\"'") + "'"
            q_sec = "'" + secret.replace("'", "'\"'\"'") + "'"
            content = (
                "#!/bin/sh\n"
                'case "$1" in\n'
                f"  *[Uu]sername*) printf '%s\\n' {q_user} ;;\n"
                f"  *) printf '%s\\n' {q_sec} ;;\n"
                "esac\n"
            )
            p.write_text(content, encoding="utf-8")
            p.chmod(stat.S_IRWXU)
        return p


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def ensure_bare_repo(runner: GitRunner, repo_dir: Path) -> None:
    if not (repo_dir / "HEAD").exists() and not (repo_dir / "objects").exists():
        repo_dir.mkdir(parents=True, exist_ok=True)
        runner.run(["init", "--bare", str(repo_dir)])


def list_refs(runner: GitRunner, repo_dir: Path, prefixes: Iterable[str]) -> Dict[str, str]:
    prefix_list = list(prefixes)
    proc = runner.run(
        ["for-each-ref", "--format=%(refname) %(objectname)"] + prefix_list,
        cwd=repo_dir,
    )
    refs: Dict[str, str] = {}
    for line in proc.stdout.decode("utf-8", errors="strict").splitlines():
        line = line.strip()
        if not line:
            continue
        refname, oid = line.split(" ", 1)
        refs[refname] = oid
    return refs


def update_refs_batch(
    runner: GitRunner,
    repo_dir: Path,
    updates: Dict[str, str],
    deletes: Iterable[str],
) -> None:
    lines: List[str] = []
    for refname, oid in updates.items():
        lines.append(f"update {refname} {oid}")
    for refname in deletes:
        lines.append(f"delete {refname}")
    if not lines:
        return
    payload = ("\n".join(lines) + "\n").encode("utf-8")
    runner.run(["update-ref", "--stdin"], cwd=repo_dir, input_bytes=payload)


def read_git_objects_batch(
    runner: GitRunner, repo_dir: Path, oids: List[str]
) -> Dict[str, Tuple[str, bytes]]:
    """Reads multiple raw Git objects in a single `git cat-file --batch` call."""
    if not oids:
        return {}
    stdin_data = ("\n".join(oids) + "\n").encode("ascii")
    proc = runner.run(["cat-file", "--batch"], cwd=repo_dir, input_bytes=stdin_data)
    raw = proc.stdout
    pos = 0
    total = len(raw)
    result: Dict[str, Tuple[str, bytes]] = {}
    for expected_oid in oids:
        nl = raw.find(b"\n", pos)
        if nl == -1:
            raise RuntimeError(f"Unexpected EOF in git cat-file --batch for {expected_oid}")
        header = raw[pos:nl].decode("ascii")
        pos = nl + 1
        parts = header.split(" ")
        if len(parts) == 2 and parts[1] == "missing":
            raise RuntimeError(f"Missing Git object: {parts[0]}")
        if len(parts) != 3:
            raise RuntimeError(f"Unexpected cat-file header: {header}")
        oid, obj_type, size_str = parts
        size = int(size_str)
        body = raw[pos : pos + size]
        pos += size
        if pos < total and raw[pos : pos + 1] == b"\n":
            pos += 1
        result[oid] = (obj_type, body)
    return result


def parse_commit_raw(raw_commit: bytes) -> dict:
    """
    Parses raw commit bytes into headers + verbatim message bytes.
    Strips gpgsig/gpgsig-sha256 headers and extracts standard commit metadata.
    """
    sep = raw_commit.find(b"\n\n")
    if sep == -1:
        header_bytes = raw_commit
        message_bytes = b""
    else:
        header_bytes = raw_commit[:sep]
        message_bytes = raw_commit[sep + 2 :]

    header_lines = header_bytes.split(b"\n")
    tree_oid = ""
    parents: List[str] = []
    author_line = ""
    committer_line = ""
    encoding = ""
    had_gpgsig = False
    extra_headers: List[bytes] = []

    i = 0
    while i < len(header_lines):
        line = header_lines[i]
        # Collect multi-line continuation lines (starting with space)
        full_block = [line]
        j = i + 1
        while j < len(header_lines) and header_lines[j].startswith(b" "):
            full_block.append(header_lines[j])
            j += 1
        i = j

        line_str = line.decode("utf-8", errors="surrogateescape")
        key, _, val = line_str.partition(" ")
        if key == "tree":
            tree_oid = val.strip()
        elif key == "parent":
            parents.append(val.strip())
        elif key == "author":
            author_line = line_str
        elif key == "committer":
            committer_line = line_str
        elif key == "encoding":
            encoding = val.strip()
        elif key in ("gpgsig", "gpgsig-sha256"):
            had_gpgsig = True
        else:
            extra_headers.extend(full_block)

    return {
        "tree": tree_oid,
        "parents": parents,
        "author_line": author_line,
        "committer_line": committer_line,
        "encoding": encoding,
        "had_gpgsig": had_gpgsig,
        "extra_headers": extra_headers,
        "message_bytes": message_bytes,
    }


def rewrite_ident_line(
    ident_line: str, expected_role: str, rule: EmailRewriteRule, enabled: bool
) -> Tuple[str, bool]:
    if not enabled or not ident_line:
        return ident_line, False
    m = IDENT_LINE_RE.match(ident_line)
    if not m:
        return ident_line, False
    role, orig_name, orig_email, timestamp_tz = m.groups()
    if role != expected_role:
        return ident_line, False
    new_name, new_email = rule.resolve_identity(orig_name, orig_email)
    if new_name == orig_name and new_email == orig_email:
        return ident_line, False
    return f"{role} {new_name} <{new_email}> {timestamp_tz}", True


def rewrite_annotated_tag_raw(
    raw_tag: bytes,
    sha_map: Dict[str, str],
    rule: EmailRewriteRule,
) -> Tuple[bytes, bool]:
    """
    Rewrites an annotated tag object's target object OID and tagger email.
    Returns (new_raw_tag_bytes, changed).
    """
    sep = raw_tag.find(b"\n\n")
    if sep == -1:
        header_bytes = raw_tag
        body_bytes = b""
    else:
        header_bytes = raw_tag[:sep]
        body_bytes = raw_tag[sep + 2 :]

    header_lines = header_bytes.decode("utf-8", errors="surrogateescape").split("\n")
    target_oid = ""
    target_type = ""
    new_headers: List[str] = []
    changed = False

    for line in header_lines:
        key, _, val = line.partition(" ")
        if key == "object":
            target_oid = val.strip()
            new_headers.append(line)  # patched after knowing target_type
        elif key == "type":
            target_type = val.strip()
            new_headers.append(line)
        elif key == "tagger":
            new_tagger, tagger_changed = rewrite_ident_line(
                line, "tagger", rule, rule.rewrite_tagger
            )
            new_headers.append(new_tagger)
            if tagger_changed:
                changed = True
        else:
            new_headers.append(line)

    if target_type in ("commit", "tag") and target_oid in sha_map:
        mapped_target = sha_map[target_oid]
        if mapped_target != target_oid:
            for idx, h in enumerate(new_headers):
                if h.startswith("object "):
                    new_headers[idx] = f"object {mapped_target}"
                    changed = True
                    break

    if not changed:
        return raw_tag, False

    body_text = body_bytes.decode("utf-8", errors="surrogateescape")
    stripped_body = PGP_TAG_SIG_RE.sub("\n", body_text)
    if stripped_body != body_text and not stripped_body.endswith("\n") and body_text.endswith("\n"):
        stripped_body += "\n"
    new_raw = (
        "\n".join(new_headers) + "\n\n" + stripped_body
    ).encode("utf-8", errors="surrogateescape")
    return new_raw, True


def pack_zip_atomically(files: Dict[str, Path], dest_zip: Path) -> None:
    dest_zip.parent.mkdir(parents=True, exist_ok=True)
    tmp_zip = dest_zip.with_suffix(".zip.tmp")
    with zipfile.ZipFile(tmp_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for arcname, src_path in files.items():
            zf.write(src_path, arcname=arcname)
    tmp_zip.replace(dest_zip)


def extract_zip_safely(zip_path: Path, dest_dir: Path) -> None:
    dest_dir = dest_dir.resolve()
    dest_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, "r") as zf:
        for member in zf.infolist():
            norm_name = member.filename.replace("\\", "/")
            if norm_name.startswith("/") or ".." in Path(norm_name).parts:
                raise ValueError(f"Illegal zip entry path: {member.filename}")
            target = (dest_dir / norm_name).resolve()
            if target != dest_dir and dest_dir not in target.parents:
                raise ValueError(f"Zip-Slip detected: {member.filename}")
            if member.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                with zf.open(member, "r") as src, target.open("wb") as dst:
                    while True:
                        buf = src.read(65536)
                        if not buf:
                            break
                        dst.write(buf)


def matches_branch_filters(
    branch_name: str,
    include_prefixes: Optional[List[str]] = None,
    exclude_prefixes: Optional[List[str]] = None,
) -> bool:
    if include_prefixes:
        if not any(branch_name.startswith(p) for p in include_prefixes if p):
            return False
    if exclude_prefixes:
        if any(branch_name.startswith(p) for p in exclude_prefixes if p):
            return False
    return True
