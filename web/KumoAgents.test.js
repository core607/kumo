import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp, h, KeepAlive, nextTick, reactive, ref } from "vue";
import KumoAgents from "./KumoAgents.vue";

const skill = { id: "guide", version: "2", sha256: "a".repeat(64) };
const writer = { id: "internal-id", name: "纪要", version: 2, prompt: "提炼重点", enabled: true, updatedBy: "editor",
  environment: "legacy-env", model: "main", skills: [skill], mcpTools: ["policy"] };
const $ = selector => document.querySelector(selector);
const button = label => [...document.querySelectorAll("button")].find(b => b.textContent.trim() === label);
const settle = async () => { await nextTick(); await nextTick(); };
async function click(selector) {
  const b = button(selector) || $(selector);
  expect(b.disabled).toBe(false);
  b.click();
  await settle();
}
async function fill(selector, value) {
  const field = $(selector);
  field.value = value;
  field.dispatchEvent(new Event(field.matches("select") ? "change" : "input"));
  await settle();
}
async function action(label) { await click(".more"); await click(label); }
let app, visible, data, request, refresh, access, props;
beforeEach(async () => {
  data = reactive({
    agents: [structuredClone(writer), { ...writer, id: "sample", name: "预置", prompt: "", enabled: false, model: "" }],
    runs: [], capabilities: { models: ["main", "extra"], skills: [skill, { ...skill, version: "3" }], mcpTools: ["policy"] },
    policy: { defaultModel: "extra", disabledModels: [], disabledSkills: [], disabledTools: [] },
  });
  access = { systems: [{ id: "sample", name: "sample" }], bindings: [] };
  request = vi.fn(async path => path === "/bindings" ? access : { versions: [writer] });
  refresh = vi.fn();
  props = reactive({ data, request, stale: false, can: () => true, onRefresh: refresh });
  visible = ref(true);
  document.body.innerHTML = "<div id='root'></div>";
  app = createApp({ render: () => h(KeepAlive, null, () => visible.value && h(KumoAgents, props)) });
  app.mount("#root");
  $(".confirmation").showModal = function () { this.open = true; };
  $(".confirmation").close = function () { this.open = false; };
  await settle();
});
afterEach(() => { app.unmount(); vi.unstubAllGlobals(); });

test("the list exposes the allowed actions only and resolves default models without exposing internal IDs", async () => {
  props.can = p => p === "agents.view";
  data.capabilities = undefined;
  await settle();
  expect($(".agents").textContent).not.toMatch(/internal-id|legacy-env|试运行|配置不可用/);
  expect($("#k-new")).toBeNull();
  await fill("#agent-model", "extra");
  await fill("#k-filter", "false");
  await fill("#k-search", "预");
  expect($(".name").textContent).toBe("预置");
  await click(".more");
  expect($(".menu").textContent).toBe("版本历史");
  await click(".name");
  expect($(".agent-detail .agent-id .mono").textContent).toBe("sample");
  expect(button("编辑")).toBeUndefined();
  props.can = () => false;
  await settle();
  expect($(".agents")).toBeNull();
});

test("drafts survive menu changes, including separate new Agents without IDs, and pin exact capabilities", async () => {
  await click("#k-new");
  expect($("[name=id],[name=environment]")).toBeNull();
  await fill("[name=name]", "答疑");
  expect(button("发布版本").disabled).toBe(true);
  $(".full").showModal = function () { this.open = true; };
  $(".full").close = function () { this.open = false; };
  await click("全屏编辑");
  await fill("[name=fullPrompt]", "回答问题");
  await click("完成");
  expect($("[name=prompt]").value).toBe("回答问题");
  await fill("[name=model]", "extra");
  await click("[name=skills]");
  expect(document.querySelectorAll("[name=skills]")[1].disabled).toBe(true);
  await click("[name=mcpTools]");
  await click("保存草稿");
  await click("#k-new");
  await click("保存草稿");
  visible.value = false;
  await settle();
  expect($(".agents")).toBeNull();
  visible.value = true;
  await settle();
  expect(document.querySelectorAll(".drafts .actions")).toHaveLength(2);
  await click("继续编辑");
  expect(request).not.toHaveBeenCalled();
  await click("发布版本");
  expect(request).toHaveBeenCalledExactlyOnceWith("/agents", { name: "答疑", id: "", version: 0, prompt: "回答问题",
    enabled: true, model: "extra", skills: [skill], mcpTools: ["policy"] }, expect.any(AbortSignal));
  expect(refresh).toHaveBeenCalledOnce();
  expect(document.querySelectorAll(".drafts .actions")).toHaveLength(1);
});

test("copy starts an independent create and a lost response cannot silently create duplicates", async () => {
  await action("复制");
  expect($("[name=name]").value).toBe(writer.name);
  expect($("[name=prompt]").value).toBe(writer.prompt);
  await fill("[name=name]", "纪要副本");
  request.mockRejectedValueOnce(new Error("断开"));
  await click("发布版本");
  const payload = request.mock.calls[0][1];
  expect(payload).toMatchObject({ id: "", version: 0, model: writer.model, skills: [skill], mcpTools: ["policy"] });
  expect(payload).not.toHaveProperty("environment");
  expect(button("发布版本").disabled).toBe(true);
  expect($("[role=alert]").textContent).toContain("结果未确认");
  expect(data.agents[0].name).toBe(writer.name);
});

test("empty legacy prompts remain editable but stale drafts and a changed Skill must be reviewed", async () => {
  await fill("#k-search", "预置");
  await action("编辑");
  expect(button("发布版本").disabled).toBe(false);
  await click("保存草稿");
  data.agents[1].version++;
  await click("继续编辑");
  expect(button("发布版本").disabled).toBe(true);
  expect($("[role=alert]").textContent).toContain("最新版本");
  await click("返回列表");
  await action("编辑");
  data.capabilities.skills[0] = { ...skill, sha256: "b".repeat(64) };
  await settle();
  expect(button("发布版本").disabled).toBe(true);
  await click("[name=skills]:checked");
  await click("[name=skills]");
  await click("发布版本");
  expect(request.mock.calls[0][1]).toMatchObject({ id: "sample", version: 3, prompt: "", skills: [data.capabilities.skills[0]] });
});

test("detail, copy ID and history retain the selected version, publisher and digest", async () => {
  const writeText = vi.fn();
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  await click(".name");
  await click("[aria-label='复制 Agent ID']");
  expect(writeText).toHaveBeenCalledWith(writer.id);
  await click("版本历史");
  expect(request.mock.calls[0][0]).toBe("/agents/" + writer.id);
  for (const value of ["editor", writer.prompt, skill.sha256, "policy"]) expect($(".versions").textContent).toContain(value);
});

test("deactivation lists affected bindings and keeps pinned settings even if the model is unavailable", async () => {
  access.bindings = [{ appId: "sample", agentId: writer.id, projectId: "demo", node: "draft" }];
  data.policy.disabledModels.push("main");
  await action("停用");
  expect($("dialog[open]").textContent).toContain("sample / demo / draft");
  expect(request).toHaveBeenCalledTimes(1);
  await click("确认停用");
  const { environment, updatedBy, ...fields } = writer;
  expect(request).toHaveBeenLastCalledWith("/agents", { ...fields, enabled: false }, expect.any(AbortSignal));
});

test("a queued task prevents deletion and a server conflict preserves the list", async () => {
  data.runs.push({ agentId: writer.id, status: "queued" });
  await action("删除");
  expect(button("确认删除").disabled).toBe(true);
  await click("取消");
  props.can = p => ["agents.view", "agents.delete"].includes(p);
  data.runs = [];
  await action("删除");
  request.mockRejectedValueOnce(Object.assign(new Error("仍有绑定"), { status: 409 }));
  await click("确认删除");
  expect(request).toHaveBeenLastCalledWith("/agents/delete", { id: writer.id, version: 2 }, expect.any(AbortSignal));
  expect($("dialog [role=alert]").textContent).toContain("仍有绑定");
  expect($(".name").textContent).toBe(writer.name);
});

test("stale snapshots cannot publish and losing edit access clears the form and private drafts", async () => {
  await action("编辑");
  await click("保存草稿");
  await click("继续编辑");
  props.stale = true;
  await settle();
  expect(button("发布版本").disabled).toBe(true);
  props.can = p => p === "agents.view";
  await settle();
  expect($(".editor,.drafts")).toBeNull();
  expect(request).not.toHaveBeenCalled();
});

test("revoking binding access closes the confirmation and ignores a late lookup", async () => {
  let finish;
  request.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  await action("停用");
  expect(button("确认停用").disabled).toBe(true);
  props.can = p => p.startsWith("agents.");
  await settle();
  expect(request.mock.calls[0][2].aborted).toBe(true);
  expect($(".confirmation[open]")).toBeNull();
  finish({ applications: [{ id: "old", routes: [{ agentId: writer.id, node: "private-node" }] }] });
  await settle();
  await action("停用");
  expect($(".confirmation").textContent).not.toContain("private-node");
  expect(request).toHaveBeenCalledTimes(1);
});
