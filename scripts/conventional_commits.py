#!/usr/bin/env python3
"""Shared Conventional Commits 1.0.0 parser and validator."""

from __future__ import annotations

from dataclasses import dataclass
import re

ALLOWED_TYPES: tuple[str, ...] = (
    "feat",
    "fix",
    "improve",
    "perf",
    "refactor",
    "docs",
    "style",
    "test",
    "build",
    "ci",
    "chore",
    "revert",
)
ALLOWED_TYPE_SET = frozenset(ALLOWED_TYPES)
DEPS_SCOPES = frozenset({"deps", "deps-dev"})
DEPS_PARENT_TYPES = frozenset({"chore", "build"})
MAX_HEADER_LENGTH = 108

EXEMPT_PREFIXES: tuple[str, ...] = (
    "Merge ",
    'Revert "',
    "fixup! ",
    "squash! ",
    "amend! ",
)

SCISSOR_RE = re.compile(r"^#\s*-+\s*>8\s*-+$")
STRICT_HEADER_RE = re.compile(
    r"^(?P<type>[a-z]+)(?:\((?P<scope>[^()\r\n]+)\))?(?P<bang>!)?: (?P<desc>\S.*)$"
)
DIAGNOSTIC_HEADER_RE = re.compile(
    r"^(?P<type>[A-Za-z][A-Za-z0-9_-]*)(?:\((?P<scope>[^()\r\n]*)\))?(?P<bang>!)?(?P<sep>\s*[:：][ ]?)(?P<desc>.*)$"
)
STRICT_BREAKING_LINE_RE = re.compile(r"^BREAKING[ -]CHANGE: (\S.*)$")
LOOSE_BREAKING_RE = re.compile(
    r"^(?:[-*]\s+)?(?P<token>breaking[\s_-]*changes?|破坏性变更|不兼容变更)\s*(?P<colon>[:：])(.*)$",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class ParsedCommit:
    type: str
    scope: str | None
    is_breaking: bool
    description: str
    breaking_notes: tuple[str, ...] = ()


def strip_git_commit_comments(raw_message: str) -> list[str]:
    lines: list[str] = []
    for line in raw_message.splitlines():
        if SCISSOR_RE.match(line):
            break
        if line.startswith("#"):
            continue
        lines.append(line)

    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    return lines


def is_exempt_git_message(header: str) -> bool:
    return header.startswith(EXEMPT_PREFIXES)


def _normalize_whitespace(text: str) -> str:
    return " ".join(text.split())


def _is_valid_scope(scope: str | None) -> bool:
    if scope is None:
        return True
    return bool(scope.strip()) and scope == scope.strip()


def parse_commit_message(subject: str, body: str = "") -> ParsedCommit | None:
    if "\n" in subject or "\r" in subject:
        return None

    match = STRICT_HEADER_RE.match(subject)
    if not match:
        return None

    commit_type = match.group("type")
    if commit_type not in ALLOWED_TYPE_SET:
        return None

    scope = match.group("scope")
    if not _is_valid_scope(scope):
        return None

    desc = match.group("desc").strip()
    if not desc:
        return None

    is_bang = bool(match.group("bang"))

    breaking_notes: list[str] = []
    for line in body.splitlines():
        breaking_match = STRICT_BREAKING_LINE_RE.match(line)
        if breaking_match:
            note = _normalize_whitespace(breaking_match.group(1))
            if note:
                breaking_notes.append(note)

    return ParsedCommit(
        type=commit_type,
        scope=scope,
        is_breaking=is_bang or bool(breaking_notes),
        description=desc,
        breaking_notes=tuple(breaking_notes),
    )


def _type_error_message(raw_type: str) -> str:
    lowered = raw_type.lower()
    if lowered == "update":
        return '不允许使用提交类型 "update"；请改用 improve（既有功能优化）、feat（新功能）、perf（性能优化）或 refactor（内部重构）。'
    if lowered in {"deps", "dep"}:
        return '不允许使用提交类型 "deps"；依赖升级请改用 "chore(deps): <说明>" 或 "build(deps): <说明>"。'
    return f'不支持的提交类型 "{raw_type}"，仅允许：{", ".join(ALLOWED_TYPES)}。'


def validate_commit_message(raw_message: str) -> list[str]:
    lines = strip_git_commit_comments(raw_message)
    if not lines:
        return ["提交信息不能为空。"]

    header = lines[0]
    if is_exempt_git_message(header):
        return []

    errors: list[str] = []
    if len(header) > MAX_HEADER_LENGTH:
        errors.append(
            f"首行长度不能超过 {MAX_HEADER_LENGTH} 个字符（当前 {len(header)} 个字符）。"
        )

    strict_match = STRICT_HEADER_RE.match(header)
    if strict_match:
        commit_type = strict_match.group("type")
        scope = strict_match.group("scope")
        if commit_type not in ALLOWED_TYPE_SET:
            errors.append(_type_error_message(commit_type))
        if not _is_valid_scope(scope):
            errors.append("scope 不能为空且首尾不能包含空白字符。")
    else:
        diag_match = DIAGNOSTIC_HEADER_RE.match(header)
        if not diag_match:
            errors.append(
                '首行不符合 Conventional Commits 1.0.0 格式，应为 "<type>(<scope>): <说明>" 或 "<type>: <说明>"。'
            )
        else:
            raw_type = diag_match.group("type")
            scope = diag_match.group("scope")
            sep = diag_match.group("sep")
            desc = diag_match.group("desc")

            if raw_type != raw_type.lower():
                errors.append(f'提交类型 "{raw_type}" 必须全部小写。')
            if raw_type.lower() not in ALLOWED_TYPE_SET:
                errors.append(_type_error_message(raw_type))

            if scope is not None:
                if not scope.strip():
                    errors.append("括号内的 scope 不能为空；无模块时请省略括号。")
                elif scope != scope.strip():
                    errors.append(f'scope "{scope}" 首尾不能包含空白字符。')

            if "：" in sep:
                errors.append('必须使用英文冒号加单个空格 ": "，不能使用中文冒号 "："。')
            elif sep != ": ":
                errors.append(
                    "冒号前不能有空格，且冒号后必须紧跟一个英文空格（格式：<type>(<scope>): <说明>）。"
                )

            if not desc.strip():
                errors.append("冒号后必须填写变更说明，不能为空。")
            elif desc[0].isspace():
                errors.append("冒号后只能有一个英文空格，说明首字符不能是空白。")

    if len(lines) > 1 and lines[1].strip() != "":
        errors.append("标题行与正文或 Footer 之间必须空一行。")

    for line in lines[1:]:
        loose_match = LOOSE_BREAKING_RE.match(line.strip())
        if not loose_match:
            continue

        token = loose_match.group("token")
        colon = loose_match.group("colon")
        is_exact_footer_prefix = (
            token in {"BREAKING CHANGE", "BREAKING-CHANGE"}
            and colon == ":"
            and not line.startswith((" ", "\t", "-", "*"))
        )
        if not is_exact_footer_prefix:
            errors.append(
                '破坏性变更 Footer 必须顶格使用全大写 "BREAKING CHANGE: <说明>" 或 "BREAKING-CHANGE: <说明>"。'
            )
        elif not STRICT_BREAKING_LINE_RE.match(line):
            errors.append("BREAKING CHANGE Footer 冒号后必须紧跟一个英文空格和具体说明。")

    return errors
