import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createApp, nextTick } from "vue";
import App from "./App.vue";

const $ = selector => document.querySelector(selector);
const settle = async () => {
  await vi.advanceTimersByTimeAsync(0);
  await nextTick();
};
let app, snapshot, posts;

beforeEach(() => {
  vi.useFakeTimers();
  document.body.innerHTML = '<div id="app"></div>';
  snapshot = { caseId: "case-A", version: 0, feedback: "", approved: 0, drafts: [], runs: [] };
  posts = [];
  vi.stubGlobal("fetch", vi.fn(async (url, options) => {
    if (options.method === "POST") {
      posts.push([url, options.body.toString()]);
      return Response.json({}, { status: 202 });
    }
    expect(url).toBe("/api/case");
    return Response.json(snapshot);
  }));
  app = createApp(App);
});

afterEach(() => {
  app?.unmount();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

async function mount() {
  app.mount("#app");
  await settle();
}

async function click(label) {
  const button = $("#next");
  expect(button.textContent).toBe(label);
  expect(button.disabled).toBe(false);
  button.click();
  await settle();
}

test("the handoff uses the server version at each step and shows the actual worker input", async () => {
  await mount();
  expect($("#empty").textContent).toContain("等待起草");
  snapshot.version = 1;
  snapshot.drafts.push({ version: 1, text: "订单号、金额" });
  snapshot.runs.push({ id: "1", action: "draft", status: "succeeded" });
  await click("起草需求");
  snapshot.runs.push({ id: "2", action: "ask", status: "succeeded", instruction: "追问", output: "<b>原稿不变</b>" });
  await click("发起追问");
  expect($("#messages").textContent).toContain("<b>原稿不变</b>");
  expect($("#messages b")).toBeNull();
  snapshot.feedback = "去掉金额";
  await click("退回修改");
  snapshot.version = 2;
  snapshot.drafts.push({ version: 2, text: "订单号，500 条" });
  snapshot.runs.push({ id: "3", action: "revise", status: "succeeded" });
  await click("生成修订稿");
  $("#next").dispatchEvent(new MouseEvent("click", { detail: 2 }));
  await settle();
  expect(posts).toHaveLength(4);
  expect($("#status").textContent).toBe("待批准");
  expect($("#drafts article.previous p").textContent).toBe("订单号、金额");
  snapshot.approved = 2;
  await click("批准 v2");
  expect($("#count").textContent).toBe("3 次");
  snapshot.runs.push({ id: "4", role: "designer", action: "design", status: "succeeded",
    pid: 45, output: "技术方案", inputVersion: 2, inputText: "实际交接内容" });
  await click("生成技术设计");
  $("#design details").scrollIntoView = vi.fn();
  await click("查看技术设计");
  expect($("#design details").open).toBe(true);
  expect($("#design details p").textContent).toBe("实际交接内容");
  expect($("#runs").textContent).toContain("本地 PID 45");
  expect(posts).toEqual([
    ["/runs", "action=draft&version=0&caseId=case-A"], ["/runs", "action=ask&version=1&caseId=case-A"],
    ["/api/review", "action=return&version=1&caseId=case-A"], ["/runs", "action=revise&version=1&caseId=case-A"],
    ["/api/review", "action=approve&version=2&caseId=case-A"], ["/runs", "action=design&version=2&caseId=case-A"],
  ]);
});

test("held Enter cannot approve after revision or launch design after approval", async () => {
  snapshot.version = 1;
  snapshot.feedback = "去掉金额";
  await mount();
  const button = $("#next");
  button.focus();
  async function enter(repeat = false) {
    const event = new KeyboardEvent("keydown", { key: "Enter", repeat, cancelable: true });
    // Simulate the browser's default button activation only for uncancelled keydowns.
    if (button.dispatchEvent(event)) button.click();
    await settle();
  }
  snapshot.version = 2;
  await enter();
  await enter(true);
  expect(posts.map(([, body]) => body)).toEqual(["action=revise&version=1&caseId=case-A"]);
  expect(button.textContent).toBe("批准 v2");
  snapshot.approved = 2;
  await enter();
  await enter(true);
  expect(posts).toHaveLength(2);
  expect(posts[1][1]).toBe("action=approve&version=2&caseId=case-A");
  expect(button.textContent).toBe("生成技术设计");
  await enter();
  expect(posts[2][1]).toBe("action=design&version=2&caseId=case-A");
});

test("a poll cannot switch to a different case without explicit refresh", async () => {
  snapshot.runs = [{ id: "1", action: "draft", status: "running" }];
  await mount();
  snapshot.caseId = "case-B";
  snapshot.runs = [];
  await vi.advanceTimersByTimeAsync(1600);
  expect(fetch).toHaveBeenCalledTimes(2);
  expect($("#error").textContent).toContain("案例已切换");
  expect($("#next").disabled).toBe(true);
  expect(document.body.textContent).toContain("case-A");
  $("#refresh").click();
  await settle();
  expect(document.body.textContent).toContain("case-B");
  await click("起草需求");
  expect(posts).toEqual([["/runs", "action=draft&version=0&caseId=case-B"]]);
});

test("an interrupted question stays visible without blocking later steps", async () => {
  snapshot.version = 1;
  snapshot.drafts = [{ version: 1, text: "旧稿" }];
  snapshot.runs = [{ id: "1", action: "draft", status: "succeeded" },
    { id: "2", action: "ask", status: "failed", output: "未确认" }];
  await mount();
  expect($("#messages").textContent).toContain("追问失败");
  snapshot.feedback = "去掉金额";
  await click("退回修改");
  snapshot.version = 2;
  snapshot.runs.push({ id: "3", action: "revise", status: "succeeded" });
  await click("生成修订稿");
  snapshot.approved = 2;
  await click("批准 v2");
  snapshot.runs.push({ id: "4", action: "design", status: "succeeded", output: "技术方案" });
  await click("生成技术设计");
  expect($("#caption").textContent).toBe("交接完成");
  expect($("#design").textContent).toContain("技术方案");
  expect($(".failed-run").textContent).toContain("未确认");
});

test("the failure action opens the blocking attempt rather than an earlier question", async () => {
  snapshot.version = 1;
  snapshot.feedback = "去掉金额";
  snapshot.runs = [{ id: "2", action: "ask", status: "failed" },
    { id: "3", action: "revise", status: "failed" }];
  await mount();
  const [question, revision] = document.querySelectorAll(".failed-run");
  revision.scrollIntoView = vi.fn();
  await click("查看运行记录");
  expect(question.open).toBe(false);
  expect(revision.open).toBe(true);
});

test("a stale page requires explicit refresh and never retries a write", async () => {
  await mount();
  fetch.mockResolvedValueOnce(Response.json({ error: "版本不匹配，请刷新进度" }, { status: 409 }));
  $("#next").focus();
  await click("起草需求");
  expect($("#error").textContent).toBe("版本不匹配，请刷新进度");
  expect($("#next").disabled).toBe(true);
  expect(document.activeElement).toBe($("#refresh"));
  snapshot.version = 1;
  snapshot.feedback = "去掉金额";
  $("#refresh").click();
  await settle();
  expect($("#next").textContent).toBe("生成修订稿");
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(["/api/case", "/runs", "/api/case"]);
});

test("polling stops after a failed run and its details remain accessible", async () => {
  snapshot.runs.push({ id: "1", status: "running", action: "draft" });
  await mount();
  expect($("#next").disabled).toBe(true);
  snapshot.runs[0].status = "failed";
  await vi.advanceTimersByTimeAsync(1200);
  expect(fetch).toHaveBeenCalledTimes(2);
  $(".failed-run").scrollIntoView = vi.fn();
  await click("查看运行记录");
  expect($(".failed-run").open).toBe(true);
});

test("unmount cancels pending polling", async () => {
  snapshot.runs.push({ id: "1", status: "running", action: "draft" });
  await mount();
  app.unmount();
  app = null;
  await vi.advanceTimersByTimeAsync(1200);
  expect(fetch).toHaveBeenCalledTimes(1);
});
