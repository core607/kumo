import { afterEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive, ref } from "vue";
import KumoSystems from "./KumoSystems.vue";
import KumoNodes from "./KumoNodes.vue";

const $ = selector => document.querySelector(selector);
const label = name => [...document.querySelectorAll("button")].find(b => b.textContent.trim() === name);
const field = name => $("[name=" + name + "]");
const settle = async () => { await nextTick(); await nextTick(); };
async function click(name) {
  const button = label(name) || $(name);
  expect(button.disabled).toBe(false);
  button.click();
  await settle();
}
async function fill(name, value) {
  const el = field(name);
  el.value = value;
  el.dispatchEvent(new Event(el.matches("select") ? "change" : "input"));
  await settle();
}
const native = { id: "sample", version: 7, code: "sample", name: "Demo", enabled: true, builtin: true };
const remote = { id: "app-id", code: "crm", name: "客户服务", version: 5, enabled: true, hasKey: true,
  directoryUrl: "https://a.example.org/projects", detailUrl: "https://b.example.org/items/{requirementId}" };
const projects = [
  { projectId: "one", projectName: "一组", nodes: [{ id: "analysis", name: "分析" }] },
  { projectId: "two", projectName: "二组", nodes: [{ id: "design", name: "设计" }] },
];
const binding = { appId: "sample", projectId: "one", projectName: "一组", node: "analysis", nodeName: "分析",
  agentId: "writer", environmentId: "pool" };
const env = { id: "pool", name: "预演环境", enabled: true, allocations: { sample: 3, "app-id": 2 } };
let app, props, request, config, resources, refresh, page;
async function mount(component, can = () => true) {
  config = { systems: [native, remote], bindings: [binding] };
  resources = { environments: [env, { ...env, id: "empty", name: "未分配", allocations: {} },
    { ...env, id: "disabled", name: "已停用", enabled: false }] };
  request = vi.fn(async (path, body) => {
    if (path === "/execution-environments") return structuredClone(resources);
    if (!body) return structuredClone(config);
    if (path === "/systems/directory" || body.kind === "directory") return { projects };
    if (body.kind === "detail") return { title: "借阅提醒", nodes: ["design"], content: "hidden-input" };
    if (path === "/systems" && (!body.id || body.action === "rotate")) return { system: remote, apiKey: "example-only" };
    return {};
  });
  const data = { agents: [{ id: "writer", name: "分析员", enabled: true }, { id: "old", name: "过期", enabled: false }] };
  refresh = vi.fn();
  props = reactive({ data, request, can, onRefresh: refresh });
  page = ref(null);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp({ render: () => h(component, { ...props, ref: page }) });
  app.mount("#root");
  $("dialog").showModal = function () { this.open = true; };
  $("dialog").close = function () { this.open = false; };
  await settle();
}
afterEach(() => { app.unmount(); vi.unstubAllGlobals(); });

test("an application gets one fresh key without entering an ID or a credential reference", async () => {
  await mount(KumoSystems);
  await click("新增接入系统");
  expect(field("id")).toBeNull();
  expect(field("credential")).toBeNull();
  expect(document.querySelectorAll(".endpoint details")).toHaveLength(2);
  await fill("name","新系统");
  await fill("code","new");
  await fill("directoryUrl",remote.directoryUrl);
  await fill("detailUrl",remote.detailUrl);
  expect(request).toHaveBeenCalledTimes(1);
  await click("保存");
  expect(request.mock.calls[1]).toEqual(["/systems", { action: "save", name: "新系统", code: "new", description: "", enabled: true,
    version: 0, id: "", directoryUrl: remote.directoryUrl, detailUrl: remote.detailUrl }, expect.any(AbortSignal)]);
  expect($(".secret").textContent).toBe("example-only");
  expect($("table").textContent).not.toContain("example-only");
  const writeText = vi.fn();
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  await click("复制密钥");
  expect(writeText).toHaveBeenCalledWith("example-only");
  await click("完成");
  expect(document.body.textContent).not.toContain("example-only");
  await click("编辑");
  expect(field("name").value).toBe(remote.name);
  expect($(".secret")).toBeNull();
});

test("tests run only after a click, send independent URL contracts and do not display business materials", async () => {
  await mount(KumoSystems, p => ["applications.view","applications.test"].includes(p));
  expect(label("编辑")).toBeUndefined();
  await click("接口测试");
  expect(field("directoryUrl").readOnly).toBe(true);
  await click("测试目录");
  expect(request.mock.calls[1][1]).toEqual({ kind: "directory", url: remote.directoryUrl });
  expect(label("测试详情").disabled).toBe(true);
  expect(field("projectId").tagName).toBe("SELECT");
  expect(field("projectId").textContent).toContain("二组 · two");
  await fill("projectId","two");
  await fill("requirementId","R42");
  await click("测试详情");
  expect(request.mock.calls[2][1]).toEqual({ kind: "detail", url: remote.detailUrl, projectId: "two", requirementId: "R42" });
  expect($("dialog").textContent).toContain("借阅提醒 · 设计");
  await fill("projectId","one");
  expect($(".endpoint:last-of-type [role=status]")).toBeNull();
  expect($("dialog").textContent).not.toContain("hidden-input");
});

test("rotation, revocation and permission changes clear key material", async () => {
  await mount(KumoSystems);
  await click("吊销密钥");
  expect(request).toHaveBeenCalledTimes(1);
  await click("确认吊销 API Key");
  expect(request.mock.calls[1][1]).toEqual({ action: "revoke", id: remote.id, version: 5 });
  await click("轮换密钥");
  await click("确认生成新 API Key");
  expect($(".secret")).not.toBeNull();
  props.can = p => p === "applications.view";
  await settle();
  expect($(".secret,dialog[open],.actions button")).toBeNull();
});

test("one directory read drives the project and node choices and filters out unavailable resources", async () => {
  await mount(KumoNodes);
  await click("新增绑定");
  expect(document.querySelectorAll("dialog select")).toHaveLength(5);
  await fill("appId","sample");
  expect(field("environmentId").value).toBe("pool");
  expect(field("environmentId").textContent).not.toMatch(/未分配|已停用/);
  expect(field("agentId").textContent).not.toContain("过期");
  await fill("projectId","one");
  await fill("node","analysis");
  await fill("agentId","writer");
  expect(label("保存").disabled).toBe(true);
  expect($("dialog [role=alert]").textContent).toContain("已有绑定");
  await fill("projectId","two");
  expect(field("node").value).toBe("");
  expect(field("node").textContent).not.toContain("分析");
  await fill("node","design");
  expect(request.mock.calls.filter(([path]) => path === "/systems/directory")).toHaveLength(1);
  await click("保存");
  expect(request.mock.calls[3][1]).toEqual({ action: "create", appId: "sample", version: 7, projectId: "two", node: "design",
    agentId: "writer", environmentId: "pool" });
  expect(refresh).toHaveBeenCalledOnce();
});

test("late directory results cannot cross systems and losing the quota blocks an open edit", async () => {
  await mount(KumoNodes);
  await click("新增绑定");
  let finish;
  request.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  await fill("appId","sample");
  await fill("appId",remote.id);
  finish({ projects: [] });
  await settle();
  expect(request.mock.calls[2][2].aborted).toBe(true);
  expect(field("projectId").textContent).toContain("一组");
  await click("取消");
  await click("编辑");
  for (const name of ["appId","projectId","node"]) expect(field(name).disabled).toBe(true);
  resources.environments = [];
  await page.value.reload();
  await settle();
  expect(label("保存").disabled).toBe(true);
  expect($("dialog").textContent).toContain("分配额度");
});

test("removal is versioned and never requires a directory read", async () => {
  await mount(KumoNodes,p => ["bindings.view","bindings.delete"].includes(p));
  expect(label("编辑")).toBeUndefined();
  expect(label("新增绑定")).toBeUndefined();
  await click("移除");
  expect(request).toHaveBeenCalledTimes(2);
  await click("确认移除");
  expect(request.mock.calls[2]).toEqual(["/bindings", { action: "delete", appId: "sample", version: 7, projectId: "one",
    node: "analysis" }, expect.any(AbortSignal)]);
});

test("unavailable bindings are labeled and only allocation editors get the shortcut", async () => {
  await mount(KumoNodes, key => key !== "environments.edit");
  config.bindings = [{ ...binding, unavailable: "该系统在此环境没有执行额度" }];
  resources.environments = [];
  props.onNavigate = vi.fn();
  await page.value.reload();
  await settle();
  expect($(".nodes .unavailable").textContent).toContain("没有执行额度");
  expect(label("去分配额度")).toBeUndefined();
  await click("编辑");
  expect($("dialog").textContent).toContain("联系管理员");
  expect(label("去分配额度")).toBeUndefined();
  props.can = () => true;
  await settle();
  $("dialog .text").click();
  await settle();
  expect(props.onNavigate).toHaveBeenCalledWith("environments", "sample");
  expect($("dialog").open).toBe(false);
});
