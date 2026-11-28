#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把全站中文字体从 15.76MB 的 OTF 切到 unicode-range 分片（css/zh-font.css）。

做什么：
  1) 删掉各 CSS / 内联样式里引用 NotoSansCJKsc-Medium.otf 的 @font-face 块
  2) 在页面首个样式表前插入 <link rel="stylesheet" href="css/zh-font.css">
  3) 把 OTF 的 preload 换成 zh-core.woff2（首屏只有这一片）

改完务必核对：grep NotoSansCJKsc 应无结果。
"""
import glob
import os
import re

UI = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'blog-ui'))
VER = '20261128a'
FONT_LINK = f'<link rel="stylesheet" href="css/zh-font.css?v={VER}">'

CSS_FILES = ['css/common.css', 'css/diary.css', 'css/me.css', 'css/shelf.css', 'css/shop.css']
HTML_FILES = ['index.html', 'diary.html', 'me.html', 'shelf.html', 'shop.html', 'login.html',
              'register.html', 'archives.html', 'article.html', 'messages.html', 'roundtable.html',
              'write.html', 'cassette.html', 'berryos.html', 'api-key-setup-enhanced.html']

# @font-face { ... url('...NotoSansCJKsc...') ... }
FACE_RE = re.compile(r'@font-face\s*\{[^}]*NotoSansCJKsc[^}]*\}\s*', re.I)
PRELOAD_RE = re.compile(
    r'<link[^>]*rel=["\']preload["\'][^>]*NotoSansCJKsc[^>]*>\s*', re.I)


def strip_faces(text):
    """删掉引用大 OTF 的 @font-face，返回（新文本, 删除数）"""
    n = len(FACE_RE.findall(text))
    return FACE_RE.sub('', text), n


def inject_link(text):
    """在第一个 stylesheet link 前插入字体分片样式"""
    if 'zh-font.css' in text:
        return text, False
    m = re.search(r'[ \t]*<link[^>]*rel=["\']stylesheet["\']', text, re.I)
    if m:
        return text[:m.start()] + '    ' + FONT_LINK + '\n' + text[m.start():], True
    m = re.search(r'</head>', text, re.I)
    if m:
        return text[:m.start()] + '    ' + FONT_LINK + '\n' + text[m.start():], True
    return text, False


def main():
    for rel in CSS_FILES:
        p = os.path.join(UI, rel)
        s = open(p, encoding='utf-8').read()
        s2, n = strip_faces(s)
        if n:
            open(p, 'w', encoding='utf-8', newline='\n').write(s2)
        print(f'{rel:<22} 删除 @font-face {n} 处')

    for rel in HTML_FILES:
        p = os.path.join(UI, rel)
        if not os.path.exists(p):
            print(f'{rel:<22} 跳过（不存在）')
            continue
        s = open(p, encoding='utf-8').read()
        s, nface = strip_faces(s)
        s, npre = PRELOAD_RE.subn(
            f'<link rel="preload" href="fonts/zh-core.woff2" as="font" type="font/woff2" crossorigin>\n    ', s)
        s, added = inject_link(s)
        if nface or npre or added:
            open(p, 'w', encoding='utf-8', newline='\n').write(s)
        print(f'{rel:<22} 内联字体块 {nface}  preload {npre}  插入link {int(added)}')


if __name__ == '__main__':
    main()
