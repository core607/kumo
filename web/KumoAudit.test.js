import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp } from "vue";
import KumoAudit from "./KumoAudit.vue";

const item = { actor: "tester", module: "配置", action: "发布", target: "writer", time: "2026-10-18T08:00:00Z",
  status: 200, before: { version: "1", enabled: "true" }, after: { version: "2", enabled: "true", promptChanged: "true" } };
const result = { items: [item], total: 22, page: 1, pageSize: 20, snapshot: 22, modules: ["配置"], actions: ["发布"] };
const $ = selector => document.querySelector(selector);
const settle = () => vi.advanceTimersByTimeAsync(0);
let app, audit, request;
async function click(label) {
  [...document.querySelectorAll("button")].find(button => button.textContent.trim() === label).click();
  await settle();
}
beforeEach(async () => {
  vi.useFakeTimers();
  request = vi.fn().mockResolvedValue(result);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(KumoAudit, { request });
  audit = app.mount("#root");
  await settle();
});
afterEach(() => {
  app.unmount();
  vi.useRealTimers();
});

test("local day filters and snapshot pagination use only the read endpoint", async () => {
  const values = { actor: "test", module: "配置", action: "发布", from: "2026-10-17", to: "2026-10-18" };
  for (const [key, value] of Object.entries(values)) {
    const input = $("[name=" + key + "]");
    input.value = value;
    input.dispatchEvent(new Event(input.tagName === "SELECT" ? "change" : "input"));
  }
  await click("查询");
  const filters = { ...values, page: 1, from: new Date(2026, 9, 17).toISOString(), to: new Date(2026, 9, 19).toISOString() };
  expect(request.mock.calls[1][1]).toEqual(filters);
  await click("详情");
  expect($(".diff").textContent).toContain("版本12");
  expect($(".diff").textContent).toContain("提示词修改");
  expect($(".diff").textContent).not.toContain("启用");
  request.mockResolvedValueOnce({ ...result, page: 2, items: [{ ...item, status: 403 }] });
  await click("下一页");
  expect(request.mock.calls[2][1]).toEqual({ ...filters, page: 2, snapshot: 22 });
  expect($(".diff")).toBeNull();
  expect($(".red").textContent).toContain("403");
  await audit.reload();
  expect(request.mock.calls[3][1]).toEqual(filters);
  expect(request.mock.calls.every(([path]) => path === "/audit/search")).toBe(true);
});

test("a late response cannot replace newer results and failures leave no stale rows", async () => {
  let finish;
  request.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  const stale = audit.reload();
  request.mockResolvedValueOnce({ ...result, items: [], total: 0 });
  await click("重置");
  finish(result);
  await stale;
  expect(request.mock.calls[1][2].aborted).toBe(true);
  expect($(".empty")).not.toBeNull();
  request.mockRejectedValueOnce(new Error("无权查询"));
  await audit.reload();
  expect($("[role=alert]").textContent).toContain("无权查询");
  expect($("tbody")).toBeNull();
  await click("重新加载");
  expect($("tbody").textContent).toContain("writer");
});

test("quota changes identify the system and preserve zero", async () => {
  const key = "allocation:电商工作台 (commerce)";
  request.mockResolvedValueOnce({ ...result, items: [{ ...item, before: { [key]: "1" }, after: { [key]: "0" } }] });
  await audit.reload();
  await click("详情");
  expect($(".diff").textContent).toContain("固定额度 · 电商工作台 (commerce)10");
});
