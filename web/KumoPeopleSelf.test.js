import { expect, test, vi } from "vitest";
import { createApp, nextTick } from "vue";
import KumoPeople from "./KumoPeople.vue";

test("account managers must use the verified password flow for themselves", async () => {
  const identity = { username: "manager", permissions: ["users.view", "users.edit", "users.delete"] };
  const users = ["manager", "other"].map(username => ({
    username, name: username, department: "", role: "manager", enabled: true, version: 1,
  }));
  const request = vi.fn(async () => ({ users, roles: [{ id: "manager", name: "管理" }] }));
  const root = document.createElement("div");
  const app = createApp(KumoPeople, { page: "users", identity, request });
  app.mount(root);
  try {
    await nextTick();
    await nextTick();
    const [own, other] = root.querySelectorAll("tbody tr");
    expect(own.textContent).not.toMatch(/重置密码|停用|删除/);
    expect(other.textContent).toContain("重置密码");
    root.querySelector("dialog").showModal = () => {};
    own.querySelector("button").click();
    await nextTick();
    expect(root.querySelector("[name=role]").disabled).toBe(true);
    expect(root.querySelector("[name=password]")).toBeNull();
  } finally {
    app.unmount();
  }
});
