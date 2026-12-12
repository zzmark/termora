#!/usr/bin/env python3
"""Validate a git commit message file against Conventional Commits 1.0.0."""

from __future__ import annotations

from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from conventional_commits import (  # noqa: E402
    ALLOWED_TYPES,
    strip_git_commit_comments,
    validate_commit_message,
)


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8")

    args = sys.argv[1:] if argv is None else argv
    if not args:
        sys.stderr.write("用法：validate-commit-msg.py <commit-msg-file>\n")
        return 1

    msg_path = Path(args[0])
    raw_message = msg_path.read_text(encoding="utf-8", errors="replace")
    errors = validate_commit_message(raw_message)
    if not errors:
        return 0

    cleaned_lines = strip_git_commit_comments(raw_message)
    first_line = cleaned_lines[0] if cleaned_lines else ""
    sys.stderr.write("提交信息不符合 Conventional Commits 1.0.0 规范：\n")
    for err in errors:
        sys.stderr.write(f"  - {err}\n")
    if first_line:
        sys.stderr.write(f"当前首行：{first_line}\n")
    sys.stderr.write(
        "标准格式：<type>(<scope>): <说明> 或 <type>: <说明>\n"
        f"允许类型：{', '.join(ALLOWED_TYPES)}\n"
        "示例：\n"
        "  feat(SSH): 新增连接信息浮窗\n"
        "  improve(SSH): 状态栏溢出改为翻页按钮\n"
        "  fix(SSH): 修复 SOCKS5 代理响应截断\n"
        "  chore(deps): 升级 okhttp 至 5.4.0\n"
    )
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
