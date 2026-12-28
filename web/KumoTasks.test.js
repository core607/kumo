import { afterEach, expect, test, vi } from "vitest";
import { createApp, h, nextTick, reactive } from "vue";
import KumoTasks from "./KumoTasks.vue";
import KumoRun from "./KumoRun.vue";

const statuses = { running: "运行中", queued: "排队中", cancelling: "取消中", succeeded: "已完成",
  failed: "失败", timeout: "超时", cancelled: "已取消", cleanup_pending: "待回收" };
const format = {
  statuses, label: r => statuses[r.status], tone: () => "blue", operation: r => r.action,
  agentName: r => r.agentId, agentLabel: r => r.agentId + " · v" + r.agentVersion,
  duration: r => r.startedAt ? "时长自 " + r.startedAt : "—", time: t => t || "—",
};
const time = "2026-12-27T10:00:00";
const run = { id: "run-a", caseId: "case-a", sessionId: "s", status: "running", startedAt: time, appId: "shop", action: "write",
  projectId: "shop-1", agentId: "analyst", agentVersion: 1, environmentId: "default", environmentVersion: 4,
  businessTitle: "订单导出", requirementId: "REQ-42" };
const completed = { ...run, id: "run-b", status: "succeeded", finishedAt: time, usage: { inputTokens: 0, outputTokens: 0 } };
const data = { environments: [{ id: "default", name: "本机环境", version: 4 }] };
const $ = selector => document.querySelector(selector);
const text = () => $("#test").textContent;
let app;
async function mount(component, input) {
  const props = reactive({ format, ...input });
  document.body.innerHTML = '<div id="test"></div>';
  app = createApp({ render: () => h(component, props) });
  app.mount("#test");
  await nextTick();
  return props;
}
async function click(selector) {
  $(selector).click();
  await nextTick();
}
async function fill(selector, value) {
  const field = $(selector);
  field.value = value;
  field.dispatchEvent(new Event(field.matches("select") ? "change" : "input"));
  await nextTick();
}
afterEach(() => { app.unmount(); vi.restoreAllMocks(); vi.unstubAllGlobals(); vi.useRealTimers(); });

test("the overview opens a combined list and business codes remain searchable", async () => {
  const pending = { ...run, id: "waiting", status: "queued" };
  await mount(KumoTasks, { runs: [run, pending, { ...completed, businessCode: "REQ-A10002" }], data, initialTab: "all" });
  expect(document.querySelectorAll("[data-run]")).toHaveLength(3);
  await fill("#k-search", "req-a10002");
  expect(document.querySelectorAll("[data-run]")).toHaveLength(1);
  expect($("[data-run=run-b]")).not.toBeNull();
  await fill("#k-search", "");
  await fill("#k-filter", "queued");
  expect(document.querySelectorAll("[data-run]")).toHaveLength(1);
  expect($("[data-run=waiting]")).not.toBeNull();
});

test("overview dates, timeouts and metered zeroes match terminal runs only", async () => {
  const timeout = { ...completed, id: "late", usage: null, status: "failed", diagnostic: { code: "timeout", message: "超出时限" } };
  const old = { ...timeout, id: "old", finishedAt: "2026-12-21T12:00:00" };
  await mount(KumoTasks, { runs: [run, old, completed, timeout], data, initialTab: "history", initialFilter: "abnormal",
    initialDay: "2026-12-27", canCancel: true });
  expect(text()).toContain("超出时限");
  expect($(".stop")).toBeNull();
  expect(document.querySelectorAll("[data-run]")).toHaveLength(1);
  await click(".date");
  await fill("#k-filter", "timeout");
  expect($("[data-run]").dataset.run).toBe("late");
  expect(document.querySelectorAll("[data-run]")).toHaveLength(2);
  await fill("#k-filter", "failed");
  expect($(".empty").textContent).toContain("没有匹配");
  await fill("#k-filter", "metered");
  expect($(".usage").textContent).toBe("0");
  await click("[data-page=runs]");
  expect($("#k-filter").value).toBe("");
  expect($("[data-run]").dataset.run).toBe(run.id);
});

test("system, project, Agent, environment and text searches intersect and open the selected run", async () => {
  const onOpen = vi.fn();
  const runs = [run, ...["appId","projectId","agentId","environmentId","businessTitle"].map((key, i) =>
    ({ ...run, [key]: "other", id: "other-" + i }))];
  await mount(KumoTasks, { runs, data, onOpen });
  expect($(".stop")).toBeNull();
  for (const name of ["appId","projectId","agentId","environmentId"]) await fill("[name=" + name + "]", run[name]);
  await fill("#k-search", "导出");
  expect(document.querySelectorAll("[data-run]")).toHaveLength(1);
  expect($("tbody").textContent).toContain("本机环境");
  await click("[data-run]");
  expect(onOpen).toHaveBeenCalledWith(run);
  await fill("[name=appId]", "other");
  expect($("[name=projectId]").value).toBe("");
  await click(".toolbar .text");
  expect(document.querySelectorAll("[data-run]")).toHaveLength(6);
});

test("queued work is oldest first and confirmation cannot move to another row during polling", async () => {
  const onCancel = vi.fn();
  const queue = { ...run, startedAt: null, createdAt: time, status: "queued" };
  const old = { ...queue, caseId: "case-2", createdAt: "2026-12-26T12:00:00" };
  const props = await mount(KumoTasks, { runs: [queue, old], data, initialTab: "queue", canCancel: true, onCancel });
  expect($("tbody tr").textContent).toContain("时长自 " + old.createdAt);
  await click(".stop");
  expect(onCancel).not.toHaveBeenCalled();
  props.runs = [queue, { ...old, status: "running" }];
  await nextTick();
  expect($(".confirm")).toBeNull();
  await click(".stop");
  await click(".confirm .danger");
  expect(onCancel).toHaveBeenCalledExactlyOnceWith(queue);
});

test("detail exposes real failures and timestamps without leaking raw payloads or inventing tool calls", async () => {
  const failed = { ...completed, status: "failed", diagnostic: { code: "timeout", message: "已超时", stage: "execution", retryable: true },
    pid: 123, location: "local", mcpTools: ["read_policy"], request: { secret: "private text" } };
  await mount(KumoRun, { run: failed, canCancel: true });
  expect($(".problem").textContent).toContain("已超时");
  expect(text()).not.toContain(failed.id);
  expect($(".danger")).toBeNull();
  expect($("[aria-label='输入 0 · 输出 0']")).not.toBeNull();
  await click(".problem button");
  expect(document.querySelectorAll(".trace details")).toHaveLength(2);
  expect($(".trace").textContent).toContain("任务执行 · timeout");
  expect(text()).not.toContain("read_policy");
  await click(".views button:last-child");
  expect($(".technical").textContent).toContain("123");
  expect(text()).toContain(failed.id);
  expect(text()).toContain("read_policy");
  expect(text()).not.toContain("private text");
});

test("detail follows account permissions and clears confirmation on a new status or task", async () => {
  const onCancel = vi.fn(), onSession = vi.fn(), onBack = vi.fn();
  const props = await mount(KumoRun, { run, onSession, onBack, onCancel });
  expect($(".actions .danger")).toBeNull();
  expect(document.querySelectorAll(".actions button")).toHaveLength(1);
  props.canCancel = props.canSession = true;
  await nextTick();
  await click(".actions button:nth-child(2)");
  expect(onSession).toHaveBeenCalledWith(run);
  await click(".actions .danger");
  props.run = { ...run, caseId: "another" };
  await nextTick();
  expect($(".confirm")).toBeNull();
  await click(".actions .danger");
  expect(onCancel).not.toHaveBeenCalled();
  await click(".confirm .danger");
  expect(onCancel).toHaveBeenCalledExactlyOnceWith(props.run);
  await click(".actions button:first-child");
  expect(onBack).toHaveBeenCalledOnce();
});

test("a long artifact stays collapsed and preview renders escaped Markdown without links or images", async () => {
  const output = "# 动作说明\n" + "详细信息".repeat(150) + "\n<script>危险</script> ![img](https://example.org) 正文末尾";
  await mount(KumoRun, { run: { ...completed, output, artifactId: "a", version: 3 } });
  expect(text()).toContain("交付物 · v3");
  expect(text()).not.toContain("正文末尾");
  await click(".content article > button");
  expect(text()).toContain("正文末尾");
  HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  try {
    await click(".content .heading button");
    expect($("dialog[open] .markdown").textContent).toContain("正文末尾");
    expect($("dialog img,dialog script,dialog a")).toBeNull();
  } finally {
    delete HTMLDialogElement.prototype.showModal;
  }
});

test("download uses the full artifact and releases its object URL, and copy uses the unshortened ID", async () => {
  vi.useFakeTimers();
  const create = vi.fn(() => "blob:temporary"), revoke = vi.fn(), writeText = vi.fn();
  vi.stubGlobal("URL", class extends URL { static createObjectURL = create; static revokeObjectURL = revoke; });
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  const save = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  const output = "Kumo ".repeat(300);
  const id = "8661db22-056f-4b89-9d87-1dc68cd92043";
  await mount(KumoRun, { run: { ...completed, id, artifactId: id, output, version: 4 } });
  await click(".content .heading button:last-child");
  expect(create.mock.calls[0][0].size).toBe(output.length);
  expect(save.mock.instances[0].download).toContain("v4.md");
  await vi.runAllTimersAsync();
  expect(revoke).toHaveBeenCalledWith("blob:temporary");
  await click(".views button:last-child");
  await click("[aria-label='复制任务 ID']");
  expect(writeText).toHaveBeenCalledWith(id);
});

test("a finished task no longer shows the last running stage as current progress", async () => {
  const props = await mount(KumoRun, { run: { ...run, stage: "working" } });
  expect(text()).toContain("已进入执行阶段");
  props.run = { ...completed, stage: "working" };
  await nextTick();
  expect(text()).not.toContain("最近进度");
  await click(".views button:nth-child(2)");
  expect($(".trace").textContent).toContain("已完成");
  expect(text()).not.toContain("已进入执行阶段");
});
