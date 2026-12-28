import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive, ref } from "vue";
import KumoEnvironments from "./KumoEnvironments.vue";

const $ = selector => document.querySelector(selector);
const button = (label, root = document) => [...root.querySelectorAll("button")].find(b => b.textContent.trim() === label);
const settle = async () => { await nextTick(); await nextTick(); };
async function click(label, root) {
  const b = button(label, root);
  expect(b.disabled).toBe(false);
  b.click();
  await settle();
}
async function fill(name, value) {
  const field = $("[name=" + name + "]");
  field.value = value;
  field.dispatchEvent(new Event(field.matches("select") ? "change" : "input"));
  await settle();
}
const root = "/execution-environments";
const local = { id: "default", name: "默认环境", version: 4, enabled: true, location: "local", clusterId: "",
  namespace: "", pullSecret: "", cpuMillis: 500, memoryMiB: 1024, timeoutSeconds: 90, capacity: 4,
  allocations: { sample: 4 }, used: { sample: 2 }, testing: 1 };
const remote = { ...local, name: "集群环境", id: "remote", location: "kubernetes", clusterId: "in-cluster", namespace: "demo",
  pullSecret: "image-secret", used: {}, testing: 0 };
const outcome = { success: true, stage: "清理完成", message: "自检成功", cleanupConfirmed: true,
  checks: [{ name: "Python", status: "passed", message: "正常" }] };
let app, props, page, request, refresh, data;

beforeEach(async () => {
  data = {
    environments: structuredClone([local, remote]), localAvailable: true,
    applications: [{ id: "sample", name: "Demo" }, { id: "shop", name: "订单" }],
    clusters: [{ id: "in-cluster", name: "服务器", namespace: "team", enabled: true },
      { id: "another", name: "备用", namespace: "extra", enabled: true },
      { id: "disabled", name: "已停用集群", namespace: "unavailable", enabled: false }],
    references: { remote: ["需求分析"] },
  };
  request = vi.fn(async (route, body) => route.endsWith("/test") ? outcome : body || structuredClone(data));
  refresh = vi.fn();
  props = reactive({ request, can: () => true, onRefresh: refresh });
  page = ref(null);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp({ render: () => h(KumoEnvironments, { ...props, ref: page }) });
  app.mount("#root");
  $("dialog").showModal = function () { this.open = true; };
  $("dialog").close = function () { this.open = false; };
  await settle();
});
afterEach(() => app.unmount());

test("environment details include test occupancy and quota floors, without borrowing spare capacity", async () => {
  await click("默认环境");
  expect($(".totals").textContent).toMatch(/已分配 4.*未分配 0.*使用中 3/);
  expect($(".quotas").textContent).toContain("Demo");
  await click("编辑", $("dialog"));
  expect($("[name=quota-sample]").min).toBe("2");
  expect($("[name=quota-shop]").value).toBe("0");
  await fill("quota-shop","1");
  expect(button("保存").disabled).toBe(true);
  expect($("[role=alert]").textContent).toContain("超过总容量");
  await fill("quota-sample","1");
  expect($("[role=alert]").textContent).toContain("Demo 正在使用 2");
  await fill("quota-sample","2");
  await fill("capacity","2");
  expect(button("保存").disabled).toBe(true);
  await fill("capacity","3");
  await click("保存");
  const { used, testing, ...fields } = local;
  expect(request.mock.calls[1]).toEqual([root, { ...fields, capacity: 3, allocations: { sample: 2, shop: 1 } }, expect.any(AbortSignal)]);
  expect(refresh).toHaveBeenCalledOnce();
});

test("new environments default to zero allocations and expose only supported configuration", async () => {
  await click("新增环境");
  expect($("[name=quota-sample]").value).toBe("0");
  expect($("[name=clusterId],[name=namespace],[name=pullSecret],[name=image],[name=cpuMillis]")).toBeNull();
  await fill("name", "新环境");
  await fill("location", "kubernetes");
  expect($("[name=clusterId]").value).toBe("in-cluster");
  expect($("[name=namespace]").value).toBe("team");
  expect($("[name=clusterId]").textContent).not.toContain("已停用集群");
  await fill("pullSecret", "old-secret");
  await fill("clusterId", "another");
  expect($("[name=namespace]").value).toBe("extra");
  expect($("[name=pullSecret]").value).toBe("");
  await fill("cpuMillis", "64001");
  expect(button("保存").disabled).toBe(true);
  await fill("cpuMillis", "750");
  await fill("memoryMiB", "1536");
  await fill("pullSecret", "new-secret");
  await click("保存");
  expect(request.mock.calls[1][1]).toEqual({
    id: "", version: 0, name: "新环境", enabled: true, location: "kubernetes",
    clusterId: "another", namespace: "extra", pullSecret: "new-secret", cpuMillis: 750, memoryMiB: 1536,
    timeoutSeconds: 120, capacity: 2, allocations: { sample: 0, shop: 0 },
  });
});

test("moving to a local process clears cluster credentials and a stale editor never overwrites a newer revision", async () => {
  await click("编辑", $(".list tbody tr:last-child"));
  await fill("location", "local");
  data.environments[1].version++;
  await page.value.reload();
  await settle();
  expect(button("保存").disabled).toBe(true);
  await click("取消");
  await click("编辑", $(".list tbody tr:last-child"));
  await fill("location", "local");
  await click("保存");
  expect(request.mock.calls[2][1]).toMatchObject({ clusterId: "", namespace: "", pullSecret: "", version: 5 });
});

test("testing runs only after confirmation and a successful probe alone cannot prove resource cleanup", async () => {
  await click("测试环境", $(".list tbody tr:last-child"));
  expect($("dialog").textContent).toContain("不调用模型");
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce({ ...outcome, stage: "回收", cleanupConfirmed: false });
  await click("开始测试");
  expect(request.mock.calls[1]).toEqual([root + "/test", { id: remote.id, version: remote.version }, expect.any(AbortSignal)]);
  expect($(".step").textContent).toContain("Python");
  expect($("dialog").textContent).toContain("测试资源回收未确认");
  expect($("dialog").textContent).not.toContain("测试通过");
});

test("a full environment, an unavailable location and missing permissions prevent tests", async () => {
  data.environments[0].testing = 2;
  await page.value.reload();
  await click("测试环境");
  expect(button("开始测试").disabled).toBe(true);
  await click("取消");
  data.localAvailable = false;
  data.clusters = [];
  await page.value.reload();
  await settle();
  expect($("#k-new").disabled).toBe(true);
  props.can = key => key === "environments.view";
  await settle();
  expect($(".actions button,#k-new")).toBeNull();
  expect(request.mock.calls.every(([, body]) => !body)).toBe(true);
});

test("references block deletion but still allow a confirmed deactivation", async () => {
  expect(button("删除", $(".list tbody tr"))).toBeUndefined();
  await click("删除");
  expect(button("确认删除").disabled).toBe(true);
  expect($("dialog").textContent).toContain("需求分析");
  await click("取消");
  await click("停用", $(".list tbody tr:last-child"));
  expect($("dialog").textContent).toContain("需求分析");
  await click("确认停用");
  expect(request.mock.calls[1][1]).toMatchObject({ id: remote.id, version: remote.version, enabled: false });
  expect(request.mock.calls[1][1]).not.toHaveProperty("testing");
});

test("retired allocations are disclosed and dropped while new apps start at zero after refresh", async () => {
  await click("编辑");
  data.applications = [{ id: "shop", name: "订单" }, { id: "new", name: "审批" }];
  data.environments[0].used = {};
  await page.value.reload();
  await settle();
  expect($("dialog .warning").textContent).toContain("收回");
  expect($("[name=quota-sample]")).toBeNull();
  expect($("[name=quota-new]").value).toBe("0");
  await click("保存");
  expect(request.mock.calls[2][1].allocations).toEqual({ shop: 0, new: 0 });
});

test("testing a disabled environment is allowed, and an interrupted test cannot be reported as cleaned up", async () => {
  data.environments[1].enabled = false;
  props.can = key => ["environments.test", "environments.view"].includes(key);
  await page.value.reload();
  await settle();
  await click("测试环境", $(".list tbody tr:last-child"));
  request.mockRejectedValueOnce(new Error("超时"));
  await click("开始测试");
  expect($("[role=alert]").textContent).toContain("未确认测试资源");
  expect(button("开始测试").disabled).toBe(true);
  expect(button("编辑")).toBeUndefined();
});

test("withdrawing fixed slots requires an explicit confirmation scoped to the affected nodes", async () => {
  data.allocationNodes = { remote: { sample: ["订单示例 · 技术设计"] } };
  await page.value.reload();
  await click("编辑", $(".list tbody tr:last-child"));
  await fill("quota-sample", "0");
  expect($(".withdrawal").textContent).toContain("订单示例 · 技术设计");
  expect(button("保存").disabled).toBe(true);
  $(".withdrawal input").click();
  await settle();
  expect(button("保存").disabled).toBe(false);
  await page.value.reload();
  await settle();
  expect(button("保存").disabled).toBe(false);
  data.allocationNodes.remote.sample.push("示例项目 · 需求分析");
  await page.value.reload();
  await settle();
  expect(button("保存").disabled).toBe(true);
  await fill("quota-sample", "1");
  expect($(".withdrawal")).toBeNull();
  await fill("quota-sample", "0");
  expect(button("保存").disabled).toBe(true);
  $(".withdrawal input").click();
  await settle();
  await click("保存");
  expect(request.mock.calls.find(([p,b]) => p === root && b)[1].allocations).toEqual({ sample: 0, shop: 0 });
});

test("the binding workflow names the system, focuses its allocation and returns with the same ID", async () => {
  const navigate = vi.fn();
  Object.assign(props, { allocationApp: "shop", onNavigate: navigate });
  await settle();
  expect($(".allocation").textContent).toContain("订单");
  await click("编辑", $(".list tbody tr"));
  expect(document.activeElement).toBe($("[name=quota-shop]"));
  await click("取消");
  await click("返回节点绑定");
  expect(navigate).toHaveBeenCalledWith("bindings", "shop");
});
