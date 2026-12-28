// Legacy records keep the provider present at execution, even after an engine is renamed.
const sources = new Map([
  ["offline", { name: "JVM 离线模板", test: "离线模板", fullText: true }],
  ["python-probe", { name: "Python 测试替身", test: "Python 测试替身", fullText: true }],
  ["codebuddy-mock", { name: "CodeBuddy SDK · 模拟端点", test: "模拟端点" }],
  ["codebuddy", { name: "CodeBuddy SDK · 外部模型", instructions: true }],
  ["custom", { name: "自定义 Worker", instructions: true }],
]);

export function executionSource(item) {
  const source = sources.get(item.provider);
  return { name: item.engineName || source?.name || "来源未记录", test: source?.test || "",
    instructions: item.supportsRevision ?? source?.instructions ?? false,
    fullText: item.supportsRevision === false || !!source?.fullText, mayBill: !source?.test };
}

export const testLabel = item => executionSource(item).test;
