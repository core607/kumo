import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive, ref } from "vue";
import KumoModels from "./KumoModels.vue";

const $ = selector => document.querySelector(selector);
const button = (label, root = document) => [...root.querySelectorAll("button")].find(b => b.textContent.trim() === label);
const settle = async () => { await nextTick(); await nextTick(); };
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
const model = { id: "m1", version: 7, name: "助手", url: "https://models.example.org/v1", modelId: "main",
  thinking: "high", contextLength: 0, maxOutputTokens: 1000, supportsToolCall: true, enabled: true, hasKey: true };
let app, props, request, refresh, data, page;
beforeEach(async () => {
  data = { items: [{ ...model, apiKey: "must stay private" }, { ...model, name: "默认服务", id: "m2" }],
    defaultModel: "m2", references: { m1: ["需求分析", "技术设计"] } };
  request = vi.fn(async (_, body) => body ? { ok: true } : structuredClone(data));
  refresh = vi.fn();
  props = reactive({ request, can: () => true, onRefresh: refresh });
  page = ref(null);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp({ render: () => h(KumoModels, { ...props, ref: page }) });
  app.mount("#root");
  $("dialog").showModal = function () { this.open = true; };
  $("dialog").close = function () { this.open = false; };
  await settle();
});
afterEach(() => app.unmount());

test("only explicit confirmation can call a model, using the reviewed version", async () => {
  expect(button("停用", $("tbody tr:last-child"))).toBeUndefined();
  expect(button("删除", $("tbody tr:last-child"))).toBeUndefined();
  await click("测试连接");
  expect($(".cost").textContent).toContain("费用");
  expect(request).toHaveBeenCalledTimes(1);
  await click("取消");
  await click("测试连接");
  await click("确认测试");
  expect(request).toHaveBeenLastCalledWith("/models/test", { id: "m1", version: 7 }, expect.any(AbortSignal));
  expect($("dialog [role=status]").textContent).toContain("通过");
  expect(refresh).not.toHaveBeenCalled();
});

test("edits never display an old key and require a fresh credential after changing the endpoint", async () => {
  await click("编辑");
  expect($("[name=apiKey]").value).toBe("");
  expect($(".models").textContent).not.toContain("must stay private");
  await fill("apiKey","typed");
  await fill("url","https://new.example.org/v1");
  expect($("[name=apiKey]").value).toBe("");
  expect(button("保存").disabled).toBe(true);
  await fill("apiKey", "example-value");
  await click("测试连接", $("dialog"));
  request.mockRejectedValueOnce(new Error("服务拒绝 example-value"));
  await click("确认测试");
  expect($("[role=alert]").textContent).toContain("服务拒绝");
  expect($(".models").textContent).not.toContain("example-value");
  await click("保存");
  const { hasKey, ...fields } = model;
  const expected = { ...fields, action: "save", url: "https://new.example.org/v1", apiKey: "example-value" };
  expect(request.mock.calls[1][1]).toEqual(expected);
  expect(request.mock.calls[2][1]).toEqual(expected);
  expect(refresh).toHaveBeenCalledOnce();
  expect($("[name=apiKey]")).toBeNull();
});

test("new models send automatic limits as zero, validate ranges, and never test implicitly", async () => {
  await click("新增模型");
  for (const [name, value] of Object.entries({ name: "小助手", modelId: "docs", url: model.url, apiKey: "demo", thinking: "off" }))
    await fill(name, value);
  await fill("contextLength", "2000001");
  expect(button("保存").disabled).toBe(true);
  await fill("contextLength","");
  await fill("maxOutputTokens", "262144");
  $("[name=supportsToolCall]").click();
  await settle();
  await click("保存");
  expect(request.mock.calls.filter(([,body]) => body)).toEqual([["/models", {
    action: "save", version: 0, id: "", name: "小助手", modelId: "docs", url: model.url, apiKey: "demo", thinking: "off",
    contextLength: 0, maxOutputTokens: 262144, supportsToolCall: false, enabled: true,
  }, expect.any(AbortSignal)]]);
});

test("an empty catalog stages the first model and switching is a separate, cancellable action", async () => {
  data.defaultModel = "";
  data.defaultAgents = ["需求分析", "技术设计"];
  data.items = [];
  await page.value.reload();
  await click("新增模型");
  expect($("[name=enabled]")).toBeNull();
  for (const [name, value] of Object.entries({ name: "备选", modelId: "docs", url: model.url, apiKey: "demo" }))
    await fill(name, value);
  data.items = [{ ...model, enabled: false }];
  await click("保存");
  expect(request.mock.calls.filter(([,body]) => body)[0][1].enabled).toBe(false);
  await click("启用并设为默认");
  expect($("dialog").textContent).toContain("需求分析、技术设计");
  await click("取消");
  expect(request.mock.calls.filter(([,body]) => body)).toHaveLength(1);
  await click("启用并设为默认");
  await click("确认启用并设为默认");
  expect(request.mock.calls.filter(([,body]) => body)[1][1]).toEqual({ action: "activateDefault", id: "m1", version: 7 });
});

test("affected Agents are named before disable and prevent deletion", async () => {
  await click("删除");
  expect(button("确认删除").disabled).toBe(true);
  await click("取消");
  await click("停用");
  expect($("dialog").textContent).toContain("需求分析");
  expect(request).toHaveBeenCalledTimes(1);
  await click("确认停用");
  expect(request.mock.calls[1][1]).toEqual({ id: "m1", version: 7, action: "disable" });
});

test("stale version and lost permissions cannot be used to publish a change", async () => {
  await click("编辑");
  data.items[0].version++;
  await page.value.reload();
  expect(button("保存").disabled).toBe(true);
  props.can = key => key === "models.view";
  await settle();
  expect($("dialog[open]")).toBeNull();
  expect($(".actions button,#root .primary")).toBeNull();
  expect(request.mock.calls.every(([,body]) => !body)).toBe(true);
});

test("an unchanged URL preserves its credential, while changing model defaults uses the internal versioned reference", async () => {
  await click("编辑");
  await fill("modelId", "replacement");
  await click("保存");
  expect(request.mock.calls[1][1]).toMatchObject({ modelId: "replacement", id: "m1", apiKey: "" });
  await click("设为默认");
  await click("确认设为默认");
  expect(request.mock.calls[3][1]).toEqual({ action: "default", id: "m1", version: 7 });
  expect(request.mock.calls.some(([path]) => path === "/models/test")).toBe(false);
});

test("an editor without test access cannot initiate paid calls or send credentials in an address", async () => {
  props.can = key => key === "models.view" || key === "models.edit";
  await settle();
  expect(button("测试连接")).toBeUndefined();
  await click("编辑");
  expect(button("测试连接")).toBeUndefined();
  await fill("url", "https://user@example.org/v1");
  await fill("apiKey", "example");
  expect(button("保存").disabled).toBe(true);
  expect(request).toHaveBeenCalledTimes(1);
});
