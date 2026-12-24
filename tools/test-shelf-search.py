"""Offline desktop shelf regression. Optional SHELF_BASE_REF for before screenshot."""
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright
import mimetypes
import os
import runpy
import subprocess

fixture = runpy.run_path(str(Path(__file__).with_name("test-diary-turn.py")))
SITE, API = fixture["SITE"], fixture["API"]
OUT = Path.home() / "Pictures" / "celeste-shelf"
OUT.mkdir(exist_ok=True, parents=True)


def run(browser, base=None, zone="Asia/Shanghai"):
    ctx = browser.new_context(viewport={"width": 1440, "height": 960}, timezone_id=zone,
                              service_workers="block")
    page = ctx.new_page()
    page.set_default_timeout(7500)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.add_init_script("localStorage.setItem('token','A');localStorage.setItem('__account','A')")
    rows = []
    calls = []

    def route(r):
        req = r.request
        path = urlsplit(req.url).path
        if base and path in ["/shelf.html", "/js/shelf.js", "/js/lib/diaryApi.js", "/css/shelf.css"]:
            return r.fulfill(body=subprocess.check_output(["git", "show", base + ":blog-ui" + path]),
                             content_type=mimetypes.guess_type(path)[0])
        if req.url.startswith(API) and path in ["/diary/list", "/diary/search"] and req.method != "OPTIONS":
            q = req.post_data_json or {}
            calls.append(q)
            hits = [d for d in rows if q.get("keyword", "") in d["title"] + d["content"]
                    and q.get("from", 0) <= d["createDate"] < q.get("until", 10**15)]
            offset = (q.get("page", 1) - 1) * 50
            records = hits[offset:offset+50]
            if zone == "America/Los_Angeles":
                records = [dict(d, createDate="2025-01-01 00:00:00") for d in records]
            return r.fulfill(json={"success": True, "data": {"list": records,
                             "total": len(hits), "hasMore": len(hits) > offset + 50}},
                             headers={"Access-Control-Allow-Origin": SITE})
        return fixture["route_request"](r)

    ctx.route("**/*", route)
    page.goto(SITE + "/blank")
    now = page.evaluate("Date.now()")
    examples = [("雪停在了半山腰", "出门时还在下雪。走到半山腰，云散了，远处的灯一盏一盏亮起来。"),
                ("给春天留一张票", "翻到一张旧车票，背面写着下次要去的地方。"),
                ("一封迟到的回信", "今天终于把那封信写完了。合上信封的时候，松了一口气。"),
                ("在屋顶等日落", "风很轻，天空像一颗慢慢融化的橘子。")]
    for i in range(52):
        title, content = examples[i % 4]
        stamp = 1735660800000 if i >= 50 else 1739980800000 - i * 86400000
        rows.append(dict(id=str(i), title=title if i < 50 else "跨年车票", content=content,
                         createDate=stamp, updateDate=stamp if i < 50 else now))
    if zone == "America/Los_Angeles":
        rows[:] = rows[50:51]
    page.goto(SITE + "/shelf.html", wait_until="domcontentloaded")
    if zone == "America/Los_Angeles":
        page.get_by_text("Dec 31, 2024", exact=True).wait_for()
        for label in ["开始日期", "结束日期"]:
            page.get_by_label(label).fill("2024-12-31")
        page.get_by_text("查找", exact=True).click()
        page.wait_for_function("document.querySelector('.shelf-note').innerText.includes('找到 1')")
        assert any(q.get("from") == 1735632000000 for q in calls)
        print("PASS: Beijing Jan 1 midnight -> Los Angeles Dec 31")
        return ctx.close()
    page.wait_for_timeout(1800)
    print("shelf", page.locator("#diaryVue").inner_text()[:80], errors[:2], flush=True)
    item = page.locator("#diaryVue .shelf-row")
    assert item.count() == 50
    page.screenshot(path=OUT / ("before.png" if base else "index.png"))
    if base:
        return ctx.close()
    page.get_by_text("票卡", exact=True).click()
    page.wait_for_timeout(500)
    assert item.first.evaluate("el => getComputedStyle(el).opacity") == "1"
    page.screenshot(path=OUT / "tickets.png")
    page.locator(".shelf-more").click()
    item.nth(50).wait_for()
    item.last.scroll_into_view_if_needed()
    page.wait_for_timeout(650)
    y = page.evaluate("scrollY")
    item.last.click()
    assert page.locator("#detail .pos").inner_text() == "1 / 2"
    page.locator("#detail .next-e").click()
    assert page.locator("#detail .pos").inner_text() == "2 / 2"
    page.locator("#detail .back").click()
    print("scroll",y,page.evaluate("scrollY"), flush=True)
    assert abs(page.evaluate("scrollY") - y) < 5
    page.get_by_label("关键词").fill("跨年车票")
    for label in ["开始日期", "结束日期"]:
        page.get_by_label(label).fill("2025-01-01")
    page.get_by_text("查找", exact=True).click()
    page.wait_for_function("document.querySelector('.shelf-note').innerText.includes('找到 2')")
    page.wait_for_timeout(750)
    page.screenshot(path=OUT / "result.png")
    assert calls[-1]["from"] == 1735660800000 and calls[-1]["until"] == 1735747200000
    page.get_by_label("关键词").fill("不存在")
    page.get_by_text("查找", exact=True).click()
    page.get_by_text("没找到符合条件", exact=False).wait_for()
    page.get_by_text("重置", exact=True).click()
    item.first.wait_for()
    assert not errors, errors
    for i, d in enumerate(rows):
        d["createDate"] = now - (i + 1) * 3600000
    page.reload(wait_until="domcontentloaded")
    page.get_by_label("关键词").fill("不存在")
    page.get_by_text("查找", exact=True).click()
    page.wait_for_function("Store.getJson(Store.KEYS.DIARY_SNAPSHOTS, []).length === 2")
    assert page.evaluate("Store.getJson(Store.KEYS.DIARY_SNAPSHOTS, []).map(s=>s.count)") == [52, 52]
    assert not errors, errors
    print("PASS: 50 -> 52, local midnight, same day, back, empty, reset, independent 52/52 recaps")
    ctx.close()


with sync_playwright() as pw:
    with pw.chromium.launch() as browser:
        if os.getenv("SHELF_BASE_REF"):
            run(browser, os.environ["SHELF_BASE_REF"])
        run(browser)
        run(browser, zone="America/Los_Angeles")
