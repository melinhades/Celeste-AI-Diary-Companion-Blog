from pathlib import Path
import time
from playwright.sync_api import sync_playwright

def run():
    html = Path(__file__).with_name("local.html").resolve()
    assert html.exists(), "Run build.py first"
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(html.as_uri())
        page.wait_for_selector("#grid button")
        assert page.locator("#category option").count() >= 24
        first = page.locator("#grid button").first.inner_text()
        page.locator("#next").click()
        assert page.locator("#grid button").first.inner_text() != first
        page.locator("#search").fill("FileSelect/cardShine000")
        page.wait_for_selector("#grid button")
        page.locator("#grid button").first.click()
        assert "cardShine000" in page.locator("#path").inner_text()
        page.locator("#fps").fill("8")
        initial = page.locator("#path").inner_text()
        page.locator("#play").click()
        page.wait_for_function("(initial) => document.querySelector('#path').textContent !== initial", arg=initial)
        page.locator("#play").click()
        paused = page.locator("#path").inner_text()
        page.wait_for_timeout(350)
        assert page.locator("#path").inner_text() == paused
        page.wait_for_selector("#preview img")
        page.locator("#search").fill("")
        page.locator("#category").select_option("FileSelect")
        page.locator("#filter").select_option("sequence")
        assert page.locator("#grid button").count() > 0
        page.locator("#filter").select_option("duplicate")
        page.locator("#filter").select_option("all")
        page.locator("#page").select_option("diary.html")
        page.locator("#category").select_option("")
        page.locator("#search").fill("Journal/page.png")
        page.locator("#filter").select_option("direct")
        page.wait_for_selector("#grid button")
        page.locator("#grid button").first.click()
        refs = page.locator("#refs").inner_text()
        assert "js/diary.js" in refs and "diary.html" in refs, refs
        page.locator("#page").select_option("")
        page.locator("#filter").select_option("all")
        page.locator("#search").fill("Gui/menu/options.png")
        page.locator("#grid button").first.click()
        assert "前缀 · js/" not in page.locator("#refs").inner_text()
        page.locator("#filter").select_option("all")
        page.wait_for_selector("#grid button")
        page.set_viewport_size({"width": 375, "height": 760})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert not errors, errors
        browser.close()
    print("PASS atlas browser regression")

if __name__ == "__main__":
    run()
