"""Build a portable (within this checkout) offline asset explorer. Python 3.10+."""
import hashlib
import json
import posixpath
import re
import struct
from collections import defaultdict
from pathlib import Path
from urllib.parse import unquote

HERE = Path(__file__).resolve().parent
UI = HERE.parents[1] / "blog-ui"
ROOT = UI / "Atlases"
LITERAL = re.compile(r"""Atlases/([^"'<>).?#\x60$\r\n]*?(?:\.[a-z0-9]{2,5}(?=["'\x60?#)\s])|(?=["'\x60$)])))""", re.I)
LINK = re.compile(r"""(?:src|href)\s*=\s*["']([^"']+?\.(?:js|css))(?:[?#][^"']*)?["']""", re.I)


def references():
    direct, possible, pages = (defaultdict(set) for _ in range(3))
    files = {}
    for p in UI.rglob("*"):
        if p.suffix.lower() not in (".js", ".css", ".html") or ROOT in p.parents or p.is_symlink():
            continue
        name = p.relative_to(UI).as_posix()
        if name.startswith(("tests/", "node_modules/")):
            continue
        text = p.read_text(encoding="utf8", errors="replace")
        files[name] = text
        if name.endswith(".html"):
            pages[name].add(name)
            for link in LINK.findall(text):
                dep = posixpath.normpath(posixpath.join(posixpath.dirname(name), link)).lstrip("/")
                pages[dep].add(name)
    for name, text in files.items():
        for no, line in enumerate(text.splitlines(), 1):
            if line.lstrip().startswith(("//", "/*", "* ", "<!--")):
                continue
            for match in LITERAL.finditer(line):
                key = unquote(match[1]).lower()
                # A root constant like 'Atlases/Gameplay/' would match 6,831 assets.
                if not key or "/" not in key.rstrip("/"):
                    continue
                target = direct if posixpath.splitext(key)[1] else possible
                target[key].add((name, no))
    return direct, possible, pages


def build():
    if not ROOT.is_dir():
        raise SystemExit("Missing blog-ui/Atlases. Supply your own local asset library first.")
    direct, possible, pages = references()
    items, refs, ref_ids = [], [], {}
    hashes, sequences = defaultdict(list), defaultdict(list)
    prefixes = defaultdict(list)
    for key in possible:
        prefixes[key.split("/")[0]].append(key)
    for p in sorted(ROOT.rglob("*")):
        if not p.is_file() or p.is_symlink() or not p.resolve().is_relative_to(ROOT.resolve()):
            continue
        path = p.relative_to(ROOT).as_posix()
        key = path.lower()
        size = p.stat().st_size
        digest = hashlib.sha256()
        w = h = 0
        with p.open("rb") as file:
            head = file.read(24)
            if head.startswith(b"\x89PNG\r\n\x1a\n") and len(head) == 24:
                w, h = struct.unpack(">II", head[16:24])
            digest.update(head)
            for chunk in iter(lambda: file.read(131072), b""):
                digest.update(chunk)
        idx = len(items)
        hashes[digest.digest()].append(idx)
        frame = re.fullmatch(r"(.*?)([0-9]{2,})\.png", path, re.I)
        if frame and w:
            sequences[frame[1], len(frame[2])].append((int(frame[2]), idx))
        hits = set(direct[key])
        guesses = set()
        for prefix in prefixes[key.split("/")[0]]:
            if key.startswith(prefix):
                guesses.update(possible[prefix])
        signature = (tuple(sorted(hits)), tuple(sorted(guesses)))
        if signature not in ref_ids:
            ref_ids[signature] = len(refs)
            refs.append([[[name, no, sorted(pages[name])] for name, no in group] for group in signature])
        items.append(dict(path=path, bytes=size, w=w, h=h, ref=ref_ids[signature]))
    groups = {"sequence": [], "duplicate": []}

    def register(kind, ids):
        if len(ids) < 2:
            return
        for idx in ids:
            items[idx][kind] = len(groups[kind])
        groups[kind].append(ids)

    for frames in sequences.values():
        run, prev = [], -1
        for number, idx in sorted(frames):
            if number != prev + 1:
                register("sequence", run)
                run = []
            run.append(idx)
            prev = number
        register("sequence", run)
    for ids in hashes.values():
        register("duplicate", ids)
    return dict(items=items, refs=refs, **groups)


if __name__ == "__main__":
    data = build()
    if not data["items"]:
        raise SystemExit("No local assets found.")
    html = (HERE / "template.html").read_text(encoding="utf8")
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")
    output = HERE / "local.html"
    output.write_text(html.replace("/* DATA */", payload), encoding="utf8")
    print(output, len(data["items"]), "files,", len(data["sequence"]), "sequences,",
          len(data["duplicate"]), "duplicate groups")
