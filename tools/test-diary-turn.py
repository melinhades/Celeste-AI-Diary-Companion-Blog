"""Offline diary page-turn browser regression and optional screenshots."""
from pathlib import Path
from urllib.parse import urlsplit, unquote
import mimetypes
import os
from playwright.sync_api import sync_playwright

UI = Path(__file__).resolve().parents[1] / "blog-ui"
SITE = "http://localhost:8765"
API = "http://localhost:8888"
OUT = Path(os.environ.get("DIARY_TURN_SCREENSHOTS", str(Path.home() / "Pictures" / "celeste-turn")))


def route_request(route):
    req = route.request
    url = urlsplit(req.url)
    if req.url.startswith(SITE + "/"):
        name = unquote(url.path.lstrip("/"))
        if name == "blank":
            return route.fulfill(body="<html></html>", content_type="text/html")
        file = (UI / name).resolve()
        if file.is_relative_to(UI.resolve()) and file.is_file():
            return route.fulfill(path=file, content_type=mimetypes.guess_type(name)[0] or "application/octet-stream")
        return route.abort()
    if req.url.startswith(API + "/"):
        headers = {"Access-Control-Allow-Origin": SITE, "Access-Control-Allow-Headers": "authorization,content-type",
                   "Access-Control-Allow-Methods": "GET,POST,PUT,DELETE"}
        if req.method == "OPTIONS":
            return route.fulfill(status=204, headers=headers)
        data = {"id": "100", "account": "A"} if url.path == "/users/currentUser" else True
        return route.fulfill(json={"success": True, "data": data}, headers=headers)
    return route.abort()


def run(browser, label, viewport, reduced=False, screenshots=False):
    ctx = browser.new_context(viewport=viewport, reduced_motion="reduce" if reduced else "no-preference",
                              service_workers="block")
    ctx.route("**/*", route_request)
    control = ctx.new_page()
    control.goto(SITE + "/blank")
    control.evaluate("""() => {
        localStorage.setItem('token','A');localStorage.setItem('__account','A');
        localStorage.setItem('nickname','山间旅人');localStorage.setItem('postcardDate',new Date().toDateString());
        localStorage.setItem('seedState_v2',JSON.stringify({lastRefresh:Date.now(),seeds:[],credited:false,legacyClockFixed:true}));
    }""")
    page = ctx.new_page()
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(SITE + "/diary.html", wait_until="domcontentloaded")
    page.wait_for_function("() => document.querySelector('#contentInput:not([readonly])')")
    page.locator("#journalBook").scroll_into_view_if_needed()
    page.clock.install()
    page.clock.pause_at(page.evaluate("Date.now()") + 1000)
    dots = page.locator("#bookDots > span")
    assert dots.count() >= 4
    def click(n):
        dots.nth(n).evaluate("el => el.click()")
    def settle():
        page.clock.run_for(600)
    def shot(name):
        if screenshots:
            OUT.mkdir(parents=True, exist_ok=True)
            page.screenshot(path=str(OUT / f"{label}-{name}.png"), animations="allow", style="#gameDialog { visibility: hidden !important; }")
    def ids_unique():
        assert page.evaluate("""() => {
            const ids=[...document.querySelectorAll('[id]')].map(e=>e.id);
            return ids.length===new Set(ids).size;
        }""")
    click(1)
    if not reduced:
        assert page.locator(".turning-face").count() == 1
        page.clock.run_for(80)
        assert page.locator(".turning-face").evaluate("el => el.style.transform").startswith("scaleX(")
        def scale():
            return page.locator(".turning-face").evaluate("el => new DOMMatrix(getComputedStyle(el).transform).a")
        assert 0.3 < scale() < 0.7, scale()
        shot("forward-62")
        page.clock.run_for(62)
        assert abs(scale()) < 0.03, scale()
        shot("forward-125")
        page.clock.run_for(62)
        assert not page.locator(".book-reverse:not([hidden])").count() == 0
        shot("forward-187")
    else:
        assert page.locator(".turning-face").count() == 0
    settle()
    shot("forward-done")
    ids_unique()
    body = page.locator("#contentInput")
    body.evaluate("""el=>{el.value='保留草稿';el.dispatchEvent(new Event('input',{bubbles:true}));}""")
    click(3)
    settle()
    ids_unique()
    click(0)
    settle()
    ids_unique()
    click(1)
    settle()
    click(0)
    if not reduced:
        assert page.locator(".turning-face").count() == 1
        page.clock.run_for(80)
        back = page.locator(".book-reverse:not([hidden])").last
        assert back.evaluate("el => new DOMMatrix(getComputedStyle(el).transform).a") < 0
        shot("reverse-62")
    settle()
    ids_unique()
    click(1)
    settle()
    assert body.input_value() == "保留草稿"
    assert not errors, errors
    ctx.close()
    print("PASS", label)


if __name__ == "__main__":
    with sync_playwright() as pw:
        with pw.chromium.launch() as browser:
            run(browser, "desktop", {"width": 1366, "height": 850}, screenshots=bool(os.environ.get("DIARY_TURN_SCREENSHOTS")))
            run(browser, "mobile", {"width": 390, "height": 844}, screenshots=bool(os.environ.get("DIARY_TURN_SCREENSHOTS")))
            run(browser, "reduced", {"width": 800, "height": 700}, reduced=True)
