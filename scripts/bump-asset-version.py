#!/usr/bin/env python3
"""统一刷新前端静态资源的 ?v= 指纹。

背景：blog-ui 无构建，改完 js/css 只能手工把每个页面里的 ?v= 改掉。
漏改的后果很隐蔽——本地刷新正常，线上用户继续吃旧缓存。
WebAssetVersionTest 会在 verify 阶段拦下「缺版本号 / 同资源多版本」，
但只报错不修；这个脚本负责「一步改对」。

用法（在仓库根目录执行）：
    python scripts/bump-asset-version.py js/diary.js
    python scripts/bump-asset-version.py js/diary.js css/diary.css
    python scripts/bump-asset-version.py --dry-run js/diary.js
    python scripts/bump-asset-version.py --check          # 只体检不改

版本号格式沿用项目惯例 YYYYMMDD + 小写字母；同一天重复 bump 自动进位
(a -> b -> ... -> z -> a2)，避免撞上旧版本导致浏览器复用缓存。
"""
import argparse
import datetime
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UI = ROOT / "blog-ui"
# 与 WebAssetVersionTest 保持一致：顶层页面 + _demos/ 归档页都参与门禁。
# 归档页用 <base href="../"> 解析，资源仍在 blog-ui 根下，所以路径写法与顶层相同。
REF = re.compile(r'(?P<prefix>(?:src|href)=")(?P<asset>(?:js|css)/[^"?]+)\?v=(?P<ver>[A-Za-z0-9]+)"')


def pages():
    return sorted(list(UI.glob("*.html")) + list((UI / "_demos").glob("*.html")))


def refs_of(asset):
    """返回 [(页面, 原版本号)]，只匹配精确资源路径。"""
    out = []
    for page in pages():
        text = page.read_text(encoding="utf-8")
        for m in REF.finditer(text):
            if m.group("asset") == asset:
                out.append((page, m.group("ver")))
    return out


def next_version(existing):
    """当天未用过的最小字母后缀：a, b, ... z, aa, ab ..."""
    today = datetime.date.today().strftime("%Y%m%d")
    i = 0
    while True:
        if i < 26:
            suffix = chr(ord("a") + i)
        else:
            suffix = chr(ord("a") + i // 26 - 1) + chr(ord("a") + i % 26)
        candidate = today + suffix
        if candidate not in existing:
            return candidate
        i += 1


def check():
    versions = {}
    no_version = []
    for page in pages():
        text = page.read_text(encoding="utf-8")
        raw = re.findall(r'(?:src|href)="((?:js|css)/[^"]+)"', text)
        for ref in raw:
            if "?v=" not in ref:
                no_version.append(f"{page.name} -> {ref}")
                continue
            asset, ver = ref.split("?v=", 1)
            versions.setdefault(asset, set()).add(ver)
    bad = {a: v for a, v in versions.items() if len(v) > 1}
    print(f"资源 {len(versions)} 个，缺版本号 {len(no_version)} 处，版本不一致 {len(bad)} 个")
    for line in no_version:
        print("  缺版本:", line)
    for asset, vers in sorted(bad.items()):
        print("  不一致:", asset, sorted(vers))
    return not no_version and not bad


def bump(assets, dry_run=False):
    all_versions = set()
    for page in pages():
        for m in REF.finditer(page.read_text(encoding="utf-8")):
            all_versions.add(m.group("ver"))
    changed = 0
    for asset in assets:
        hits = refs_of(asset)
        if not hits:
            print(f"跳过 {asset}: 顶层页面里没有引用（确认路径是否写错，或在 _demos/ 归档里）")
            continue
        new_ver = next_version(all_versions)
        all_versions.add(new_ver)
        print(f"{asset}: {len(hits)} 处引用 -> ?v={new_ver}"
              f"（原版本 {sorted({v for _, v in hits})}）")
        for page, _ in hits:
            text = page.read_text(encoding="utf-8")
            new_text = re.sub(
                r'((?:src|href)="' + re.escape(asset) + r')\?v=[A-Za-z0-9]+"',
                r'\1?v=' + new_ver + '"',
                text,
            )
            if new_text != text:
                changed += 1
                if not dry_run:
                    page.write_text(new_text, encoding="utf-8")
    if dry_run:
        print(f"[dry-run] 将改动 {changed} 个页面，未写入")
    else:
        print(f"已改动 {changed} 个页面")
    return changed


def main():
    ap = argparse.ArgumentParser(description="刷新 blog-ui 静态资源指纹")
    ap.add_argument("assets", nargs="*", help="要刷新的资源路径，如 js/diary.js")
    ap.add_argument("--check", action="store_true", help="只体检，不改变文件")
    ap.add_argument("--dry-run", action="store_true", help="打印将要做的改动但不写入")
    args = ap.parse_args()

    if args.check:
        return 0 if check() else 1
    if not args.assets:
        ap.error("请给出至少一个资源路径，或用 --check 体检")
    bump(args.assets, args.dry_run)
    ok = check()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
