import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive, ref } from "vue";
import KumoClusters from "./KumoClusters.vue";

const $ = selector => document.querySelector(selector);
const button = (label, root = document) => [...root.querySelectorAll("button")].find(b => b.textContent.trim() === label);
const settle = () => vi.advanceTimersByTimeAsync(0);
async function click(label, root) {
  const element = button(label, root);
  expect(element.disabled).toBe(false);
  element.click();
  await settle();
}
async function fill(name, value) {
  const field = $("[name=" + name + "]");
  field.value = value;
  field.dispatchEvent(new Event(field.matches("select") ? "change" : "input"));
  await settle();
}
async function importFile(file) {
  const field = $("[name=file]");
  Object.defineProperty(field, "files", { value: [file], configurable: true });
  field.dispatchEvent(new Event("change"));
  await settle();
}
const external = { id: "club", version: 3, builtin: false, enabled: false, name: "测试集群", namespace: "demo",
  contexts: ["A","B"], context: "B", connected: null, checkedAt: null, serverVersion: "v1.26" };
const builtin = { ...external, id: "in-cluster", name: "服务集群", builtin: true, enabled: true, connected: true };
const result = { connected: false, checkedAt: "2026-12-28T08:15:00", serverVersion: "v1.26", message: "认证失败" };
let app, props, request, refresh, data, page;
beforeEach(async () => {
  vi.useFakeTimers();
  data = { clusters: [builtin, { ...external, kubeconfig: "never echo this" }], references: { club: ["演示环境"] } };
  request = vi.fn(async path => {
    if (path === "/clusters/contexts") return { contexts: ["demo", "team"], context: "team" };
    if (path === "/clusters/test") return result;
    return structuredClone(data);
  });
  refresh = vi.fn();
  props = reactive({ request, can: () => true, onRefresh: refresh });
  page = ref(null);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp({ render: () => h(KumoClusters, { ...props, ref: page }) });
  app.mount("#root");
  $("dialog").showModal = function () { this.open = true; };
  $("dialog").close = function () { this.open = false; };
  await settle();
});
afterEach(() => { app.unmount(); vi.useRealTimers(); });

test("built-in discovery is read-only and a server version alone does not prove connectivity", async () => {
  const first = $("tbody tr");
  expect(first.textContent).toContain("Server 所在集群");
  expect(button("编辑", first)).toBeUndefined();
  expect(button("删除", first)).toBeUndefined();
  expect($("tbody tr:last-child").textContent).toContain("未检测");
  await click("测试连接", first);
  expect(request.mock.calls[1][1]).toEqual({ id: builtin.id, version: 3 });
  expect(first.textContent).toMatch(/已启用.*连接失败.*认证失败/);
  await click("停用", first);
  await click("确认停用");
  expect(request.mock.calls[2][1]).toEqual({ id: builtin.id, version: 3, name: builtin.name, enabled: false });
});

test("typing only parses contexts and testing requires a separate click", async () => {
  await click("新增集群");
  await fill("name", "外部集群");
  await fill("kubeconfig", "first");
  await fill("kubeconfig", "second");
  expect(button("保存").disabled).toBe(true);
  await vi.advanceTimersByTimeAsync(450);
  expect(request).toHaveBeenCalledTimes(2);
  expect(request.mock.calls[1]).toEqual(["/clusters/contexts", { kubeconfig: "second" }, expect.any(AbortSignal)]);
  expect($("[name=context]").value).toBe("team");
  await click("测试连接", $("dialog"));
  expect(request.mock.calls[2][1]).toEqual({ kubeconfig: "second", context: "team" });
  expect($("dialog [role=alert]").textContent).toContain("认证失败");
  await fill("context", "demo");
  expect($("dialog [role=alert]")).toBeNull();
  await click("保存");
  expect(request.mock.calls[3][1]).toEqual({ version: 0, id: "", enabled: true, name: "外部集群", kubeconfig: "second", context: "demo" });
  expect(refresh).toHaveBeenCalledOnce();
  expect($("[name=kubeconfig]")).toBeNull();
});

test("editing an existing context never needs the saved credentials in the DOM or request", async () => {
  await click("编辑");
  expect($("[name=kubeconfig]").value).toBe("");
  expect($("[name=context]").value).toBe("B");
  expect($(".clusters").textContent).not.toContain("never echo this");
  await fill("context","A");
  await click("测试连接", $("dialog"));
  expect(request.mock.calls[1][1]).toEqual({ id: "club", version: 3, context: "A" });
  await click("保存");
  expect(request.mock.calls[2][1]).toEqual({ id: "club", version: 3, name: "测试集群", enabled: false, context: "A" });
});

test("file import rejects oversized data and requires a real selection for multiple contexts without a default", async () => {
  await click("新增集群");
  await fill("name", "外部集群");
  await importFile({ size: 262145 });
  expect($("[role=alert]").textContent).toContain("256 KiB");
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce({ contexts: ["demo","team"], context: "" });
  await importFile({ size: 12, text: async () => "two" });
  expect(button("保存").disabled).toBe(true);
  expect($("[name=context]").value).toBe("");
  request.mockResolvedValueOnce({ contexts: ["only"], context: "" });
  await importFile({ size: 12, text: async () => "one" });
  expect($("[name=context]")).toBeNull();
  expect($(".single").textContent).toContain("only");
  await click("保存");
  expect(request.mock.calls[3][1].context).toBe("only");
});

test("a late parse response and a late file read cannot replace the user's latest input", async () => {
  await click("新增集群");
  let load, parse;
  await importFile({ size: 20, text: () => new Promise(resolve => { load = resolve; }) });
  request.mockImplementationOnce(() => new Promise(resolve => { parse = resolve; }));
  await fill("kubeconfig", "previous");
  await vi.advanceTimersByTimeAsync(450);
  await fill("kubeconfig", "current");
  expect(request.mock.calls[1][2].aborted).toBe(true);
  await vi.advanceTimersByTimeAsync(450);
  parse({ contexts: ["old"] });
  load("outdated");
  await settle();
  expect($("[name=context]").value).toBe("team");
  expect($("[name=kubeconfig]").value).toBe("current");
});

test("referenced clusters cannot be deleted and permission loss clears pending configuration", async () => {
  await click("删除");
  expect($("dialog").textContent).toContain("演示环境");
  expect(button("确认删除").disabled).toBe(true);
  await click("取消");
  await click("编辑");
  await fill("kubeconfig", "private draft");
  props.can = key => key === "clusters.view";
  await vi.advanceTimersByTimeAsync(600);
  expect($("dialog[open], .actions button, [name=kubeconfig], .primary")).toBeNull();
  expect(request).toHaveBeenCalledTimes(1);
});

test("a connection conflict can be fixed in place and reloading never repins the editor to a newer version", async () => {
  await click("编辑");
  request.mockRejectedValueOnce(Object.assign(new Error("集群名称已存在"), { status: 409 }));
  await click("保存");
  expect($("dialog [role=alert]").textContent).toContain("集群名称已存在");
  await fill("name", "新名称");
  expect(button("保存").disabled).toBe(false);
  data.clusters[1].version++;
  await page.value.reload();
  await settle();
  expect(button("保存").disabled).toBe(true);
  expect($("[name=name]").value).toBe("新名称");
});

test("a bad context response fails closed and cancelling the editor clears data before reopening", async () => {
  await click("编辑");
  request.mockResolvedValueOnce({ contexts: [] });
  await fill("kubeconfig", "incomplete");
  await vi.advanceTimersByTimeAsync(500);
  expect(button("保存").disabled).toBe(true);
  expect(button("测试连接", $("dialog")).disabled).toBe(true);
  $("dialog [aria-label=关闭]").click();
  await settle();
  await click("编辑");
  expect($("[name=kubeconfig]").value).toBe("");
  expect($("[name=context]").value).toBe("B");
  expect(button("保存").disabled).toBe(false);
});
