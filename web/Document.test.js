import { afterEach, expect, test } from "vitest";
import { createApp } from "vue";
import Document from "./Document.vue";

let app;
const $ = selector => document.querySelector(selector);
function mount(component, props) {
  document.body.innerHTML = '<div id="app"></div>';
  app = createApp(component, props);
  app.mount("#app");
}
afterEach(() => app.unmount());

test("renders the draft as Markdown without activating HTML, links or assets", () => {
  const text = [
    "## 业务背景", "- 订单导出", "", "| 场景 | 预期 |", "|---|---|", "| 201 条 | **拒绝** |", "",
    "<img src=x>", "![插图](https://example.org/img)", "[链接](https://example.org)",
    "[内容](javascript:alert(1))", "<https://example.org>",
  ].join("\n");
  mount(Document, { text });
  expect($("h2").textContent).toBe("业务背景");
  expect($("li").textContent).toBe("订单导出");
  expect($("td strong").textContent).toBe("拒绝");
  expect($("img, a, script")).toBeNull();
  expect($(".markdown").textContent).toContain("<img src=x>");
});
