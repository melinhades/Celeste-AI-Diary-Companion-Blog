#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""仓库布局契约：阻止根目录再次变成「什么都能堆」的地方。

背景
----
这个仓库根目录历史上散落过数据库备份、197KB 的研究底稿、补丁、截图、
两份 compose 文件和四套质量配置；docs/ 也曾长期没有入口，40 多份文档
只能靠文件名猜。一次大搬运会断掉 README、规格文档、Java 注释里的交叉引用，
所以这里采用「祖父条款 + 门禁」：

    存量文件不强行搬（避免断链），但任何新增的散落文件都必须先归类。

检查项
------
1. 根目录被 git 跟踪的文件必须落在白名单里（分「常驻」与「已知历史遗留」）；
2. 工具脚本统一在 tools/，scripts/ 不再存在；
3. docs/README.md 存在，且其中所有本地相对链接都指向真实、且已入库的文件/目录
   （本机存在但被忽略的文件，在 GitHub 上就是 404）。

用法（仓库根目录执行）：
    python tools/check-repo-layout.py --check
    python tools/check-repo-layout.py --selftest    # 内置夹具验证判定逻辑

退出码：0 = 通过；1 = 违反契约；2 = 脚本自身/环境有问题。
"""
from __future__ import annotations

import argparse
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DOCS = ROOT / "docs"
TOOLS = ROOT / "tools"

# 根目录「应该常驻」的文件：构建入口、许可证、对外文档、质量配置。
CORE = {
    ".gitignore", "CONTRIBUTING.md", "CONTRIBUTING.src.md",
    "AGENTS.md", "Dockerfile", "LICENSE", "README.md", "README.src.md",
    "TROUBLESHOOTING.md", "pom.xml", "qodana.yaml",
    "checkstyle.xml", "checkstyle-suppressions.xml", "spotbugs-excludes.xml",
}

# 已知历史遗留：不搬（有交叉引用 / 部署契约），但明确登记，不再新增同类。
LEGACY = {
    "blog_backup.sql",                    # 基线 DDL；被 PROJECT_CONTEXT 引用
    "celeste-dash-反编译研究.md",          # 研究底稿；被规格文档与长文引用
    "prod_articles.json",                 # 一次性导出的文章清单
    "docker-compose.milvus.yml",          # 被 milvus-deploy 引用
    "docker-compose.milvus.local.yml",    # 同上，本机镜像源覆盖
}

REQUIRED_TOOLS = {
    "build_readme_fonts.py", "build_zh_font_slices.py", "migrate_zh_font.py",
    "bump-asset-version.py", "prompt-eval-diff.py", "check-repo-layout.py",
}


def tracked_paths() -> set[str]:
    """全部被 git 跟踪的路径；用于确认导航链接在 GitHub 上也真实存在。"""
    raw = subprocess.check_output(
        ["git", "-c", "core.quotepath=false", "ls-files"], cwd=ROOT
    )
    return set(raw.decode("utf-8", errors="replace").splitlines())


def tracked_root_files() -> list[str]:
    """只查 git 跟踪的一级文件：被 .gitignore 忽略的本地产物不该算违规。"""
    return sorted(
        p for p in tracked_paths()
        if p and "/" not in p and not p.startswith(".")
    )


def unknown_root_files(files) -> list[str]:
    """白名单之外的根目录文件（纯函数，便于 selftest）。"""
    return [f for f in files if f not in CORE and f not in LEGACY]


def markdown_links(text: str) -> list[str]:
    """抽出 ](...) 里的本地链接；跳过外链、锚点、mailto。"""
    import re
    out = []
    for m in re.finditer(r"\]\(([^)]+)\)", text):
        target = m.group(1).split("#", 1)[0].strip()
        if not target or target.startswith(("http://", "https://", "mailto:")):
            continue
        out.append(target)
    return out


def broken_doc_links(text: str, base: Path) -> list[str]:
    """返回解析不到实体的链接（纯函数，base 可换成临时目录做 selftest）。"""
    return [t for t in markdown_links(text) if not (base / t).exists()]


def untracked_doc_links(text: str, base: Path) -> list[str]:
    """链接指向本机存在、但没入库的文件 —— GitHub 上会是 404。"""
    tracked = tracked_paths()
    out = []
    for t in markdown_links(text):
        try:
            rel = (base / t).resolve().relative_to(ROOT).as_posix()
        except ValueError:
            out.append(t)
            continue
        if rel in tracked:
            continue
        prefix = rel.rstrip("/") + "/"
        if any(x.startswith(prefix) for x in tracked):
            continue  # 目录：只要里面有入库文件就算有效
        out.append(t)
    return out


def check() -> int:
    errors: list[str] = []

    try:
        root_files = tracked_root_files()
    except (OSError, subprocess.CalledProcessError) as exc:
        print(f"[FAIL] 无法读取 git 跟踪文件：{exc}")
        return 2

    unknown = unknown_root_files(root_files)
    present_legacy = [f for f in root_files if f in LEGACY]
    if unknown:
        errors.append("根目录出现白名单外的新文件：" + ", ".join(unknown))
    print(f"[OK] 根目录：{len(root_files)} 个跟踪文件全部在白名单内"
          f"（其中 {len(present_legacy)} 项为已登记的历史遗留）")
    if present_legacy:
        print("     已登记遗留：" + ", ".join(present_legacy))
    print("     新增文件请放到 docs/、tools/、blog-ui/ 或对应模块，不要堆在根目录。")

    if (ROOT / "scripts").is_dir():
        errors.append("scripts/ 目录仍存在；工具脚本已统一到 tools/")
    missing_tools = sorted(t for t in REQUIRED_TOOLS if not (TOOLS / t).is_file())
    if missing_tools:
        errors.append("tools/ 缺少脚本：" + ", ".join(missing_tools))
    if not errors:
        print(f"[OK] 工具目录：tools/ {len(REQUIRED_TOOLS)} 个脚本齐全，scripts/ 已移除")

    nav = DOCS / "README.md"
    if not nav.is_file():
        errors.append("docs/README.md 不存在（文档导航缺失）")
    else:
        nav_text = nav.read_text(encoding="utf-8")
        links = markdown_links(nav_text)
        broken = broken_doc_links(nav_text, DOCS)
        untracked = untracked_doc_links(nav_text, DOCS)
        if broken:
            errors.append("docs/README.md 有断链：" + ", ".join(broken))
        if untracked:
            errors.append("docs/README.md 链接指向未入库文件（GitHub 上会 404）："
                          + ", ".join(untracked))
        if not broken and not untracked:
            print(f"[OK] 文档导航：{len(links)} 个本地链接全部有效，且均指向入库文件")

    if errors:
        print("\n[FAIL] 布局契约未通过：")
        for e in errors:
            print("  - " + e)
        return 1
    print("\nPASS")
    return 0


def selftest() -> int:
    cases = [
        ("白名单外文件会被拦", unknown_root_files(["pom.xml", "random.patch"]) == ["random.patch"]),
        ("常驻文件不误报", unknown_root_files(["AGENTS.md", "README.md", "checkstyle.xml"]) == []),
        ("历史遗留不误报", unknown_root_files(["blog_backup.sql"]) == []),
        ("断链会被识别", broken_doc_links("[x](nope.md)", DOCS) == ["nope.md"]),
        ("外链不参与检查", markdown_links("[a](https://example.com) [b](#top)") == []),
    ]
    failed = [name for name, ok in cases if not ok]
    for name, ok in cases:
        print(("  PASS " if ok else "  FAIL ") + name)
    print(f"pass={len(cases) - len(failed)} fail={len(failed)}")
    return 1 if failed else 0


def main() -> int:
    ap = argparse.ArgumentParser(description="仓库布局契约检查")
    ap.add_argument("--check", action="store_true", help="执行检查（默认行为）")
    ap.add_argument("--selftest", action="store_true", help="用内置夹具验证判定逻辑")
    args = ap.parse_args()
    if args.selftest:
        return selftest()
    return check()


if __name__ == "__main__":
    sys.exit(main())
