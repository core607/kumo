import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp } from "vue";
import KumoSkills from "./KumoSkills.vue";

const $ = selector => document.querySelector(selector);
const settle = () => vi.advanceTimersByTimeAsync(0);
const source = { id: "editor", version: "1.2", sha256: "a".repeat(64) };
const item = { ...source, enabled: true, source: "deployment", bytes: 10 };
let app, request, refresh;

async function mount(items, permissions) {
  request = vi.fn().mockResolvedValueOnce({ revision: 3, items });
  refresh = vi.fn();
  const can = key => !permissions || permissions.includes(key);
  app = createApp(KumoSkills, { request, can, onRefresh: refresh });
  app.mount("#root");
  await settle();
}
function button(name) {
  return [...document.querySelectorAll("button")].find(el => el.textContent.trim() === name);
}
async function click(name) {
  expect(button(name).disabled).toBe(false);
  button(name).click();
  await settle();
}
async function fill(name, text) {
  const el = $("[name=" + name + "]");
  el.value = text;
  el.dispatchEvent(new Event("input"));
  await settle();
}
async function upload(name, bytes) {
  const input = $("input[type=file]");
  const file = { name, size: bytes.length, arrayBuffer: async () => bytes.buffer };
  Object.defineProperty(input, "files", { value: [file], configurable: true });
  input.dispatchEvent(new Event("change"));
  await settle();
}
beforeEach(() => {
  vi.useFakeTimers();
  document.body.innerHTML = '<div id="root"></div>';
});
afterEach(() => {
  app.unmount();
  vi.useRealTimers();
});

test("importing a single document stays local until testing or publishing it", async () => {
  await mount([]);
  await click("新增 Skill");
  await fill("id", "editor");
  const text = "# 复核\n<img src=x>";
  await upload("SKILL.md", new TextEncoder().encode(text));
  expect($("textarea").value).toBe(text);
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce({ text, bytes: 20, sha256: source.sha256 });
  await click("测试载入");
  expect(request.mock.calls[1].slice(0, 2)).toEqual(["/skills/test", { id: "editor", version: "1", text }]);
  expect($(".preview").textContent).toContain("未调用模型");
  expect($("img")).toBeNull();
  await fill("version", "1.2");
  expect($(".preview")).toBeNull();
  request.mockResolvedValueOnce({ revision: 4, items: [{ ...item, source: "console" }] });
  await click("发布版本");
  expect(request.mock.calls[2].slice(0, 2)).toEqual(["/skills", { action: "create", revision: 3,
    id: "editor", version: "1.2", text }]);
  expect(refresh).toHaveBeenCalledOnce();
  expect($("tbody").textContent).toContain("后台发布");
});

test("deployment files can seed a new version but cannot be removed or overwritten", async () => {
  await mount([item]);
  expect(button("删除")).toBeUndefined();
  request.mockResolvedValueOnce({ text: "原文" });
  await click("编辑");
  expect(request.mock.calls[1].slice(0, 2)).toEqual(["/skills/read", source]);
  expect($("[name=id]").readOnly).toBe(true);
  expect(button("发布版本").disabled).toBe(true);
  for (const [name, data] of [["README.md", [65]], ["SKILL.md", [255]], ["SKILL.md", new Uint8Array(8193)]]) {
    await upload(name, new Uint8Array(data));
    expect($("[role=alert]")).not.toBeNull();
    expect($("textarea").value).toBe("原文");
  }
  await fill("version", "2");
  await fill("text", "文".repeat(3000));
  expect(button("发布版本").disabled).toBe(true);
  await fill("text", "新稿");
  request.mockRejectedValueOnce(new Error("版本冲突"));
  await click("发布版本");
  expect(request.mock.calls[2][1]).toEqual({ revision: 3, action: "edit", id: "editor", version: "2", text: "新稿" });
  expect($("[role=alert]").textContent).toContain("版本冲突");
  expect($("textarea").value).toBe("新稿");
  expect(refresh).not.toHaveBeenCalled();
});

test("a viewer cannot publish or run a test", async () => {
  await mount([item], ["skills.view"]);
  for (const label of ["新增 Skill", "编辑", "停用", "删除"]) expect(button(label)).toBeUndefined();
  request.mockResolvedValueOnce({ text: "只读" });
  await click("查看");
  expect($("pre").textContent).toBe("只读");
  expect(button("测试载入")).toBeUndefined();
  expect(button("发布版本")).toBeUndefined();
});

test("disable and deletion require confirmation and preserve the version digest", async () => {
  await mount([{ ...item, source: "console" }]);
  await click("停用");
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce({ revision: 4, items: [{ ...item, enabled: false, source: "console" }] });
  await click("确认停用版本");
  expect(request.mock.calls[1][1]).toEqual({ ...source, action: "disable", revision: 3 });
  expect(button("启用")).toBeDefined();
  await click("删除");
  request.mockRejectedValueOnce(new Error("仍被引用"));
  await click("确认删除版本");
  expect(request.mock.calls[2][1]).toEqual({ ...source, action: "delete", revision: 4 });
  expect($("[role=alert]").textContent).toContain("仍被引用");
});
