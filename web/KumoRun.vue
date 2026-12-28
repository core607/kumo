<script>
const code = value => /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(value)
  ? "REQ-" + value.slice(0,6).toUpperCase() : value;
export function systemName(run) {
  return run.appName || run.appId || (run.action === "invoke" ? "直接调用" : "固定示例");
}
export function businessName(run) {
  return code(run.businessTitle?.trim() || run.requirementId) || systemName(run);
}
export function environment(run, format) {
  return run.environmentName || format.environmentLabel?.(run) || run.environmentId || "—";
}
export function elapsed(run, format) {
  return format.duration(run.status === "queued" ? { ...run, startedAt: run.createdAt || run.startedAt } : run);
}
</script>

<script setup>
import { computed, nextTick, ref, watch } from "vue";
import { ArrowLeft, Copy, Download, Eye, MessagesSquare, X } from "@lucide/vue";
import { abnormal, tokens } from "./KumoOverview.vue";
import Document from "./Document.vue";
import KumoBindings from "./KumoBindings.vue";

const props = defineProps({ run: Object, format: Object, canCancel: Boolean, canSession: Boolean });
const emit = defineEmits(["back", "cancel", "session"]);
const view = ref("任务内容"), confirming = ref(false), feedback = ref("");
const preview = ref(null), documentKey = ref(""), expanded = ref({});
const cancellable = computed(() => props.canCancel && ["running", "queued"].includes(props.run.status));
const phase = { startup: "环境启动", execution: "任务执行", model: "模型调用", cleanup: "资源回收", recovery: "服务恢复" };
const errorStage = computed(() => {
  const d = props.run.diagnostic;
  return d && [phase[d.stage] || d.stage, d.code].filter(Boolean).join(" · ");
});
const timeline = computed(() => {
  const r = props.run;
  const queued = r.status === "queued";
  const error = [errorStage.value, r.diagnostic?.message].filter(Boolean).join(" · ");
  return [
    [r.createdAt || (queued && r.startedAt), "受理任务", systemName(r) + " · " + props.format.operation(r)],
    [!queued && r.startedAt, "开始执行", props.format.agentLabel(r) + " · " + environment(r, props.format)],
    [r.dispatch?.jobCreatedAt, "Job 已创建", r.dispatch?.jobName],
    [r.dispatch?.podReadyAt, "Pod 已就绪", r.dispatch?.podName],
    [r.dispatch?.startedAt, "Worker 已启动", "已收到启动事件"],
    [r.dispatch?.workingAt, "Worker 开始处理", "已收到执行事件"],
    [r.finishedAt, props.format.label(r), error || (r.artifactId ? "生成交付物" : "执行结束")],
  ].filter(([time]) => time).sort((a,b) => Date.parse(a[0]) - Date.parse(b[0]));
});
const progress = computed(() => {
  const r = props.run;
  if (r.status !== "running" && r.status !== "queued") return "";
  return ({ started: "已启动", working: "已进入执行阶段", queued: "等待调度" })[r.stage] || r.stage;
});
const durationDetails = computed(() => {
  const { createdAt, startedAt, finishedAt, status } = props.run;
  const details = [];
  if (createdAt) details.push("受理 " + props.format.time(createdAt));
  if (startedAt && status !== "queued") details.push("开始 " + props.format.time(startedAt));
  if (createdAt && startedAt && status !== "queued") {
    const wait = Date.parse(startedAt) - Date.parse(createdAt);
    if (wait >= 0) details.push("等待 " + wait + " ms");
  }
  if (finishedAt) details.push("结束 " + props.format.time(finishedAt));
  details.push((status === "queued" ? "已等待 " : "运行耗时 ") + elapsed(props.run, props.format));
  return details.join(" · ");
});
const usage = computed(() => tokens(props.run));
const tokenDetails = computed(() => usage.value == null ? "未记录用量" :
  "输入 " + props.run.usage.inputTokens.toLocaleString() + " · 输出 " + props.run.usage.outputTokens.toLocaleString());
const sections = computed(() => {
  const r = props.run;
  return [
    { key: "instruction", name: "用户指令", text: r.instruction },
    { key: "input", name: "输入材料", version: r.inputVersion, text: r.inputText },
    { key: "output", name: r.artifactId ? "执行结果 · 交付物" : "执行结果", version: r.version,
      text: r.output === r.diagnostic?.message ? "" : r.output },
  ].filter(item => item.text || (item.key === "output" && r.artifactId));
});
const reading = computed(() => sections.value.find(s => s.key === documentKey.value));
const long = text => text && (text.length > 400 || text.split("\n", 9).length > 8);
const excerpt = text => text.slice(0, 400).split("\n", 7).join("\n") + "…";
function showDocument(item) {
  documentKey.value = item.key;
  nextTick(() => preview.value?.showModal());
}
function download(item) {
  const url = URL.createObjectURL(new Blob([item.text], { type: "text/plain;charset=utf-8" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = item.name + (item.version ? "-v" + item.version : "") + ".md";
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 0);
}
const technical = computed(() => {
  const r = props.run;
  return [
    ["任务 ID", r.id], ["尝试 ID", r.attemptId], ["会话 ID", r.sessionId], ["批次 ID", r.caseId !== r.sessionId && r.caseId],
    ["来源 ID", r.sourceId !== r.sessionId && r.sourceId !== r.caseId && r.sourceId], ["Agent ID", r.agentId], ["环境 ID", r.environmentId],
    ["输入引用", r.inputArtifact], ["交付物 ID", r.artifactId],
    ...(r.location === "kubernetes" ? [["集群", r.clusterName], ["命名空间", r.namespace], ["Job", r.dispatch?.jobName || r.jobName],
      ["Job UID", r.dispatch?.jobUid], ["Pod", r.dispatch?.podName || r.podName], ["Pod UID", r.dispatch?.podUid]] :
      [["PID", r.pid]]),
  ].filter(([, value]) => value);
});
// Summarize public metadata only. Never stringify a raw request, prompt, tool argument or provider response.
const summaries = computed(() => {
  const { action, node, agentVersion, environmentVersion, timeoutSeconds, inputVersion, status, stage, diagnostic, version } = props.run;
  return [
    ["请求摘要", { action, node, agentVersion, environmentVersion, timeoutSeconds, inputVersion }],
    ["响应摘要", { status, stage, code: diagnostic?.code, retryable: diagnostic?.retryable, version, tokens: usage.value }],
  ];
});
async function copy(label, value) {
  try {
    await navigator.clipboard.writeText(String(value));
    feedback.value = "已复制" + label;
  } catch {
    feedback.value = "无法访问剪贴板，请选中文本手动复制。";
  }
}
function cancel() {
  if (!confirming.value || !cancellable.value) return;
  confirming.value = false;
  emit("cancel", props.run);
}
watch(() => [props.run.caseId, props.run.id].join("/"), () => {
  preview.value?.close();
  view.value = "任务内容";
  documentKey.value = feedback.value = "";
  expanded.value = {};
  confirming.value = false;
});
watch([() => props.run.status, cancellable], () => { confirming.value = false; });
</script>

<template>
  <div class="run-page" @keydown.esc="confirming = false">
    <section class="intro">
      <div class="actions">
        <button class="text" @click="emit('back')"><ArrowLeft />返回</button>
        <button v-if="canSession && run.sessionId" @click="emit('session',run)"><MessagesSquare />查看会话</button>
        <button v-if="cancellable && !confirming" class="danger" @click="confirming = true">取消任务</button>
      </div>
      <div class="heading"><h2>{{ businessName(run) }}</h2><span class="badge" :class="format.tone(run)">{{ format.label(run) }}</span></div>
      <div v-if="confirming && cancellable" class="confirm">
        确定取消本次执行吗？
        <button @click="confirming = false">保留任务</button><button class="danger" @click="cancel">确认取消</button>
      </div>
      <div v-if="abnormal(run)" class="problem" role="alert">
        <div><b>{{ run.diagnostic?.message || "执行异常，原因未记录。" }}</b>
          <p v-if="run.diagnostic">{{ errorStage }} · {{ run.diagnostic.retryable ? "可重试" : "不建议直接重试" }}</p></div>
        <button @click="view = '执行轨迹'">查看执行轨迹</button>
      </div>
      <dl class="facts">
        <div><dt>接入系统</dt><dd>{{ systemName(run) }}</dd></div>
        <div><dt>所属项目</dt><dd>{{ run.projectName || run.projectId || "—" }}</dd></div>
        <div><dt>业务编号</dt><dd>{{ code(run.requirementId) || "—" }}</dd></div>
        <div><dt>业务节点</dt><dd>{{ run.nodeName || run.node || "—" }}</dd></div>
        <div><dt>执行 Agent</dt><dd>{{ format.agentLabel(run) }}</dd></div>
        <div><dt>执行环境</dt><dd>{{ environment(run,format) }}</dd></div>
        <div><dt>模型</dt><dd>{{ run.modelName || run.model || "—" }}</dd></div>
        <div v-if="progress"><dt>最近进度</dt><dd>{{ progress }}</dd></div>
        <div><dt>{{ run.status === "queued" ? "入队时间" : "开始时间" }}</dt>
          <dd>{{ format.time(run.status === "queued" ? run.createdAt || run.startedAt : run.startedAt) }}</dd></div>
        <div><dt>结束时间</dt><dd>{{ format.time(run.finishedAt) }}</dd></div>
        <div><dt>{{ run.status === "queued" ? "已等待" : "运行耗时" }}</dt>
          <dd tabindex="0" :aria-label="durationDetails">{{ elapsed(run,format) }}<span>{{ durationDetails }}</span></dd></div>
        <div><dt>Token 用量</dt>
          <dd tabindex="0" :aria-label="tokenDetails">{{ usage?.toLocaleString() ?? "—" }}<span>{{ tokenDetails }}</span></dd></div>
      </dl>
    </section>
    <section>
      <div class="views" role="group" aria-label="任务详情">
        <button v-for="name in ['任务内容','执行轨迹','技术信息']" :key="name" :aria-pressed="name === view"
                @click="view = name">{{ name }}</button>
      </div>
      <div v-if="view === '任务内容'" class="content">
        <p v-if="!sections.length">暂无可展示的任务内容。</p>
        <article v-for="item in sections" :key="item.key">
          <div class="heading"><h3>{{ item.name }}<template v-if="item.version"> · v{{ item.version }}</template></h3>
            <template v-if="item.text">
              <button class="text" @click="showDocument(item)"><Eye />预览</button>
              <button class="text" @click="download(item)"><Download />下载</button>
            </template>
          </div>
          <pre v-if="item.text">{{ long(item.text) && !expanded[item.key] ? excerpt(item.text) : item.text }}</pre>
          <button v-if="long(item.text)" class="text" :aria-expanded="!!expanded[item.key]" @click="expanded[item.key] = !expanded[item.key]">
            {{ expanded[item.key] ? "收起" : "展开全文" }}
          </button>
        </article>
      </div>
      <div v-else-if="view === '执行轨迹'" class="trace">
        <details v-for="[at, title, message] in timeline" :key="title">
          <summary><time :datetime="at">{{ format.time(at) }}</time>{{ title }}</summary>
          <p>{{ message }}</p>
        </details>
        <p v-if="!timeline.length">未记录带时间的执行事件。</p>
        <p v-if="progress">最近进度 · {{ progress }}</p>
      </div>
      <div v-else class="technical">
        <p role="status">{{ feedback }}</p>
        <dl>
          <template v-for="[label, value] in technical" :key="label">
            <dt>{{ label }}</dt>
            <dd class="mono"><span>{{ value }}</span><button :aria-label="'复制' + label" @click="copy(label, value)"><Copy /></button></dd>
          </template>
          <dt>执行方式</dt><dd>{{ { local: "本机进程", kubernetes: "Kubernetes Job" }[run.location] || run.location || "—" }}</dd>
          <dt>执行引擎</dt><dd>{{ run.engineName || "—" }}{{ run.engineVersion ? " · v" + run.engineVersion : "" }}</dd>
          <dt>调用方式</dt><dd>{{ run.provider || "—" }}</dd>
        </dl>
        <template v-if="run.skills?.length || run.mcpTools?.length">
          <h3>本次允许使用的能力</h3><KumoBindings :model-value="run" compact />
        </template>
        <details v-for="[name, fields] in summaries" :key="name"><summary>{{ name }}</summary>
          <pre>{{ JSON.stringify(fields,null,2) }}</pre>
        </details>
      </div>
    </section>
    <dialog v-if="reading" ref="preview" aria-labelledby="document-title" @close="documentKey = ''">
      <header><h2 id="document-title">{{ reading.name }}</h2>
        <button class="text" @click="download(reading)"><Download />下载</button>
        <button aria-label="关闭预览" @click="preview.close()"><X /></button></header>
      <Document :text="reading.text" />
    </dialog>
  </div>
</template>

<style scoped>
.run-page { container: runpage / inline-size; display: grid; gap: 14px; overflow-wrap: anywhere; }
section { min-width: 0; padding: 16px 22px; background: white; border: 1px solid var(--line); border-radius: 10px; }
.heading, .actions, .problem { flex-wrap: wrap; }
.actions button:first-child { margin-right: auto; }
.intro .heading { margin-block: 14px; }
h2 { font-size: 21px; }
.problem { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.problem p { font-size: 13px; }
.facts { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 16px; }
dt { font-size: 13px; color: #566980; }
dd { font-variant-numeric: tabular-nums; }
dd[tabindex] { position: relative; cursor: help; text-decoration: underline dotted #8ca1be; text-underline-offset: 4px; }
dd[tabindex] span {
  position: absolute; z-index: 2; bottom: calc(100% + 6px); right: 0; display: none; width: min(275px,90cqw);
  background: #192a43; color: white; font-size: 13px; padding: 9px 12px; border-radius: 7px;
}
dd[tabindex]:is(:hover,:focus) span { display: block; }
.views { display: flex; gap: 20px; border-bottom: 1px solid var(--line); margin-bottom: 14px; }
.views button { border: none; border-bottom: 3px solid transparent; border-radius: 0; padding: 0 3px 12px; font-size: 15px; }
.views [aria-pressed=true] { color: var(--blue); border-color: currentColor; font-weight: 600; }
article + article { margin-top: 18px; }
article pre { background: #f5f8fd; padding: 14px 16px; border-radius: 7px; line-height: 1.75; }
.trace time { color: #536987; margin-right: 1.4em; }
.trace p, details pre { margin-block: 12px; }
.technical dl { align-items: center; }
.technical dd.mono { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.technical button { padding: 6px; flex-shrink: 0; }
dialog { margin: auto; width: min(850px,96%); height: 85%; border-radius: 12px; }
@container runpage (max-width: 800px) {
  .facts { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .facts div:nth-last-child(2) span { left: 0; right: auto; }
}
@container runpage (max-width: 500px) {
  section { padding: 12px; }
  .views { justify-content: space-between; gap: 0; }
  .views button { font-size: 14px; }
  .actions { gap: 6px; }
  .actions button { padding-inline: 4px; font-size: 13px; }
  .technical dl { grid-template-columns: minmax(0,1fr); gap: 4px; }
  dialog header { flex-wrap: wrap; }
}
</style>
