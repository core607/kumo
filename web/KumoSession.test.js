import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp } from "vue";
import KumoSession from "./KumoSession.vue";
import KumoSessionList, { groupObjects, objectKey } from "./KumoSessionList.vue";

const row = { caseId: "case", id: "first", sessionId: "private", agentId: "analyst", status: "succeeded",
  appId: "sample", projectId: "shopdemo", node: "analysis", requirementId: "REQ-5", businessTitle: "预约提醒",
  appName: "协作台", projectName: "图书馆", nodeName: "评审", startedAt: "10:00", businessUrl: "?work=5",
  usage: { inputTokens: 12, outputTokens: 5 }, artifactId: "doc", version: 2 };
const design = { ...row, id: "second", node: "design", nodeName: "技术设计", sessionId: "other", inputArtifact: "doc",
  artifactId: "result", version: 1, startedAt: "12:30" };
const objects = groupObjects([design, row]);
const format = { label: () => "已完成", tone: () => "green", time: t => t, agentLabel: () => "分析助手" };
const data = (items, page = 1, total = items.length) => ({ items, page, pageSize: 10, total });
const $ = selector => document.querySelector(selector);
const settle = () => vi.advanceTimersByTimeAsync(0);
let app, request;
function mount(props = {}, component = KumoSession) {
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(component, { format, ...props });
  app.mount("#root");
  if ($("dialog")) $("dialog").showModal = () => { $("dialog").open = true; };
  return settle();
}
const session = props => mount({ request, base: "https://example.org/kumo/", group: objects.get(objectKey(row)), ...props });
async function click(name) {
  [...document.querySelectorAll("button")].find(el => el.textContent.trim() === name).click();
  await settle();
}
beforeEach(() => {
  vi.useFakeTimers();
  request = vi.fn();
});
afterEach(() => {
  app.unmount();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test("list displays seven local business columns without run IDs or counts", async () => {
  const onSelect = vi.fn();
  vi.stubGlobal("fetch", vi.fn());
  await mount({ objects, onSelect }, KumoSessionList);
  const values = [...document.querySelectorAll("tbody td")].map(el => el.textContent.trim());
  expect(values).toEqual(["预约提醒REQ-5", "协作台", "图书馆", "技术设计", "已完成", "34", "12:30"]);
  await click("预约提醒");
  expect(onSelect).toHaveBeenCalledWith(design);
  expect(fetch).not.toHaveBeenCalled();
});

test("one summary request per page with full text search, human decisions and permission-gated task navigation", async () => {
  const onBack = vi.fn(), onRun = vi.fn();
  const summary = { ...row, instruction: "增加提醒", output: "初稿", reviewEvents: [
    { sequence: 1, action: "return", version: 1, note: "补充范围" }, { sequence: 2, action: "approve", version: 2 }] };
  request.mockResolvedValueOnce(data([design], 1, 11)).mockResolvedValueOnce(data([summary], 2, 11))
    .mockResolvedValueOnce(data([summary]));
  await session({ canRun: true, onBack, onRun });
  expect(request).toHaveBeenCalledTimes(1);
  await click("下一页");
  expect(request.mock.calls[1][1].page).toBe(2);
  const input = $("input");
  input.value = "范围";
  input.dispatchEvent(new Event("input"));
  await click("搜索");
  expect(request.mock.calls[2][1]).toEqual({ caseId: "case", id: "second", page: 1, query: "范围", node: "", sessionId: "" });
  expect(request.mock.calls.every(([path]) => path === "/sessions/search")).toBe(true);
  expect($(".decision").textContent).toContain("退回修改 · v1");
  expect($(".decision:last-of-type").textContent).toContain("人工批准 · v2");
  expect($("a").href).toBe("https://example.org/kumo/?work=5");
  await click("查看详情");
  expect(onRun).toHaveBeenCalledWith(summary);
  await click("返回会话管理");
  expect(onBack).toHaveBeenCalledOnce();
});

test("node selection scopes conversations, cancels old reads and rejects a different project", async () => {
  let finish;
  request.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
    .mockResolvedValueOnce(data([{ ...row, output: "当前摘要" }]))
    .mockResolvedValueOnce(data([{ ...row, projectId: "other", output: "错误摘要" }]));
  await session();
  const node = $("select");
  node.value = "analysis";
  node.dispatchEvent(new Event("change"));
  await settle();
  expect(request.mock.calls[0][2].aborted).toBe(true);
  finish(data([design]));
  await settle();
  expect($(".reply").textContent).toContain("当前摘要");
  expect($(".session").textContent).not.toContain("查看详情");
  const select = $("select[aria-label=会话]");
  expect(select.options).toHaveLength(2);
  select.selectedIndex = 1;
  select.dispatchEvent(new Event("change"));
  await settle();
  expect(request.mock.calls[2][1]).toMatchObject({ node: "analysis", sessionId: "private" });
  expect($("[role=alert]").textContent).toContain("不符");
  expect($(".session").textContent).not.toContain("错误摘要");
});

test("only a selected document is fetched, checked against its pinned version and downloaded as text", async () => {
  request.mockResolvedValueOnce(data([design])).mockResolvedValueOnce({ ...row, version: 3, output: "后续版本" })
    .mockResolvedValueOnce({ ...row, output: "# 已批稿\n<img src=x>" });
  await session({ focus: design });
  expect(request.mock.calls[0][1]).toMatchObject({ node: "design", sessionId: "other" });
  await click("引用文档 v2");
  expect(request.mock.calls[1][0]).toBe("/runs/case/first");
  expect($("dialog").textContent).toContain("版本不符");
  expect($("dialog").textContent).not.toContain("后续版本");
  await click("重试");
  expect($(".markdown h1").textContent).toBe("已批稿");
  expect($("img")).toBeNull();
  const save = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  vi.stubGlobal("URL", { createObjectURL: vi.fn(() => "blob:test"), revokeObjectURL: vi.fn() });
  await click("下载");
  expect(save.mock.instances[0].download).toBe("Kumo-v2.md");
  expect(URL.revokeObjectURL).toHaveBeenCalledWith("blob:test");
});

test("session search matches an explicit title, short display code and stable object ID", async () => {
  const requirementId = "a1234567-1234-1234-1234-123456789abc";
  const record = { ...row, requirementId, businessCode: "REQ-A12345", agentName: "历史助手" };
  await mount({ objects: groupObjects([record]) }, KumoSessionList);
  for (const text of ["预约", "req-a12345", requirementId, "历史助手"]) {
    $("#k-search").value = text;
    $("#k-search").dispatchEvent(new Event("input"));
    await settle();
    expect($("tbody td").textContent.trim()).toBe("预约提醒REQ-A12345");
  }
});
