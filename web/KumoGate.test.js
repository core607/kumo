import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { mount } from "./console.js";

const base = new URL("/tools/kumo/", document.location.href).href;
const api = base + "api/kumo", auth = api + "/auth/";
const actor = { username: "tester", name: "测试员", permissions: ["*"] };
const json = (value, status = 200) => Response.json(value, { status });
const settle = () => vi.advanceTimersByTimeAsync(0);
let root, release, channel;
const $ = selector => root.querySelector(selector);

beforeEach(() => {
  vi.useFakeTimers();
  vi.stubGlobal("fetch", vi.fn(async () => json({ agents: [], runs: [] })));
  vi.stubGlobal("BroadcastChannel", class {
    constructor() { channel = this; }
    postMessage = vi.fn();
    close = vi.fn();
  });
});
afterEach(() => {
  release();
  document.body.replaceChildren();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

async function open(embedded = true) {
  const slot = document.body.appendChild(document.createElement("div"));
  release = mount(slot, { base, embedded });
  root = slot.shadowRoot;
  $("link").dispatchEvent(new Event("load"));
  await settle();
}
async function click(label) {
  const button = [...root.querySelectorAll("button")].find(el =>
    el.textContent.trim() === label || el.getAttribute("aria-label") === label);
  button.click();
  await settle();
}
function posted(index, path, body) {
  const [url, options] = fetch.mock.calls[index];
  expect(url).toBe(auth + path);
  expect(options).toMatchObject({ method: "POST", headers: { "Content-Type": "application/json" } });
  expect(JSON.parse(options.body)).toEqual(body);
}

test.each([true, false])("both entries wait for a valid session before loading data (embedded=%s)", async embedded => {
  fetch.mockResolvedValueOnce(new Response(null, { status: 401 }))
    .mockResolvedValueOnce(json({ error: "用户名或密码错误" }, 401))
    .mockResolvedValueOnce(json(actor));
  await open(embedded);
  expect(fetch.mock.calls[0][0]).toBe(auth + "session");
  expect($(".console")).toBeNull();
  await vi.advanceTimersByTimeAsync(30000);
  expect(fetch).toHaveBeenCalledTimes(1);
  const credentials = { username: actor.username, password: " demo only " };
  $("[name=username]").value = actor.username;
  $("[name=password]").value = credentials.password;
  await click("显示密码");
  expect($("[name=password]").type).toBe("text");
  await click("隐藏密码");
  await click("登录");
  posted(1, "login", credentials);
  expect($("[role=alert]").textContent).toBe("用户名或密码错误");
  expect($(".console")).toBeNull();
  expect($("[name=password]").value).toBe("");
  $("[name=password]").value = credentials.password;
  await click("登录");
  posted(2, "login", credentials);
  expect(fetch.mock.calls[3][0]).toBe(api);
  expect($(".console").classList.contains("embedded")).toBe(embedded);
  expect($(".profile").textContent).toContain(actor.name);
  expect($("[name=password]")).toBeNull();
  expect(channel.postMessage).toHaveBeenCalledWith("changed");
});

test("an invalid session reply never starts a console and checking again is safe", async () => {
  fetch.mockResolvedValueOnce(json({ username: "tester" }))
    .mockResolvedValueOnce(new Response(null, { status: 401 }));
  await open();
  expect(fetch).toHaveBeenCalledTimes(1);
  expect($(".console")).toBeNull();
  await click("重新检查登录状态");
  expect(fetch.mock.calls[1][0]).toBe(auth + "session");
  expect($("[name=password]")).not.toBeNull();
});

test("restoring a cached page checks the session and ignores the previous request's late reply", async () => {
  let complete;
  fetch.mockImplementationOnce(() => new Promise(resolve => { complete = resolve; }))
    .mockResolvedValueOnce(new Response(null, { status: 401 }));
  await open();
  window.dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true }));
  await settle();
  complete(json(actor));
  await settle();
  expect(fetch).toHaveBeenCalledTimes(2);
  expect(fetch.mock.calls[0][1].signal.aborted).toBe(true);
  expect($(".console")).toBeNull();
  expect($("[name=password]")).not.toBeNull();
});

test("an expired snapshot discards the console and stops its timer even with a non-JSON 401", async () => {
  fetch.mockResolvedValueOnce(json(actor));
  await open();
  expect($(".console")).not.toBeNull();
  fetch.mockResolvedValueOnce(new Response(null, { status: 401 }));
  await vi.advanceTimersByTimeAsync(45000);
  expect(fetch).toHaveBeenCalledTimes(3);
  expect(root.textContent).toContain("登录已过期");
  expect(root.textContent).not.toContain(actor.name);
  expect($(".console")).toBeNull();
});

test("a password change checks confirmation, handles rejection and requires a fresh login", async () => {
  fetch.mockResolvedValueOnce(json(actor));
  await open();
  await click("账号菜单");
  const dialog = $("dialog[aria-labelledby=k-password]");
  dialog.showModal = () => { dialog.open = true; };
  await click("修改密码");
  expect(dialog.open).toBe(true);
  const update = { currentPassword: "old test", newPassword: "new test" };
  $("[name=currentPassword]").value = update.currentPassword;
  $("[name=newPassword]").value = update.newPassword;
  $("[name=confirmPassword]").value = "different";
  await click("确认修改");
  expect(fetch).toHaveBeenCalledTimes(2);
  expect(dialog.textContent).toContain("不一致");
  $("[name=confirmPassword]").value = update.newPassword;
  fetch.mockResolvedValueOnce(json({ error: "当前密码错误" }, 400)).mockResolvedValueOnce(json({ ok: true }));
  await click("确认修改");
  expect(dialog.textContent).toContain("当前密码错误");
  await click("确认修改");
  posted(3, "password", update);
  expect(root.textContent).toContain("密码已修改");
  expect($(".console")).toBeNull();
  expect($("[name=password]").value).toBe("");
});

test("logout hides previous data even when the response is lost and offers an explicit retry", async () => {
  fetch.mockResolvedValueOnce(json(actor));
  await open();
  await click("账号菜单");
  fetch.mockRejectedValueOnce(new Error("connection lost")).mockResolvedValueOnce(json({ ok: true }));
  await click("退出登录");
  posted(2, "logout", {});
  expect($(".console")).toBeNull();
  expect($("[role=alert]")).not.toBeNull();
  await click("重试退出");
  posted(3, "logout", {});
  expect(root.textContent).toContain("已退出登录");
});

test("leaving Demo during logout cannot restore the previous session on immediate re-entry", async () => {
  fetch.mockResolvedValueOnce(json(actor));
  await open();
  await click("账号菜单");
  let done;
  fetch.mockImplementationOnce(() => new Promise(resolve => { done = resolve; }));
  await click("退出登录");
  release();
  expect(fetch.mock.calls[2][1].signal.aborted).toBe(false);
  fetch.mockResolvedValueOnce(new Response(null, { status: 401 }));
  await open();
  expect(fetch).toHaveBeenCalledTimes(3);
  done(json({ ok: true }));
  await settle();
  expect($(".console")).toBeNull();
  expect($("[name=password]")).not.toBeNull();
});

test("a change in another tab requires a fresh session and release aborts the pending check", async () => {
  fetch.mockResolvedValueOnce(json(actor));
  await open();
  fetch.mockImplementationOnce(() => new Promise(() => {}));
  channel.onmessage();
  await settle();
  expect($(".console")).toBeNull();
  expect(fetch.mock.calls[2][0]).toBe(auth + "session");
  release();
  expect(fetch.mock.calls[2][1].signal.aborted).toBe(true);
  expect(channel.close).toHaveBeenCalledOnce();
});
