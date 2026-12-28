import {StrictMode} from "react";
import {afterEach, beforeEach, expect, test, vi} from "vitest";
import {act, cleanup, fireEvent, render, screen, waitFor} from "@testing-library/react";
import Review from "./Review.jsx";

const empty = {version: 0, approved: 0, feedback: "", drafts: [], runs: []};
const v1 = {...empty, version: 1, drafts: [{version: 1, text: "金额"}],
  runs: [{id: "1", action: "draft", status: "succeeded"}]};
const ask = {...v1, runs: [...v1.runs,
  {id: "2", action: "ask", status: "succeeded", instruction: "能否增加手机号？", output: "不能"}]};
const returned = {...ask, feedback: "去掉金额"};
const revised = {...returned, version: 2, drafts: [...v1.drafts, {version: 2, text: "限 500 条"}],
  runs: [...ask.runs, {id: "3", action: "revise", status: "succeeded", instruction: "500 条"}]};
const approved = {...revised, approved: 2};
const design = {...approved, runs: [...approved.runs,
  {id: "4", action: "design", status: "succeeded", role: "designer", output: "字段",
    inputVersion: 2, inputText: "限 500 条"}]};
const response = body => ({ok: true, json: async () => body});
const button = name => screen.findByRole("button", {name});
const writes = () => fetch.mock.calls.filter(([, options]) => options.method === "POST")
  .map(([path, options]) => [path, options.body.toString()]);

beforeEach(() => {
  vi.stubGlobal("fetch", vi.fn());
  Element.prototype.scrollIntoView = vi.fn();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  delete Element.prototype.scrollIntoView;
});

test("six steps survive strict mode, refresh and a double-click without automatic approval", async () => {
  let state = empty;
  const snapshots = [v1, ask, returned, revised, approved, design];
  fetch.mockImplementation(async path => {
    if (path !== "/api/case") state = snapshots.shift();
    return response(state);
  });
  const page = render(<StrictMode><Review /></StrictMode>);
  await waitFor(() => expect(document.querySelector("#next").disabled).toBe(false));
  fireEvent.click(await button("起草需求"));
  fireEvent.click(await button("发起追问"));
  await button("退回修改");
  page.unmount();
  render(<Review />);
  await button("退回修改");
  expect(screen.getByText("不能")).toBeTruthy();
  expect(document.querySelectorAll("#drafts article")).toHaveLength(1);
  fireEvent.click(await button("退回修改"));
  fireEvent.click(await button("生成修订稿"));
  fireEvent.click(await button("批准 v2"), {detail: 2});
  expect(writes()).toHaveLength(4);
  fireEvent.click(await button("批准 v2"));
  fireEvent.click(await button("生成技术设计"));
  fireEvent.click(await button("查看技术设计"));
  expect(writes()).toEqual([
    ["/runs", "action=draft&version=0"], ["/runs", "action=ask&version=1"],
    ["/api/review", "action=return&version=1"], ["/runs", "action=revise&version=1"],
    ["/api/review", "action=approve&version=2"], ["/runs", "action=design&version=2"],
  ]);
  expect(document.querySelector("#design details[open] p").textContent).toBe("限 500 条");
  expect(document.querySelectorAll("#runs details")).toHaveLength(4);
});

test("a conflict requires a fresh read and never repeats the write", async () => {
  fetch.mockResolvedValueOnce(response(revised))
    .mockResolvedValueOnce({ok: false, json: async () => ({error: "请刷新进度"})})
    .mockResolvedValueOnce(response(approved));
  render(<Review />);
  const approve = await button("批准 v2");
  approve.focus();
  fireEvent.click(approve);
  await waitFor(() => expect(screen.getByRole("alert").textContent).toBe("请刷新进度"));
  expect(approve.disabled).toBe(true);
  expect(document.activeElement).toBe(await button("刷新进度"));
  fireEvent.click(await button("刷新进度"));
  await button("生成技术设计");
  expect(writes()).toHaveLength(1);
});

test("polling a pending run only reads and exposes failure without dispatching again", async () => {
  const result = status => response({...empty, runs: [{id: "1", action: "draft", status}]});
  fetch.mockResolvedValueOnce(result("running")).mockResolvedValueOnce(result("failed"));
  render(<Review />);
  expect((await button("运行中…")).disabled).toBe(true);
  fireEvent.click(await button("查看运行记录"));
  expect(document.querySelector(".failed-run").open).toBe(true);
  expect(writes()).toEqual([]);
});

test("an abandoned response cannot replace a later snapshot", async () => {
  const late = Promise.withResolvers();
  fetch.mockReturnValueOnce(late.promise).mockResolvedValueOnce(response(approved));
  render(<StrictMode><Review /></StrictMode>);
  await button("生成技术设计");
  expect(fetch.mock.calls[0][1].signal.aborted).toBe(true);
  await act(async () => late.resolve(response(empty)));
  expect(screen.getByRole("button", {name: "生成技术设计"})).toBeTruthy();
});
