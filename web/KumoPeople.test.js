import { afterEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive } from "vue";
import People from "./KumoPeople.vue";

const user = { username: "lin", name: "小林", department: "研发", role: "ops", enabled: true, version: 3 };
const users = [{ ...user, username: "admin", name: "管理员", role: "admin" }, user,
  { ...user, username: "ren", name: "小任", role: "admin" }];
const roles = [{ id: "admin", name: "超级管理员", permissions: ["*"], version: 1 },
  { id: "ops", name: "运维", permissions: ["agents.view", "agents.edit"], version: 2 }];
const modules = [{ id: "agents", name: "Agent 列表" }, { id: "users", name: "用户管理" }]
  .map(m => ({ ...m, actions: [{ id: "view", name: "查看" }, { id: "edit", name: "编辑" }] }));
const get = async path => path === "/users" ? { users, roles } : { roles, modules };
let app, props, request;
const $ = selector => document.querySelector(selector);
const field = name => $('dialog [name="' + name + '"]');
const settle = async () => { await nextTick(); await nextTick(); };
async function mount(page, permissions = ["*"], read = get) {
  request = vi.fn(read);
  props = reactive({ page, identity: { username: "operator", name: "管理人员", permissions } });
  document.body.innerHTML = '<div id="app"></div>';
  app = createApp({ render: () => h(People, { ...props, request }) });
  app.mount("#app");
  $("dialog").showModal = () => { $("dialog").open = true; };
  $("dialog").close = () => { $("dialog").open = false; };
  await settle();
}
afterEach(() => app.unmount());
async function click(text) {
  const button = [...document.querySelectorAll("button")].find(b => b.textContent.trim() === text);
  expect(button.disabled).toBe(false);
  button.click();
  await settle();
}
async function fill(name, value) {
  const el = name === "search" ? $('input[type="search"]') : field(name);
  el.value = value;
  el.dispatchEvent(new Event(el.tagName === "SELECT" ? "change" : "input"));
  await settle();
}
function expectWrite(path, body) {
  expect(request.mock.calls.at(-2).slice(0, 2)).toEqual([path, body]);
  expect(request.mock.calls.at(-1).slice(0, 2)).toEqual(["/" + props.page, null]);
  expect($("dialog").open).toBe(false);
}

test("creating a user validates the account and password and reads back the stored role", async () => {
  await mount("users");
  expect($("tbody tr:first-child button")).toBeNull();
  await click("新增用户");
  await fill("username", "1bad");
  await fill("name", "韩");
  await fill("department", "财务");
  await fill("role", "ops");
  expect(field("password").required).toBe(true);
  await fill("password", "short");
  expect(field("username").validity.patternMismatch).toBe(true);
  expect(field("password").validity.patternMismatch).toBe(true);
  await fill("username", "han.1");
  await fill("password", "test fixture");
  field("enabled").click();
  const created = { username: "han.1", name: "韩", department: "财务", role: "ops", enabled: false };
  request.mockResolvedValueOnce({}).mockResolvedValueOnce({ users: [{ ...created, version: 1 }], roles });
  await click("保存");
  expectWrite("/users", { ...created, version: 0, password: "test fixture" });
  expect($("tbody").textContent).toContain("运维");
  expect($("tbody").textContent).toContain("已停用");
  expect($('[role="status"]').textContent).toBe("新增用户成功");
  expect(field("password")).toBeNull();
});

test("delegated editors can unassign a role but cannot change administrators", async () => {
  await mount("users", ["users.view", "users.edit"]);
  expect($("tbody tr:last-child button")).toBeNull();
  expect($(".hint").textContent).toContain("只有超级管理员");
  expect($(".people").textContent).not.toMatch(/新增用户|删除/);
  await fill("search", "运维");
  expect(document.querySelectorAll("tbody tr")).toHaveLength(1);
  await click("编辑");
  expect(field("username").readOnly).toBe(true);
  expect(field("password")).toBeNull();
  expect($('option[value="admin"]')).toBeNull();
  await fill("name", "林");
  await fill("role", "");
  await click("保存");
  expectWrite("/users", { ...user, role: "", name: "林" });
});

test("password, status and deletion require explicit confirmation and the displayed version", async () => {
  await mount("users");
  await click("重置密码");
  await fill("password", "  test fixture  ");
  await click("确认重置");
  expectWrite("/users", { ...user, password: "  test fixture  " });
  await click("停用");
  request.mockResolvedValueOnce({}).mockResolvedValueOnce({ users: [{ ...user, enabled: false, version: 4 }], roles });
  await click("确认停用");
  expectWrite("/users", { ...user, enabled: false });
  await click("启用");
  await click("确认启用");
  expectWrite("/users", { ...user, version: 4 });
  await click("删除");
  await click("确认删除");
  expectWrite("/users/delete", { username: user.username, version: 3 });
});

test("role grants use the supplied page actions, include view and clear dependent writes", async () => {
  await mount("roles");
  expect($("tbody tr:first-child").textContent).not.toMatch(/编辑|删除/);
  await click("新增角色");
  await fill("name", "维护");
  field("users.edit").click();
  await nextTick();
  expect(field("users.view").checked).toBe(true);
  await click("保存");
  expectWrite("/roles", { id: "", version: 0, name: "维护", permissions: ["users.view", "users.edit"] });
  await click("编辑");
  field("agents.view").click();
  await nextTick();
  expect(field("agents.edit").checked).toBe(false);
  await click("保存");
  expectWrite("/roles", { ...roles[1], permissions: [] });
  expect(roles[1].permissions).toHaveLength(2);
  await click("删除");
  await click("确认删除");
  expectWrite("/roles/delete", { id: "ops", version: 2 });
});

test("view-only access shows grants without allowing edits, and revocation clears the list", async () => {
  await mount("roles", ["roles.view"]);
  expect($(".people").textContent).not.toMatch(/新增角色|编辑|删除/);
  await click("查看权限");
  expect(field("users.edit").checked).toBe(true);
  expect(field("users.edit").disabled).toBe(true);
  props.identity.permissions = [];
  await settle();
  expect($("tbody")).toBeNull();
  expect($("dialog").open).toBe(false);
  expect(request).toHaveBeenCalledTimes(1);
});

test("a version conflict blocks resubmission and close reloads without retrying the write", async () => {
  await mount("users");
  await click("编辑");
  request.mockRejectedValueOnce(Object.assign(new Error("用户已更新"), { status: 409 }));
  await click("保存");
  expect($("dialog [role=alert]").textContent).toContain("用户已更新");
  expect($("button[type=submit]").disabled).toBe(true);
  await click("取消");
  expect(request.mock.calls.map(([, body]) => body)).toEqual([null, user, null]);
});

test("an obsolete list response cannot replace another page or hide its load error", async () => {
  const pending = Promise.withResolvers();
  await mount("users", ["*"], () => pending.promise);
  request.mockRejectedValueOnce(new Error("读取失败")).mockImplementation(get);
  props.page = "roles";
  await settle();
  pending.resolve({ users, roles });
  await settle();
  expect($("[role=alert]").textContent).toContain("读取失败");
  await click("重新加载");
  expect($("table").getAttribute("aria-label")).toBe("角色列表");
});

test("a pending password reset cannot be submitted twice or leak into another login", async () => {
  await mount("users");
  await click("重置密码");
  await fill("password", "test fixture");
  const pending = Promise.withResolvers();
  request.mockReturnValueOnce(pending.promise);
  await click("确认重置");
  $("form").dispatchEvent(new Event("submit"));
  expect(request).toHaveBeenCalledTimes(2);
  props.identity.username = "auditor";
  await settle();
  expect(request.mock.calls[1][2].aborted).toBe(true);
  pending.resolve({});
  await settle();
  expect(request).toHaveBeenCalledTimes(3);
  expect(field("password")).toBeNull();
  expect($("[role=status]")).toBeNull();
});

test("failure to refresh after a successful write offers a safe read-only retry", async () => {
  await mount("roles", ["roles.view", "roles.delete"]);
  await click("删除");
  request.mockResolvedValueOnce({}).mockRejectedValueOnce(new Error("列表不可用"));
  await click("确认删除");
  expect($("[role=status]").textContent).toBe("删除角色成功");
  expect($("[role=alert]").textContent).toContain("列表不可用");
  expect($("tbody")).toBeNull();
  await click("重新加载");
  expect(request.mock.calls.map(([path]) => path)).toEqual(["/roles", "/roles/delete", "/roles", "/roles"]);
});
