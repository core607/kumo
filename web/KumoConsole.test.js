import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp } from "vue";
import KumoConsole from "./KumoConsole.vue";

const base = "https://example.org/tools/kumo/";
const $ = selector => document.querySelector(selector);
const settle = () => vi.advanceTimersByTimeAsync(0);
async function click(label) {
  const button = [...document.querySelectorAll("button")].find(el => el.textContent.trim() === label);
  expect(button.disabled).toBe(false);
  button.click();
  await settle();
}
let app, snapshot, run, posts, modules;
async function mount(permissions = ["*"], embedded = false, debug = true) {
  app?.unmount();
  window.history.replaceState({}, "", debug ? "/admin/?debug" : "/admin/");
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(KumoConsole, { base, embedded, identity: { username: "reviewer", permissions } });
  app.mount("#root");
  await settle();
}
beforeEach(async () => {
  vi.useFakeTimers();
  run = { id: "run", caseId: "case", sessionId: "s", agentId: "writer", status: "succeeded", action: "invoke" };
  snapshot = { localDebug: true, instanceId: "test-boot", maxTimeoutSeconds: 75, provider: "codebuddy", agents: [{ id: "writer", name: "编辑", environment: "default", enabled: true, version: 2 }],
    environments: [{ id: "default", name: "常规", timeoutSeconds: 30, version: 4 }], runs: [run] };
  posts = [];
  const model = { name: "基础模型", version: 2, enabled: true, modelId: "basic", id: "basic", url: "https://example.org/" };
  modules = {
    models: { items: [model,{ ...model, name: "高级模型", id: "advanced" }], defaultModel: "basic" },
    engines: { items: [] }, clusters: { clusters: [] }, systems: { systems: [] },
    bindings: { systems: [], bindings: [] }, "execution-environments": { environments: [], applications: [], clusters: [], localAvailable: true },
    skills: { revision: 5, items: [{ ...skill, enabled: true, source: "console" }] },
    mcp: { items: [{ id: "docs", version: 2, name: "资料库", allowed: [tool], enabled: true }] },
  };
  HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  HTMLDialogElement.prototype.close = function () { this.open = false; };
  vi.stubGlobal("fetch", vi.fn(async (url, options) => {
    expect(url.startsWith(base + "api/kumo")).toBe(true);
    if (url.endsWith("/sessions/search")) return Response.json({ items: [run], total: 1, pageSize: 10, page: 1 });
    const page = url.split("/").at(-1);
    if (!options.body && modules[page]) return Response.json(modules[page]);
    if (options.body) {
      posts.push(JSON.parse(options.body));
      if (modules[page]) return Response.json(modules[page]);
      if (url.endsWith("/runs") && posts.length === 1) throw new Error("连接中断");
      return Response.json(run);
    }
    if (url.endsWith("/access")) return Response.json({ applications: [] });
    if (url.endsWith("/agents/writer")) return Response.json({ versions: snapshot.agents });
    return Response.json(url.endsWith("/case/run") ? { ...run, output: "<b>历史结果</b>" } : snapshot);
  }));
  await mount();
});
afterEach(() => {
  app?.unmount();
  delete HTMLDialogElement.prototype.showModal;
  delete HTMLDialogElement.prototype.close;
  window.history.replaceState({}, "", "/");
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test("continuing a session pins the shown versions and retries only the original command", async () => {
  await click("调试与试运行");
  await click("查看会话");
  await click("继续会话");
  snapshot.agents[0].version++;
  snapshot.environments[0].version++;
  await vi.advanceTimersByTimeAsync(15100);
  expect($("dialog[open]").textContent).toContain("外部模型");
  $("textarea").value = "下一轮";
  $("textarea").dispatchEvent(new Event("input"));
  await settle();
  expect(posts).toEqual([]);
  await click("确认发送");
  await click("重试原请求");
  expect(posts[0]).toEqual({ requestId: expect.any(String), instanceId: "test-boot", agentId: "writer", agentVersion: 2,
    environmentVersion: 4, sessionId: "s", instruction: "下一轮" });
  expect(posts[1]).toEqual(posts[0]);
  expect($(".run-page").textContent).toContain("<b>历史结果</b>");
});

test("timeouts have their own filter without changing failed run status", async () => {
  run.status = "failed";
  run.diagnostic = { code: "timeout", stage: "execution", message: "执行超时", retryable: true };
  snapshot.runs.push({ ...run, id: "other", diagnostic: undefined });
  await vi.advanceTimersByTimeAsync(15100);
  if (!$(".run-list")) await click("任务管理");
  $("[data-page=history]").click();
  await settle();
  const select = $("#k-filter");
  select.value = "timeout";
  select.dispatchEvent(new Event("change"));
  await settle();
  expect(document.querySelectorAll("tbody tr")).toHaveLength(1);
  expect($("tbody .badge").textContent).toBe("超时");
  $("[data-run=run]").click();
  await settle();
  expect($(".run-page").textContent).toContain("任务执行 · timeout");
  expect($(".run-page").textContent).toContain("执行超时");
  expect($(".run-page").textContent).toContain("可重试");
});

test("cancellation needs confirmation and unmount stops polling", async () => {
  run.status = "running";
  await vi.advanceTimersByTimeAsync(15100);
  await click("任务管理");
  $("[data-run=run]").click();
  await settle();
  await click("取消任务");
  expect(posts).toEqual([]);
  await click("确认取消");
  expect(posts).toEqual([{ id: run.id, caseId: run.caseId }]);
  app.unmount();
  app = null;
  const calls = fetch.mock.calls.length;
  await vi.advanceTimersByTimeAsync(30000);
  expect(fetch).toHaveBeenCalledTimes(calls);
});

test("overview separates unfinished work and drills into actual end dates and reported usage", async () => {
  const now = Date.now();
  const iso = offset => new Date(now - offset * 86400000).toISOString();
  const finished = (id, status, days, usage) => ({ ...run, id, status, startedAt: iso(days + 1), finishedAt: iso(days), usage });
  snapshot.runs = [finished("full", "succeeded", 0, { inputTokens: 12, outputTokens: 10 }),
    finished("old", "failed", 8), finished("missing", "cancelled", 0), finished("reclaim", "cleanup_pending", 1),
    finished("zero", "succeeded", 0, { inputTokens: 0, outputTokens: 0 }), { ...run, id: "working", status: "running" }];
  await vi.advanceTimersByTimeAsync(15100);
  const ids = () => [...document.querySelectorAll("tbody [data-run]")].map(el => el.dataset.run);
  expect($("[data-metric=runs] strong").textContent).toBe("1");
  expect($("[data-metric=abnormal] strong").textContent).toBe("2");
  expect($("[data-metric=metered] strong").textContent).toBe("22");
  $("[data-day]:last-child").click();
  await settle();
  expect(ids().sort()).toEqual(["full", "missing", "zero"]);
  $(".date").click();
  await settle();
  expect(ids()).toHaveLength(5);
  await click("运行概览");
  $("[data-metric=metered]").click();
  await settle();
  expect(ids().sort()).toEqual(["full", "zero"]);
  await click("运行概览");
  $("[data-metric=abnormal]").click();
  await settle();
  expect(ids().sort()).toEqual(["old", "reclaim"]);
  expect(posts).toEqual([]);
});

test("the overview plots seven local days and links terminal outcomes to the corresponding runs", async () => {
  vi.setSystemTime(new Date(2026, 11, 27, 12));
  const ended = (id, status, date) => ({ ...run, id, status, finishedAt: new Date(2026, 11, date, 9).toISOString() });
  snapshot.runs = [
    ended("a", "succeeded", 21), ended("b", "succeeded", 20), ended("c", "cancelled", 27),
    ended("d", "failed", 27), { ...run, status: "cancelling" }, { ...run, id: "q", status: "queued" },
  ];
  await vi.advanceTimersByTimeAsync(15100);
  expect($("header").textContent).not.toContain("试运行");
  expect($("[data-metric=runs] strong").textContent).toBe("1");
  expect($("[data-metric=queue] strong").textContent).toBe("1");
  expect($(".ring strong").textContent).toBe("4");
  expect([...document.querySelectorAll(".outcome span:last-child")].map(s => s.textContent)).toEqual(["(50%)", "(25%)", "(25%)"]);
  expect($(".bars polyline").getAttribute("points").split(" ")).toHaveLength(7);
  expect($(".bars [data-day='2026-12-21'] span").textContent).toBe("1");
  expect($(".bars [data-day='2026-12-27']").getAttribute("aria-label")).toContain("结束 2 个任务，异常 1 个");
  expect($(".bars .peak").textContent).toBe("2");
  $(".outcome:last-child").click();
  await settle();
  expect($("#k-filter").value).toBe("cancelled");
  expect(document.querySelectorAll("tbody tr")).toHaveLength(1);
  expect($("tbody button").dataset.run).toBe("c");
});

test("recent work uses safe business labels, keeps unfinished rows and opens the selected run", async () => {
  const uuid = "fca32277-608b-45fb-9333-d672dbce453b";
  const time = n => new Date(Date.now() - n * 1000).toISOString();
  Object.assign(run, { businessTitle: "库存预警", agentVersion: 2, startedAt: time(2), finishedAt: time(1) });
  snapshot.runs = [
    { ...run, id: "old", businessTitle: "已过期", startedAt: time(60) },
    { ...run, id: uuid, businessTitle: "", requirementId: uuid, startedAt: time(9) },
    { ...run, id: "direct", businessTitle: null, startedAt: time(7), instruction: "私有指令" },
    { ...run, id: "working", businessTitle: null, requirementId: "PO-42", startedAt: time(5), finishedAt: null, status: "running" },
    run, { ...run, id: "pending", businessTitle: "退货", createdAt: time(0), startedAt: null, finishedAt: null, status: "queued" },
  ];
  await vi.advanceTimersByTimeAsync(15100);
  expect([...document.querySelectorAll(".latest tbody button")].map(b => b.textContent)).toEqual([
    "退货", "库存预警", "PO-42", "直接调用", "REQ-FCA322",
  ]);
  expect($(".latest").textContent).not.toContain(uuid);
  expect($(".latest").textContent).not.toContain("私有指令");
  expect($(".latest tbody td:nth-child(4)").textContent).toBe("—");
  expect($(".latest tbody tr:nth-child(2) td:nth-child(2)").textContent).toBe("编辑");
  expect($(".latest tbody tr:nth-child(2) td:nth-child(4)").textContent).toBe("1.0 秒");
  await click("库存预警");
  expect($(".run-page").textContent).toContain("历史结果");
  expect(posts).toEqual([]);
});

test("an empty snapshot has no fabricated usage, results or trend peak", async () => {
  snapshot.runs = [];
  await vi.advanceTimersByTimeAsync(15100);
  expect($(".latest .empty").textContent).toContain("暂无任务记录");
  expect($("[data-metric=metered] strong").textContent).toBe("—");
  expect($(".ring").textContent).toContain("暂无结果");
  expect($(".results").textContent).not.toContain("%");
  expect($(".bars .peak")).toBeNull();
  expect($(".overview").innerHTML).not.toMatch(/NaN|Infinity/);
});

test("the queue shows oldest requests first and polling moves a completed run into history", async () => {
  snapshot.runs = ["new", "old"].map((id, i) => ({ ...run, id, status: "queued", startedAt: new Date(Date.now() - i * 1000).toISOString() }));
  await vi.advanceTimersByTimeAsync(15100);
  $("[data-metric=queue]").click();
  await settle();
  expect($("tbody button").dataset.run).toBe("old");
  snapshot.runs[1].status = "succeeded";
  await vi.advanceTimersByTimeAsync(1900);
  expect($("tbody button").dataset.run).toBe("new");
  if (!$(".run-list")) await click("任务管理");
  $("[data-page=history]").click();
  await settle();
  expect($("tbody button").dataset.run).toBe("old");
  expect($(".usage").textContent).toBe("—");
});

test("sessions isolate the same business ID by app and project, including separate invocation trials", async () => {
  const business = { ...run, appId: "work", projectId: "alpha", requirementId: "s", businessTitle: "提醒",
    businessUrl: "javascript:alert(1)", id: "r1", node: "analysis", sessionId: "s", usage: { inputTokens: 4, outputTokens: 2 } };
  snapshot.runs = [run, business, { ...business, id: "r2", node: "design", sessionId: "d", usage: null },
    { ...business, id: "r3", projectId: "beta" }, { ...business, id: "r4", appId: "other" }];
  await vi.advanceTimersByTimeAsync(15100);
  await click("会话管理");
  expect(document.querySelectorAll(".sessions tbody tr")).toHaveLength(4);
  for (const [name,value] of [["app","work"], ["project","alpha"], ["node","analysis"]]) {
    const control = $("select[name=" + name + "]");
    control.value = value;
    control.dispatchEvent(new Event("change"));
    await settle();
  }
  expect(document.querySelectorAll(".sessions tbody tr")).toHaveLength(1);
  expect($(".sessions tbody").textContent).not.toContain("2 / 2");
  expect($(".sessions tbody tr td:nth-child(6)").textContent).toBe("6");
  await click("提醒");
  expect($(".session a")).toBeNull();
  expect($(".session").textContent).not.toContain("继续会话");
  expect($(".session [role=alert]").textContent).toContain("不符");
  expect($(".session").textContent).not.toContain("历史结果");
});

test("a delayed transcript cannot leak into another node or reorder replies", async () => {
  const row = { ...run, appId: "host", projectId: "p", requirementId: "q", businessTitle: "反馈",
    node: "analysis", sessionId: "a", id: "one" };
  const design = { ...row, node: "design", sessionId: "d", id: "two" };
  snapshot.runs = [design, row];
  await vi.advanceTimersByTimeAsync(15100);
  let release;
  fetch.mockImplementation(async (url, options) => {
    if (url.endsWith("/sessions/search")) {
      const record = (r, output) => Response.json({ items: [{...r,output}], page: 1, pageSize: 10, total: 1 });
      if (!JSON.parse(options.body).node)
        return new Promise(resolve => { release = () => resolve(record(row, "分析内容")); });
      return record(design, "设计内容");
    }
    return Response.json(snapshot);
  });
  await click("会话管理");
  await click("反馈");
  const node = $('select[aria-label="节点"]');
  node.value = "design";
  node.dispatchEvent(new Event("change"));
  await settle();
  expect($(".reply").textContent).toContain("设计内容");
  release();
  await settle();
  expect($(".session").textContent).not.toContain("分析内容");
  expect($(".reply").textContent).toContain("设计内容");
});

const skill = { id: "guide", version: "1", sha256: "a".repeat(64) };
const tool = "kumo.read_policy";
async function platform() {
  snapshot.model = "basic";
  snapshot.concurrency = 6;
  snapshot.capabilities = { models: ["basic", "advanced"], mcpTools: [tool],
    skills: [skill, { ...skill, version: "2" }, { ...skill, id: "restricted" }] };
  snapshot.policy = { version: 8, concurrency: 2, defaultModel: "basic",
    disabledSkills: ["restricted@1"], disabledModels: [], disabledTools: [] };
  Object.assign(snapshot.agents[0], { name: "编辑器", prompt: "会审记录", updatedBy: "shared-admin",
    model: "advanced", skills: [skill], mcpTools: [tool] });
  await vi.advanceTimersByTimeAsync(15100);
}
async function fill(name, value) {
  const field = $('[name="' + name + '"]');
  field.value = value;
  field.dispatchEvent(new Event(field.tagName === "SELECT" ? "change" : "input"));
  await settle();
}
