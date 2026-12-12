#!/usr/bin/env python3
"""Generate categorized Chinese GitHub release notes from Conventional Commits 1.0.0."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import urlsplit

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from conventional_commits import (  # noqa: E402
    DEPS_PARENT_TYPES,
    DEPS_SCOPES,
    parse_commit_message,
)

SECTIONS: tuple[tuple[str, str], ...] = (
    ("breaking", "## ⚠️ 破坏性变更"),
    ("features", "## ⭐ 新增功能"),
    ("improved", "## ⚡ 优化与性能"),
    ("bugfix", "## 🐞 问题修复"),
    ("deps", "## 🔨 依赖升级"),
)

EMPTY_NOTES_FALLBACK = "本版本主要为构建、文档或内部维护调整。"

VERSION_TAG_RE = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)-r(\d+)$")
DEPENDABOT_BUMP_RE = re.compile(
    r"^bump\s+(?P<pkg>.+?)\s+from\s+(?P<old>\S+)\s+to\s+(?P<new>\S+)"
    r"(?:\s+in\s+(?P<dir>\S+))?(?:\s+\(#\d+\))?$",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class Commit:
    full_sha: str
    short_sha: str
    subject: str
    body: str = ""


def run_git(*args: str, cwd: Path | None = None) -> str:
    return subprocess.check_output(
        ["git", *args],
        text=True,
        encoding="utf-8",
        errors="replace",
        cwd=str(cwd) if cwd is not None else None,
    )


def parse_version_tag(tag: str) -> tuple[int, int, int, int] | None:
    match = VERSION_TAG_RE.fullmatch(tag.strip())
    if not match:
        return None
    return tuple(int(group) for group in match.groups())  # type: ignore[return-value]


def parse_github_repo_from_remote(url: str) -> str | None:
    cleaned = url.strip()
    if not cleaned:
        return None

    if "://" in cleaned:
        path = urlsplit(cleaned).path.lstrip("/")
    else:
        scp_match = re.match(r"^[^@\s]+@[^:\s]+:(.+)$", cleaned)
        if not scp_match:
            return None
        path = scp_match.group(1).lstrip("/")

    if path.endswith(".git"):
        path = path[:-4]
    path = path.strip("/")
    parts = [part for part in path.split("/") if part]
    if len(parts) < 2:
        return None
    return "/".join(parts)


def resolve_repo_slug(explicit_repo: str | None, cwd: Path | None = None) -> str | None:
    if explicit_repo:
        cleaned = explicit_repo.strip().strip("/")
        return cleaned or None
    try:
        remote_url = run_git("remote", "get-url", "origin", cwd=cwd)
    except subprocess.CalledProcessError:
        return None
    return parse_github_repo_from_remote(remote_url)


def find_previous_tag(
    target_ref: str,
    target_sha: str,
    tag_pattern: str = "*.*.*-r*",
    cwd: Path | None = None,
) -> str | None:
    raw_tags = run_git("tag", "--merged", target_sha, "--list", tag_pattern, cwd=cwd)
    candidates: list[tuple[tuple[int, tuple[int, ...], int, str], str]] = []

    for line in raw_tags.splitlines():
        tag = line.strip()
        if not tag or tag == target_ref:
            continue
        tag_sha = run_git("rev-parse", "--verify", f"{tag}^{{commit}}", cwd=cwd).strip()
        if tag_sha == target_sha:
            continue
        commit_ts = int(run_git("log", "-1", "--format=%ct", tag_sha, cwd=cwd).strip())
        version_tuple = parse_version_tag(tag)
        sort_key = (
            1 if version_tuple is not None else 0,
            version_tuple or (),
            commit_ts,
            tag,
        )
        candidates.append((sort_key, tag))

    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0], reverse=True)
    return candidates[0][1]


def list_commits(
    previous_tag: str | None,
    target_sha: str,
    cwd: Path | None = None,
) -> list[Commit]:
    rev_range = f"{previous_tag}..{target_sha}" if previous_tag else target_sha
    raw_log = run_git(
        "log",
        "--no-merges",
        "--format=%H%x1f%h%x1f%s%x1f%b%x1e",
        rev_range,
        cwd=cwd,
    )

    commits: list[Commit] = []
    for raw_record in raw_log.split("\x1e"):
        record = raw_record.strip("\r\n")
        if not record:
            continue
        parts = record.split("\x1f", 3)
        if len(parts) < 3:
            continue
        full_sha = parts[0].strip()
        short_sha = parts[1].strip()
        subject = parts[2].strip()
        body = parts[3].strip() if len(parts) > 3 else ""
        commits.append(
            Commit(
                full_sha=full_sha,
                short_sha=short_sha,
                subject=subject,
                body=body,
            )
        )
    return commits


def _normalize_whitespace(text: str) -> str:
    return " ".join(text.split())


def _format_dependabot_bump(raw_desc: str) -> str | None:
    match = DEPENDABOT_BUMP_RE.match(raw_desc)
    if not match:
        return None
    pkg = match.group("pkg").strip()
    old = match.group("old").strip()
    new = match.group("new").strip()
    dep_dir = match.group("dir")
    if dep_dir:
        return f"升级 {pkg}（{dep_dir.strip()}）：{old} → {new}"
    return f"升级 {pkg}：{old} → {new}"


def classify_commit(commit: Commit) -> list[tuple[str, str | None, str]]:
    parsed = parse_commit_message(commit.subject, commit.body)
    if parsed is None:
        return []

    is_deps = (
        parsed.type in DEPS_PARENT_TYPES
        and (parsed.scope or "").lower() in DEPS_SCOPES
    )
    dependabot_desc = _format_dependabot_bump(parsed.description) if is_deps else None
    formatted_desc = (
        dependabot_desc
        if dependabot_desc is not None
        else _normalize_whitespace(parsed.description)
    )

    if is_deps:
        regular_category: str | None = "deps"
    elif parsed.type == "feat":
        regular_category = "features"
    elif parsed.type in {"improve", "perf"}:
        regular_category = "improved"
    elif parsed.type == "fix":
        regular_category = "bugfix"
    else:
        regular_category = None

    display_scope = None if (is_deps or parsed.scope is None) else parsed.scope

    entries: list[tuple[str, str | None, str]] = []
    if parsed.breaking_notes:
        for note in parsed.breaking_notes:
            entries.append(("breaking", display_scope, note))
        if regular_category is not None and formatted_desc not in parsed.breaking_notes:
            entries.append((regular_category, display_scope, formatted_desc))
    elif parsed.is_breaking:
        entries.append(("breaking", display_scope, formatted_desc))
    elif regular_category is not None:
        entries.append((regular_category, display_scope, formatted_desc))

    return entries


def _entry_sort_key(display_scope: str | None, text: str) -> tuple[int, str, str]:
    if display_scope is not None:
        return (0, display_scope.casefold(), text.casefold())
    return (1, text.casefold(), "")


def render_release_notes(
    commits: list[Commit],
    *,
    repo: str | None,
    server_url: str,
    previous_tag: str | None,
    current_ref: str,
) -> str:
    normalized_server = server_url.rstrip("/")
    grouped: dict[str, list[tuple[str | None, str, Commit]]] = {
        key: [] for key, _ in SECTIONS
    }

    for commit in commits:
        for category, display_scope, text in classify_commit(commit):
            grouped[category].append((display_scope, text, commit))

    blocks: list[str] = []
    for key, heading in SECTIONS:
        items = grouped[key]
        if items:
            items.sort(key=lambda item: _entry_sort_key(item[0], item[1]))
            lines = []
            for display_scope, text, commit in items:
                rendered_text = f"**{display_scope}**：{text}" if display_scope else text
                if repo:
                    lines.append(
                        f"- {rendered_text} [{commit.short_sha}]({normalized_server}/{repo}/commit/{commit.full_sha})"
                    )
                else:
                    lines.append(f"- {rendered_text} ({commit.short_sha})")
            blocks.append(f"{heading}\n\n" + "\n".join(lines))

    if not blocks:
        blocks.append(EMPTY_NOTES_FALLBACK)

    if previous_tag and repo:
        blocks.append(
            f"**完整变更记录**：[{previous_tag}...{current_ref}]"
            f"({normalized_server}/{repo}/compare/{previous_tag}...{current_ref})"
        )

    return "\n\n".join(blocks) + "\n"


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Generate categorized Chinese release notes from Conventional Commits 1.0.0."
    )
    parser.add_argument(
        "--tag",
        default="HEAD",
        help="Target tag or git ref for the release (default: HEAD).",
    )
    parser.add_argument(
        "--previous-tag",
        default=None,
        help="Explicit previous tag; auto-detected when omitted.",
    )
    parser.add_argument(
        "--tag-pattern",
        default="*.*.*-r*",
        help="Glob pattern used when auto-detecting the previous tag (default: *.*.*-r*).",
    )
    parser.add_argument(
        "--repo",
        default=None,
        help="Repository slug (e.g. owner/repo); parsed from origin remote when omitted.",
    )
    parser.add_argument(
        "--server-url",
        default="https://github.com",
        help="Git server base URL (default: https://github.com).",
    )
    parser.add_argument(
        "--output",
        default=None,
        help="Output file path (UTF-8, LF); writes to stdout when omitted.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")

    args = build_arg_parser().parse_args(argv)
    target_sha = run_git("rev-parse", "--verify", f"{args.tag}^{{commit}}").strip()

    if args.previous_tag is not None:
        previous_tag = args.previous_tag.strip() or None
    else:
        previous_tag = find_previous_tag(
            target_ref=args.tag,
            target_sha=target_sha,
            tag_pattern=args.tag_pattern,
        )

    repo = resolve_repo_slug(args.repo)
    commits = list_commits(previous_tag=previous_tag, target_sha=target_sha)
    notes = render_release_notes(
        commits,
        repo=repo,
        server_url=args.server_url,
        previous_tag=previous_tag,
        current_ref=args.tag,
    )

    if args.output:
        output_path = Path(args.output)
        output_path.parent.mkdir(parents=True, exist_ok=True)
        with output_path.open("w", encoding="utf-8", newline="\n") as handle:
            handle.write(notes)
    else:
        sys.stdout.write(notes)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
