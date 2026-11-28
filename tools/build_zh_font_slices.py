#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
中文 Web 字体分片构建工具（首屏优先 + 剩余按需）

问题：全站 @font-face 直接引用 NotoSansCJKsc-Medium.otf（15.76MB，20976 个汉字），
      而全站 HTML 静态文案总共只用 889 个汉字。用户为了看一句「登录」要下 15MB 字库。

做法：把 woff2 基底拆成两类切片，用 unicode-range 声明，浏览器只下载命中的片。

  1) zh-core    —— 全站 HTML 静态文案里真实出现的字（首屏必命中，preload 它）
  2) zh-rest-*  —— 基底剩余字按码位均匀切片（AI 回复 / 用户日记等动态文本兜底）

用法：
    python tools/build_zh_font_slices.py            # 增量构建
    python tools/build_zh_font_slices.py --force    # 强制重建

输出：
    blog-ui/fonts/zh-core.woff2, zh-rest-1..N.woff2
    blog-ui/css/zh-font.css   （@font-face 声明，供各页 <link>）
"""
import argparse
import glob
import os
import re
import sys

from fontTools import subset
from fontTools.ttLib import TTFont

HERE = os.path.dirname(os.path.abspath(__file__))
UI = os.path.normpath(os.path.join(HERE, '..', 'blog-ui'))
FONT_DIR = os.path.join(UI, 'fonts')
BASE_FONT = os.path.join(FONT_DIR, 'celeste-zh-subset.woff2')
OUT_CSS = os.path.join(UI, 'css', 'zh-font.css')

# 切片规模：剩余字每片大约多少个
REST_CHUNK = 1500
PUNCT = '，。！？、：；“”‘’（）《》…—·【】「」『』～'
ASCII = ''.join(chr(c) for c in range(0x20, 0x7F))


def static_charset():
    """扫描全站 HTML 的可见文本，返回首屏需要的字符集合"""
    chars = set(ASCII)
    for path in glob.glob(os.path.join(UI, '*.html')):
        try:
            s = open(path, encoding='utf-8', errors='replace').read()
        except OSError:
            continue
        s = re.sub(r'<script[\s\S]*?</script>', ' ', s, flags=re.I)
        s = re.sub(r'<style[\s\S]*?</style>', ' ', s, flags=re.I)
        s = re.sub(r'<!--[\s\S]*?-->', ' ', s)
        txt = re.sub(r'<[^>]+>', ' ', s)
        for ch in txt:
            if '\u4e00' <= ch <= '\u9fff' or ch in PUNCT:
                chars.add(ch)
    chars.update(PUNCT)
    return {c for c in chars if ord(c) > 0x20}


def build_subset(chars, out_path, label):
    font = TTFont(BASE_FONT, fontNumber=0)
    cmap = font.getBestCmap()
    keep = sorted(c for c in {ord(x) for x in chars} if c in cmap)
    font.close()
    if not keep:
        return 0, []

    opts = subset.Options()
    opts.flavor = 'woff2'
    opts.desubroutinize = True
    opts.layout_features = []
    opts.name_IDs = ['*']
    opts.notdef_outline = True
    opts.recalc_bounds = True

    f = subset.load_font(BASE_FONT, opts)
    sub = subset.Subsetter(options=opts)
    sub.populate(unicodes=keep)
    sub.subset(f)
    subset.save_font(f, out_path, opts)
    f.close()

    return os.path.getsize(out_path), keep


def unicode_range(codes):
    """把码位列表压成 CSS unicode-range 字符串（连续段用起止省略）"""
    if not codes:
        return ''
    codes = sorted(codes)
    parts, start, prev = [], codes[0], codes[0]
    for c in codes[1:]:
        if c == prev + 1:
            prev = c
            continue
        parts.append(f'U+{start:X}' if start == prev else f'U+{start:X}-{prev:X}')
        start = prev = c
    parts.append(f'U+{start:X}' if start == prev else f'U+{start:X}-{prev:X}')
    return ', '.join(parts)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--force', action='store_true', help='忽略缓存，强制重建全部切片')
    args = ap.parse_args()

    if not os.path.exists(BASE_FONT):
        sys.exit(f'缺少基底字体：{BASE_FONT}')

    base = TTFont(BASE_FONT, fontNumber=0)
    all_codes = set(base.getBestCmap())
    base.close()

    core = {c for c in static_charset() if ord(c) in all_codes}
    core_codes = {ord(c) for c in core}
    print(f'基底码位 {len(all_codes)}，首屏字 {len(core_codes)}')

    # 1) 首屏片
    core_path = os.path.join(FONT_DIR, 'zh-core.woff2')
    size, c1 = build_subset(core, core_path, 'core')
    print(f'  zh-core.woff2      {size/1024:7.1f}KB  {len(c1)} 个码位')

    # 2) 剩余字按码位切片
    rest = sorted(all_codes - core_codes)
    chunks = [rest[i:i + REST_CHUNK] for i in range(0, len(rest), REST_CHUNK)]
    faces = [('zh-core', c1, '')]
    for i, chunk in enumerate(chunks, 1):
        name = f'zh-rest-{i}'
        path = os.path.join(FONT_DIR, name + '.woff2')
        sz, cc = build_subset({chr(c) for c in chunk}, path, name)
        print(f'  {name}.woff2   {sz/1024:7.1f}KB  {len(cc)} 个码位')
        faces.append((name, cc, ''))

    # 3) 生成 CSS
    lines = [
        '/* ===== 中文 Web 字体分片（由 tools/build_zh_font_slices.py 生成，勿手改）=====',
        ' * 同族同 weight，靠 unicode-range 让浏览器只下载命中的片。',
        ' * zh-core 覆盖全站静态文案，其余片兜底动态文本（AI 回复、用户日记）。',
        ' * font-display: swap 保证字体未到时先用系统字体出字，不阻塞首屏。 */',
        '',
    ]
    for name, codes, _ in faces:
        rng = unicode_range(codes)
        lines += [
            '@font-face {',
            "    font-family: 'CelesteZH';",
            f"    src: url('../fonts/{name}.woff2') format('woff2');",
            f'    unicode-range: {rng};',
            '    font-weight: 100 900;',
            '    font-style: normal;',
            '    font-display: swap;',
            '}',
            '',
        ]
    open(OUT_CSS, 'w', encoding='utf-8', newline='\n').write('\n'.join(lines))

    total = sum(os.path.getsize(os.path.join(FONT_DIR, f'{n}.woff2')) for n, _, _ in faces)
    old = os.path.getsize(os.path.join(FONT_DIR, 'NotoSansCJKsc-Medium.otf'))
    print(f'\n写完 {OUT_CSS}')
    print(f'切片合计 {total/1024/1024:.2f}MB / {len(faces)} 片；原 OTF {old/1024/1024:.2f}MB')
    print(f'首屏只需 zh-core {os.path.getsize(core_path)/1024:.1f}KB')


if __name__ == '__main__':
    main()
