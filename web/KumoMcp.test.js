import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp } from "vue";
import KumoMcp from "./KumoMcp.vue";

const $ = selector => document.querySelector(selector);
const settle = () => vi.advanceTimersByTimeAsync(0);
const tools = [{ name: "read", description: "读取" }, { name: "write", description: "<img src=x>" }];
const service = { id: "m0123456789ab", version: 1, name: "目录", url: "https://example.org/mcp",
  hasToken: true, enabled: true, allowed: ["read"], tools };
let app, request;
async function mount(items = [], can = () => true) {
  request = vi.fn().mockResolvedValueOnce({ items });
  app = createApp(KumoMcp, { request, can });
  app.mount("#app");
  await settle();
}
async function click(label) {
  await settle();
  [...document.querySelectorAll("button")].find(el => el.textContent.trim() === label).click();
  await settle();
}
function fill(name, value) {
  const el = $("[name=" + name + "]");
  el.value = value;
  el.dispatchEvent(new Event("input"));
}
beforeEach(() => {
  document.body.innerHTML = '<div id="app"></div>';
  vi.useFakeTimers();
});
afterEach(() => { app.unmount(); vi.useRealTimers(); });

test("discovery grants nothing until explicitly selected", async () => {
  await mount();
  await click("新增 MCP 服务");
  fill("name", service.name);
  fill("url", service.url);
  fill("token", "synthetic");
  request.mockResolvedValueOnce({ tools }).mockResolvedValueOnce({ items: [service] });
  await click("测试连接并发现工具");
  expect(request.mock.calls[1][0]).toBe("/mcp/test");
  expect($("img, input[name=allowed]:checked")).toBeNull();
  $("input[name=allowed]").click();
  await click("保存服务");
  expect(request.mock.calls[2][1]).toMatchObject({ allowed: ["read"], version: 0, action: "save" });
  expect($("tbody").textContent).not.toContain("synthetic");
});

test("changing the endpoint clears the credential and old tool grants", async () => {
  await mount([service]);
  await click("编辑");
  expect($("[name=token]").value).toBe("");
  fill("token", "temporary");
  fill("url", "https://other.invalid/mcp");
  await settle();
  expect($("[name=token]").value).toBe("");
  expect($("[name=allowed]")).toBeNull();
});

test("readers have no mutation controls", async () => {
  await mount([service], key => key === "mcp.view");
  expect($("tbody").textContent).toContain("read");
  expect($("button")).toBeNull();
});
