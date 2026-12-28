import { expect, it } from "vitest";
import { executionSource } from "./executionSource.js";

it("honors revision capability for a different harness without assuming a vendor", () => {
  expect(executionSource({ provider: "custom", engineName: "企业引擎" })).toMatchObject({
    name: "企业引擎", instructions: true, mayBill: true });
  expect(executionSource({ provider: "custom", supportsRevision: false }).instructions).toBe(false);
  expect(executionSource({ provider: "other", supportsRevision: true }).instructions).toBe(true);
  expect(executionSource({ provider: "offline" })).toMatchObject({ fullText: true, mayBill: false });
  expect(executionSource({})).toMatchObject({ instructions: false, name: "来源未记录" });
});
