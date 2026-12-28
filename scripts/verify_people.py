"""Verify console login and scoped navigation in a dedicated Chrome test context."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

from verify_handoff import server


def verify(browser, command, root):
    with server(command, root) as demo:
        demo.run("draft", 0)
        base = f"http://127.0.0.1:{demo.port}/"
        page = browser.new_page(service_workers="block")
        other = browser.new_page(service_workers="block")
        for tab in [page, other]:
            tab.route("**/*", lambda route: route.continue_() if route.request.url.startswith(base) else route.abort())
        try:
            page.goto(base)
            page.get_by_role("link", name="管理后台").click()
            page.locator("[name=username]").fill("admin")
            page.locator("[name=password]").fill((root / "admin-initial-password").read_text().strip())
            page.get_by_role("button", name="登录", exact=True).click()
            page.get_by_role("table", name="最近任务").get_by_role("button", name="订单导出").click()
            expect(page.get_by_role("group", name="任务详情")).to_be_visible()
            dialog = page.locator("dialog[open]")
            page.locator("[data-page=roles]").click()
            page.get_by_role("button", name="新增角色").click()
            dialog.locator("[name=name]").fill("值班观察员")
            dialog.locator('[name="agents.view"]').check()
            dialog.get_by_role("button", name="保存").click()
            expect(page.locator("tbody")).to_contain_text("值班观察员")
            page.locator("[data-page=users]").click()
            page.get_by_role("button", name="新增用户").click()
            dialog.locator("[name=username]").fill("observer")
            dialog.locator("[name=name]").fill("观察员")
            dialog.locator("[name=role]").select_option(label="值班观察员")
            password = secrets.token_urlsafe()
            dialog.locator("[name=password]").fill(password)
            dialog.get_by_role("button", name="保存").click()
            user = page.locator("tbody tr", has_text="observer")
            expect(user).to_be_visible()
            other.goto(base)
            other.evaluate("""async () => {
                const { mount } = await import("./console.js");
                mount(document.body.appendChild(document.createElement("section")));
            }""")
            other.locator("[name=username]").fill("observer")
            other.locator("[name=password]").fill(password)
            other.get_by_role("button", name="登录", exact=True).click()
            console = other.locator(".console")
            expect(console.locator("nav [data-page]")).to_have_count(1)
            expect(console.locator("[data-page=agents]")).to_be_visible()
            expect(console.locator("tbody")).to_contain_text("需求分析")
            expect(console.locator("#k-new")).to_have_count(0)
            expect(console.get_by_role("button", name="编辑", exact=True)).to_have_count(0)
            user.get_by_role("button", name="停用", exact=True).click()
            dialog.get_by_role("button", name="确认停用").click()
            expect(user).to_contain_text("已停用")
            console.get_by_role("button", name="刷新", exact=True).click()
            expect(other.locator("[name=username]")).to_be_visible()
            expect(console).to_have_count(0)
            page.locator("[data-page=audit]").click()
            page.locator('[name=action]').select_option(label="停用")
            page.get_by_role("button", name="查询", exact=True).click()
            row = page.locator("tbody tr", has_text="停用").first
            expect(row).to_contain_text("observer")
            expect(row).to_contain_text("admin")
            row.get_by_role("button", name="详情").click()
            expect(page.locator(".diff")).to_contain_text("启用")
            page.get_by_role("button", name="账号菜单").click()
            page.get_by_role("button", name="退出登录").click()
            expect(page.locator("[name=username]")).to_be_visible()
        finally:
            page.close()
            other.close()
    print("PASS: administrator created a scoped role, independent embedded session, revocation and logout")


if __name__ == "__main__":
    for name in list(os.environ):
        if name.startswith("KUMO_"):
            del os.environ[name]
    expect.set_options(timeout=10000)
    with TemporaryDirectory() as folder, sync_playwright() as playwright:
        chrome = playwright.chromium.launch(channel="chrome", headless=True)
        try:
            verify(chrome, sys.argv[1:], Path(folder))
        finally:
            chrome.close()
