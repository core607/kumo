"""Exercise the local review page in a disposable Chrome profile and case directories."""

from pathlib import Path
import sys
import tempfile
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from verify_handoff import REVIEW, check, server
from verify_people import verify as verify_console


def ready(page, label):
    button = page.locator("#next")
    expect(button).to_have_text(label)
    expect(button).to_be_enabled()
    return button


def open_review(context, demo):
    page = context.new_page()
    page.goto(f"http://127.0.0.1:{demo.port}/")
    return page


def hold_enter(page, action, following):
    ready(page, action).focus()
    before = page.evaluate("window.heldEvents")
    page.keyboard.down("Enter")
    try:
        expect(ready(page, following)).to_be_focused()
        for _ in range(5):
            page.keyboard.down("Enter")
    finally:
        page.keyboard.up("Enter")
    check(page.evaluate("window.heldEvents") == before + 5, "Chrome did not deliver repeated Enter to #next")
    ready(page, following)


def keyboard(context, command, root):
    with server(command, root / "keyboard") as demo:
        page = open_review(context, demo)
        page.evaluate("""() => {
            window.heldEvents = 0;
            document.addEventListener('keydown', event => {
                if (event.target.id === 'next' && event.key === 'Enter' && event.repeat && event.isTrusted)
                    window.heldEvents++;
            }, true);
        }""")
        writes = []

        def record(request):
            if request.method == "POST":
                writes.append(parse_qs(request.post_data or "").get("action", [None])[0])

        page.on("request", record)
        for label in ("起草需求", "发起追问", "退回修改"):
            ready(page, label).click()
        hold_enter(page, "生成修订稿", "批准 v2")
        pending = demo.request()
        check((pending["version"], pending["approved"], len(pending["runs"])) == (2, 0, 3),
              "Held revision key crossed the approval boundary")
        check(writes == ["draft", "ask", "return", "revise"], "Unexpected write before approval")
        hold_enter(page, "批准 v2", "生成技术设计")
        approved = demo.request()
        check(approved["approved"] == 2 and approved["runs"] == pending["runs"], "Approval dispatched work")
        check(writes[4:] == ["approve"], "Unexpected write during approval")
        page.keyboard.press("Enter")
        ready(page, "查看技术设计")
        check(writes[5:] == ["design"] and len(demo.request()["runs"]) == 4, "Expected one design")
        page.close()
    print("PASS #20: repeating Enter stopped at each decision, six writes and four runs")


def stale_tab(context, command, root):
    with server(command, root / "a") as first:
        first.run("draft", 0)
        first.request(REVIEW, "return", 1)
        first.run("revise", 1)
        old = open_review(context, first)
        ready(old, "批准 v2")
        original = first.request()
    with server(command, root / "b", port=first.port) as second:
        current = open_review(context, second)
        for label in ("起草需求", "发起追问", "退回修改", "生成修订稿"):
            ready(current, label).click()
        ready(current, "批准 v2")
        pending = second.request()
        check(original["caseId"] != pending["caseId"] and original["drafts"] == pending["drafts"],
              "Expected two cases with identical draft versions")
        old.bring_to_front()
        with old.expect_response(lambda response: response.request.method == "POST") as reply:
            ready(old, "批准 v2").click()
        check(reply.value.status == 409, "Stale approval did not conflict")
        expect(old.locator("#error")).to_contain_text("刷新")
        check(second.request() == pending, "Stale approval changed the second case")
        old.locator("#refresh").click()
        ready(old, "批准 v2").click()
        ready(old, "生成技术设计")
        check(second.request()["approved"] == 2, "Refreshed case could not be approved")
        old.close()
        current.close()
    print("PASS #21: same port and v2, stale tab rejected, explicit refresh allowed approval")


def interrupted(context, command, root):
    data = root / "interrupted"
    with server(command, data, kill=True) as demo:
        draft = demo.run("draft", 0)
        ask = demo.request("/runs", "ask", 1, 202)
    with server(command, data) as recovered:
        state = recovered.request()
        failed = state["runs"][-1]
        check(state["version"] == 1 and state["drafts"][0]["text"] == draft["output"], "Lost v1")
        check(ask["status"] == "running" and failed["id"] == ask["id"]
              and failed["status"] == "failed" and not failed["finishedAt"], "Expected interrupted question")
        check(recovered.request("/runs", "ask", 1) == failed, "Replayed question started new work")
        page = open_review(context, recovered)
        ready(page, "退回修改")
        recovered.request(REVIEW, "return", 1)
        page.reload()
        for label in ("生成修订稿", "批准 v2", "生成技术设计"):
            ready(page, label).click()
        ready(page, "查看技术设计")
        expect(page.locator("#caption")).to_have_text("交接完成")
        expect(page.locator("#runs .failed-run")).to_have_count(1)
        runs = recovered.request()["runs"]
        check(len(runs) == 4 and runs[1] == failed and runs[-1]["status"] == "succeeded",
              "Design failed or recovery replaced the interrupted attempt")
        page.close()
    print("PASS #22: server killed during question, v1 preserved, failure retained after design")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("Usage: python scripts/verify_review.py SERVER [ARG ...]")
    expect.set_options(timeout=15000)
    with tempfile.TemporaryDirectory() as temp, sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome", headless=True)
        context = browser.new_context(service_workers="block")
        try:
            context.route("**/*", lambda route: route.continue_()
                          if urlsplit(route.request.url).hostname == "127.0.0.1" else route.abort())
            for scenario in (keyboard, stale_tab, interrupted):
                scenario(context, sys.argv[1:], Path(temp))
            verify_console(browser, sys.argv[1:], Path(temp) / "console")
        finally:
            context.close()
            browser.close()
