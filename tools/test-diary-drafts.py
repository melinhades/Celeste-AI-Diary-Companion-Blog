"""Offline Chromium regression. Install playwright and its Chromium browser first."""
from pathlib import Path
from time import monotonic
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

UI = Path(__file__).resolve().parents[1] / "blog-ui"
SITE = "http://localhost:8765"
API = "http://localhost:8888"
DIARY = SITE + "/diary.html"
BODY = "#contentInput"
EXTRA = '[data-tk="jbook-2-0"]'


def run(browser):
    ctx = browser.new_context(service_workers="block")
    saves, pending, errors, wrong_owner = [], [], [], []
    hold = offline = denied = lose_response = False
    receipts, entries = {}, {}
    streams, votes, styles = [], [], []
    auto_calls = []
    started = monotonic()

    def passed(step):
        print(f"PASS chromium / synthetic API / {monotonic() - started:.2f}s elapsed / {step}")

    def route(req):
        request = req.request
        url = urlsplit(request.url)
        if request.url.startswith(SITE + "/"):
            if url.path == "/blank":
                return req.fulfill(body="<html></html>", content_type="text/html")
            if url.path in ("/Atlases/Journal/cover.png", "/Atlases/Journal/page.png"):
                # Keep the real aspect ratio even when the local image library is absent.
                return req.fulfill(content_type="image/svg+xml",
                                   body='<svg xmlns="http://www.w3.org/2000/svg" width="1800" height="1010"/>')
            file = (UI / url.path.lstrip("/")).resolve()
            if file == UI / "js/diary.js":
                source = file.read_text(encoding="utf8").replace("async function triggerAiAnalysis(",
                    "window.testAnalysis = triggerAiAnalysis; window.testOpenChat = () => toggleChat(true); async function triggerAiAnalysis(")
                return req.fulfill(body=source, content_type="application/javascript")
            if file.is_relative_to(UI) and file.is_file() and file.suffix in (".js", ".css", ".html"):
                return req.fulfill(path=file)
            return req.abort()
        if not request.url.startswith(API + "/") or offline:
            return req.abort()
        if request.method == "OPTIONS":
            return req.fulfill(status=204, headers={
                "Access-Control-Allow-Origin": SITE,
                "Access-Control-Allow-Headers": "authorization,content-type",
                "Access-Control-Allow-Methods": "GET,POST,PUT,DELETE"
            })
        token = request.headers.get("authorization", "")
        if url.path in ("/diary/summary", "/diary/companion", "/diary/companion/stream",
                        "/diary/companion/stream/replay"):
            auto_calls.append(url.path)
        if token == "B" and "private-A" in (request.post_data or ""):
            wrong_owner.append(url.path)
        if url.path == "/diary/companion/stream":
            styles.append(request.post_data_json.get("replyStyle"))
            streams.append(str(9007199254740993 + len(streams)))
            body = ('event: delta\ndata: reply ' + streams[-1] + '\n\nevent: done\ndata: {"sessionId":"s",'
                    '"replyId":"' + streams[-1] + '"}\n\n')
            return req.fulfill(body=body, content_type="text/event-stream",
                               headers={"Access-Control-Allow-Origin": SITE})
        if url.path == "/diary/companion/feedback":
            votes.append((token, request.post_data_json))
            return reply(req, True)
        if url.path == "/diary" and request.method == "POST":
            data = request.post_data_json
            saves.append((token, data))
            key = (token[0], data["requestId"])
            if key not in receipts:
                entry_id = data.get("id", "77" if token.startswith("A") else "99")
                entries[token[0], entry_id] = {**data, "id": entry_id}
                receipts[key] = entry_id
            if lose_response:
                return req.abort()
            if hold:
                pending.append(req)
                return
            return reply(req, receipts[key])
        if url.path == "/diary/detail" and url.query == "diaryId=99":
            return reply(req, entries.get((token[0], "99")))
        if url.path == "/diary" and request.method == "DELETE":
            return reply(req, bool(entries.pop((token[0], "99"), None)))
        if url.path == "/users/currentUser":
            if denied:
                return req.fulfill(status=401, body="expired", headers={"Access-Control-Allow-Origin": SITE})
            return reply(req, {"id": "100" if token.startswith("A") else "200", "account": token[0:1]})
        if url.path == "/diary/detail" and url.query == "diaryId=88":
            return reply(req, {"id": "88", "title": "old", "content": "original", "type": "day"})
        return reply(req, None)

    def reply(req, data):
        req.fulfill(json={"success": data is not None, "data": data},
                    headers={"Access-Control-Allow-Origin": SITE})

    ctx.route("**/*", route)
    control = ctx.new_page()
    control.goto(SITE + "/blank")
    page = ctx.new_page()
    page.set_default_timeout(6000)
    page.on("pageerror", lambda error: errors.append(str(error)))

    def login(token):
        control.evaluate("""token => {
            localStorage.setItem('__account', token[0]);
            localStorage.setItem('nickname', 'same-nickname');
            localStorage.setItem('postcardDate', new Date().toDateString());
            localStorage.setItem('token', token);
        }""", token)

    def open_diary(suffix=""):
        page.goto(DIARY + suffix, wait_until="domcontentloaded")
        page.wait_for_function("() => window.BerryDetect && document.querySelector('#contentInput:not([readonly])')")

    def fill(selector, value):
        # Inputs also exist on the pages behind the book cover.
        page.eval_on_selector(selector, """(el, text) => {
            el.value = text;
            el.dispatchEvent(new InputEvent('input', {bubbles:true, data:text}));
        }""", value)

    def save():
        page.keyboard.press("Control+s")

    def status(text):
        page.wait_for_function("text => document.querySelector('#draftStatus')?.textContent.includes(text)", arg=text)

    login("A")
    control.evaluate("""() => {
        localStorage.setItem('jbook-2-0','orphan');
        localStorage.setItem('diaryUnsaved',JSON.stringify({c:'orphan-body'}));
    }""")
    open_diary()
    assert page.input_value(EXTRA) == "" and page.input_value(BODY) == "", "unowned legacy draft was restored"
    fill("#titleInput", "雪")
    fill(BODY, "private-A")
    fill(EXTRA, "[private-A]")
    page.reload(wait_until="domcontentloaded")
    status("恢复")
    assert page.input_value(EXTRA) == "[private-A]" and page.input_value("#titleInput") == "雪"
    assert "private-A" in page.evaluate("BerryDetect.extractDiaryText()")
    fill(BODY, "private-A edited")
    control.evaluate("localStorage.removeItem('token')")
    page.wait_for_url("**/login.html", wait_until="domcontentloaded")
    assert not page.locator(BODY).count()
    login("B")
    control.evaluate("""localStorage.setItem('importantDateToday',
        JSON.stringify({date:new Date().toDateString(), title:'A-only'}))""")
    with page.expect_request(API + "/memory/list"):
        open_diary()
    assert page.input_value(BODY) == page.input_value(EXTRA) == ""
    assert not page.evaluate("BerryDetect.extractDiaryText()")
    fill(BODY, "only-B")
    lose_response = True
    save()
    status("同步失败")
    lose_response = False
    open_diary()
    save()
    status("已同步")
    assert len(saves) == 2 and saves[0] == saves[1] and len(receipts) == 1
    assert saves[0][0] == "B" and saves[0][1]["content"] == "only-B"
    detail = "api('/diary/detail?diaryId=99')"
    assert page.evaluate(detail)["data"]["content"] == "only-B"
    passed("legacy quarantine, reload, logout, B display/detection/submission")

    login("A2")
    page.wait_for_url("**/index.html", wait_until="domcontentloaded")
    open_diary()
    assert page.input_value(BODY) == "private-A edited"
    assert page.evaluate(detail)["data"] is None
    assert not page.evaluate("api('/diary?diaryId=99', 'DELETE')")["data"]
    hold = True
    with page.expect_request(API + "/diary"):
        save()
    save()
    status("同步中")
    assert len(pending) == 1
    fill(BODY, "continued")
    reply(pending.pop(), "77")
    hold = False
    status("新改动")
    assert page.input_value(BODY) == "continued"
    assert saves[-1][1]["content"] == "private-A edited\n\n[private-A]"
    open_diary()
    assert page.input_value(BODY) == "continued"
    offline = True
    save()
    status("同步失败")
    open_diary()
    assert page.input_value(BODY) == "continued"
    offline = False
    save()
    status("已同步")
    assert saves[-1][1]["id"] == "77"
    open_diary()
    assert page.input_value(BODY) == page.input_value(EXTRA) == ""
    passed("same user re-login, double save, late response, offline recovery and retry")

    open_diary("?edit=88")
    page.wait_for_function("document.querySelector('#contentInput').value === 'original'")
    fill(BODY, "edited")
    status("已存本机")
    open_diary()
    assert page.input_value(BODY) == "edited"
    save()
    status("已同步")
    assert saves[-1][1]["id"] == "88"
    open_diary("?edit=88")
    page.wait_for_function("document.querySelector('#contentInput').value === 'original'")
    page.set_viewport_size({"width": 360, "height": 800})
    fill(BODY, "discard this")
    page.once("dialog", lambda dialog: dialog.accept())
    page.locator("#cancelDiaryEdit").click()
    assert not page.input_value(BODY)
    page.set_viewport_size({"width": 1280, "height": 720})
    count = len(saves)
    fill(BODY, "x" * 5001)
    save()
    status("5000")
    assert len(saves) == count and len(page.input_value(BODY)) == 5001
    fill(BODY, "last durable")
    status("已存本机")
    page.evaluate("""() => {
        const set = Storage.prototype.setItem;
        Storage.prototype.setItem = function(k,v) {
            if (k.startsWith('diaryDraft:')) throw new DOMException('full','QuotaExceededError');
            set.call(this,k,v);
        };
    }""")
    fill(BODY, "not persisted")
    status("本机保存失败")
    assert page.input_value(BODY) == "not persisted"
    open_diary()
    assert page.input_value(BODY) == "last durable"
    passed("edit ID, server limits, storage quota and last durable version")
    # A stale tab cannot overwrite the newer local copy or submit its stale version.
    previous = control.evaluate("""() => localStorage.getItem('diaryDraft:v1:100')""")
    control.evaluate("""value => {
        const newer = JSON.parse(value);
        newer.fields['jbook-1-1'] = 'another tab';
        localStorage.setItem('diaryDraft:v1:100',JSON.stringify(newer));
    }""", previous)
    fill(BODY, "stale")
    save()
    status("另一页")
    assert len(saves) == count
    open_diary("?edit=88")
    assert page.input_value(BODY) == "another tab"

    # A rejected token must never be mistaken for a temporary network outage.
    denied = True
    page.reload(wait_until="domcontentloaded")
    status("无法确认账号")
    assert page.input_value(BODY) == "" and not page.evaluate("BerryDetect.extractDiaryText()")
    denied = False
    offline = True
    page.reload(wait_until="domcontentloaded")
    status("无法确认账号")
    assert page.input_value(BODY) == ""
    offline = False
    open_diary()
    assert page.input_value(BODY) == "another tab"
    passed("stale tab, edit link, explicit auth denial and offline cache invalidation")

    # Page stays on the old JS context until the storage event arrives. Guard this gap too.
    blocked = page.evaluate("""async () => {
        localStorage.setItem('token', 'B');
        const before = BerryDetect.extractDiaryText();
        const result = await api('/diary', 'POST', {content:'private-A'});
        return !before && !result.success;
    }""")
    assert blocked
    assert len(saves) == count
    assert not wrong_owner, wrong_owner
    open_diary()
    assert page.evaluate("api('/diary?diaryId=99', 'DELETE')")["data"]
    assert page.evaluate(detail)["data"] is None
    passed("lost response, reload, retry, read, switch, owner-only delete")
    for text in ["one entry", "one entry and another"]:
        page.evaluate("text => testAnalysis(text, 'pause')", text)
    buttons = page.locator(".madeline-row button[aria-pressed]:not([data-reason])")
    assert buttons.count() == 4, (streams, errors, buttons.count())
    for index, value in [(1, "👎"), (0, "👍")]:
        buttons.nth(index).evaluate("button => button.click()")
        page.locator(".madeline-row button[aria-pressed=true]").filter(has_text=value).first.wait_for(state="attached")
        assert votes[-1] == ("B", {"sessionId":"s", "replyId":streams[-2], "feedback":value})
    passed("two streamed replies, original reply id above JS safe integer, revote")
    page.evaluate("() => testOpenChat()")
    page.locator("[data-reason=too_long]").first.click()
    page.wait_for_function("() => document.querySelector('#companionPreference').value === 'short_today'")
    assert votes[-1] == ("B", {"sessionId":"s", "replyId":streams[-2], "feedback":"👎", "reason":"too_long"})
    page.locator("#companionPreference").select_option("listen_always")
    page.evaluate("() => testAnalysis('listen test new text', 'pause')")
    assert styles[-1] == "listen", styles
    page.locator("#companionPreference").select_option("short_today")
    page.evaluate("() => testAnalysis('short test new text', 'pause')")
    assert styles[-1] == "short", styles
    page.evaluate("""() => {
        const key = 'diaryPreference:v1:200';
        const saved = JSON.parse(localStorage.getItem(key));
        saved.day = 'Mon Jan 01 2001';
        localStorage.setItem(key, JSON.stringify(saved));
        window.dispatchEvent(new Event('focus'));
    }""")
    assert page.locator("#companionPreference").input_value() == "listen_always"
    page.locator("#companionPreference").select_option("short_today")
    page.locator("#companionPreference").select_option("listen_once")
    page.evaluate("() => testAnalysis('one time listening test', 'pause')")
    assert styles[-1] == "listen"
    assert page.locator("#companionPreference").input_value() == "short_today"
    passed("single listen response restores the previous short preference")
    page.locator("#pauseCompanionChat").click()
    page.wait_for_function("() => document.querySelector('#pauseCompanion').getAttribute('aria-pressed') === 'true'")
    count_streams = len(streams)
    page.evaluate("() => testAnalysis('paused draft text', 'pause')")
    assert len(streams) == count_streams
    page.reload(wait_until="domcontentloaded")
    page.wait_for_function("() => document.querySelector('#pauseCompanion').getAttribute('aria-pressed') === 'true'")
    page.evaluate("() => testAnalysis('paused after reload', 'pause')")
    assert len(streams) == count_streams
    page.locator("#bookCover").evaluate("el => el.click()")
    page.wait_for_selector("#contentInput:visible")
    auto_calls.clear()
    fill(BODY, "Paused writing should not send an automatic request.")
    save()
    status("已同步")
    assert saves[-1][1]["pauseCompanion"] is True
    assert "Paused writing" in saves[-1][1]["content"]
    page.wait_for_timeout(700)
    assert not auto_calls, auto_calls
    page.locator("#pauseCompanion").click()
    page.evaluate("() => testAnalysis('resumed response', 'pause')")
    assert len(streams) == count_streams + 1
    assert styles[-1] == "short"
    passed("paused typing and save: zero automatic calls, sync and resume work")
    # Hold the reply until pause has cancelled the in-flight browser request.
    page.evaluate(r"""() => {
        const original = window.fetch;
        window.fetch = (url, options) => {
            if (!String(url).endsWith('/diary/companion/stream')) return original(url, options);
            return new Promise(resolve => {
                window.releaseLate = () => resolve(new Response('event: delta\ndata: late-message\n\n'));
                window.inFlight = options.signal;
            });
        };
        window.pendingReply = testAnalysis('in flight request', 'pause');
    }""")
    page.wait_for_function("() => !!window.releaseLate")
    auto_calls.clear()
    page.locator("#pauseCompanion").click()
    assert page.evaluate("() => window.inFlight.aborted")
    page.evaluate("async () => { releaseLate(); await pendingReply; }")
    assert not auto_calls, auto_calls
    assert "late-message" not in page.locator("body").text_content()
    passed("pause cancels in-flight response and blocks fallback")
    login("A")
    page.wait_for_timeout(1500)
    open_diary()
    assert page.locator("#companionPreference").input_value() == "default"
    assert page.locator("#pauseCompanion").get_attribute("aria-pressed") == "false"
    passed("reason feedback, expiry restores long-term preference and account isolation")
    assert not errors, errors
    ctx.close()


if __name__ == "__main__":
    with sync_playwright() as pw:
        with pw.chromium.launch() as browser:
            run(browser)
