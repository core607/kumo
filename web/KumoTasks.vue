<script setup>
import { computed, reactive, ref, watch } from "vue";
import { FileText, Inbox, Search, X } from "@lucide/vue";
import { abnormal, dayOf, tokens } from "./KumoOverview.vue";
import { businessName, systemName, environment, elapsed } from "./KumoRun.vue";

const props = defineProps({
  runs: Array, format: Object, data: Object, initialTab: String, initialFilter: String, initialDay: String, canCancel: Boolean,
});
const emit = defineEmits(["open", "cancel"]);
const tabs = { runs: "运行中", queue: "排队中", history: "已结束" };
const dates = { all: "提交时间", runs: "开始时间", queue: "入队时间", history: "结束时间" };
const durations = { all: "耗时", runs: "已运行", queue: "已等待", history: "耗时" };
const timestamp = r => ({ all: r.createdAt || r.startedAt, runs: r.startedAt, queue: r.createdAt || r.startedAt, history: r.finishedAt })[tab.value];
const tab = ref("runs"), query = ref(""), filter = ref(""), day = ref("");
const selected = reactive({});
const confirming = ref("");
const key = r => JSON.stringify([r.caseId, r.id, r.status]);
const agent = r => r.agentId || r.role;
const app = r => r.appId || (r.action === "invoke" ? ":direct" : ":example");
const envName = r => props.data.environments?.find(e =>
  e.id === r.environmentId && e.version === r.environmentVersion)?.name || environment(r, props.format);
const groups = computed(() => {
  const groups = { runs: [], queue: [], history: [], all: props.runs };
  for (const r of props.runs) {
    if (r.status === "queued") groups.queue.push(r);
    else if (["running", "cancelling"].includes(r.status)) groups.runs.push(r);
    else groups.history.push(r);
  }
  const end = r => Date.parse(r.finishedAt || r.startedAt || r.createdAt) || 0;
  groups.history.sort((a, b) => end(b) - end(a));
  groups.queue.reverse();
  return groups;
});
const facets = [
  ["appId", "接入系统", app, systemName],
  ["projectId", "所属项目", r => r.projectId, r => r.projectName || r.projectId],
  ["agentId", "Agent", agent, r => props.format.agentName(r)],
  ["environmentId", "执行环境", r => r.environmentId, envName],
];
const choices = computed(() => facets.map(([id, title, value, name]) => {
  const options = new Map();
  for (const r of props.runs) {
    if (id === "projectId" && selected.appId && selected.appId !== app(r)) continue;
    const code = value(r);
    if (code && !options.has(code)) options.set(code, name(r));
  }
  return { id, title, options };
}));
const statuses = computed(() => {
  const { running, queued, cancelling, ...ended } = props.format.statuses;
  if (tab.value === "all") return props.format.statuses;
  return tab.value === "runs" ? { running, cancelling } : { ...ended, abnormal: "异常任务", metered: "有 Token 记录" };
});
const rows = computed(() => {
  const text = query.value.trim().toLowerCase();
  return groups.value[tab.value].filter(r => {
    if (day.value && dayOf(r.finishedAt) !== day.value) return false;
    const status = r.status === "failed" && r.diagnostic?.code === "timeout" ? "timeout" : r.status;
    if (filter.value === "abnormal" ? !abnormal(r) : filter.value === "metered" ? tokens(r) == null :
        filter.value && status !== filter.value) return false;
    if (facets.some(([id, , field]) => selected[id] && selected[id] !== field(r))) return false;
    return !text || [businessName(r), r.id, r.caseId, r.sessionId, r.attemptId, r.sourceId, r.requirementId, r.businessCode, r.artifactId,
      r.appId, systemName(r), r.projectId, r.projectName, r.node, r.nodeName, agent(r), props.format.agentLabel(r),
      r.environmentId, envName(r), r.diagnostic?.message].join(" ").toLowerCase().includes(text);
  });
});
const filtered = computed(() => query.value || filter.value || day.value || Object.values(selected).some(Boolean));
function clear() {
  query.value = filter.value = day.value = confirming.value = "";
  for (const [id] of facets) selected[id] = "";
}
watch(() => [props.initialTab, props.initialFilter, props.initialDay], ([page, status, date]) => {
  clear();
  tab.value = page || "runs";
  filter.value = status || "";
  day.value = date || "";
}, { immediate: true });
function switchTab(page) {
  if (tab.value === page) return;
  tab.value = page;
  filter.value = day.value = confirming.value = "";
}
watch([rows, () => props.canCancel], () => {
  if (!props.canCancel || !rows.value.some(r => key(r) === confirming.value)) confirming.value = "";
});
function cancel(r) {
  if (confirming.value !== key(r) || !props.canCancel || !["queued", "running"].includes(r.status)) return;
  confirming.value = "";
  emit("cancel", r);
}
</script>

<template>
  <div class="run-list" @keydown.esc="confirming = ''">
    <div class="switch" role="group" aria-label="任务状态">
      <button v-if="initialTab === 'all'" :aria-pressed="tab === 'all'" @click="switchTab('all')">全部</button>
      <button v-for="(label, page) in tabs" :key="page" :data-page="page" :aria-pressed="page === tab"
              @click="switchTab(page)">{{ label }}<span v-if="page !== 'history'">{{ groups[page].length }}</span></button>
    </div>
    <div class="toolbar">
      <label><Search /><input id="k-search" type="search" aria-label="搜索任务" placeholder="搜索业务、Agent 或 ID" v-model="query" /></label>
      <select v-for="f in choices" :key="f.id" :name="f.id" :aria-label="f.title" v-model="selected[f.id]"
              @change="f.id === 'appId' && (selected.projectId = '')">
        <option value="">全部{{ f.title === 'Agent' ? ' Agent' : f.title }}</option>
        <option v-for="[code, name] in f.options" :key="code" :value="code">{{ name }}</option>
      </select>
      <select v-if="tab !== 'queue'" id="k-filter" aria-label="状态筛选" v-model="filter">
        <option value="">全部状态</option>
        <option v-for="(label, code) in statuses" :key="code" :value="code">{{ label }}</option>
      </select>
      <button v-if="day" class="date" @click="day = ''">{{ day }} 结束<X /></button>
      <button v-if="filtered" class="text" @click="clear">清除筛选</button>
      <small aria-live="polite">共 {{ rows.length }} 条</small>
    </div>
    <div class="table">
      <table class="tasks" :aria-label="(tabs[tab] || '全部') + '任务'">
        <thead><tr>
          <th>业务名称</th><th>执行 Agent</th><th>执行环境</th>
          <th>{{ tab === "history" ? "执行结果" : "状态" }}</th>
          <th>{{ dates[tab] }}</th><th>{{ durations[tab] }}</th>
          <th v-if="tab === 'history'">Token</th><th>操作</th>
        </tr></thead>
        <tbody>
          <template v-for="r in rows" :key="key(r)">
            <tr class="link" @click="emit('open', r)">
              <td><button class="text" :title="businessName(r)" :data-run="r.id"><FileText /><span>{{ businessName(r) }}</span></button>
                <small>{{ systemName(r) }}<template v-if="r.projectId"> · {{ r.projectName || r.projectId }}</template></small>
              </td>
              <td :title="format.agentLabel(r)">{{ format.agentName(r) }}</td>
              <td :title="envName(r)">{{ envName(r) }}</td>
              <td><span class="badge" :class="format.tone(r)">{{ format.label(r) }}</span>
                <small v-if="r.status === 'queued'">{{ r.queueReason || "排队原因未记录" }}</small>
                <small v-else-if="abnormal(r)" class="reason">{{ r.diagnostic?.message || "原因未记录" }}</small>
              </td>
              <td :data-label="dates[tab]">{{ format.time(timestamp(r)) }}</td>
              <td :data-label="durations[tab]">{{ elapsed(r,format) }}</td>
              <td v-if="tab === 'history'" class="usage">{{ tokens(r)?.toLocaleString() ?? "—" }}</td>
              <td><button class="text" @click.stop="emit('open', r)">详情</button>
                <button v-if="canCancel && ['running','queued'].includes(r.status)" class="stop"
                        @click.stop="confirming = key(r)">取消</button>
              </td>
            </tr>
            <tr v-if="confirming === key(r) && canCancel" class="question">
              <td colspan="7"><div class="confirm" role="group" aria-label="取消任务">
                确定取消「{{ businessName(r) }}」的这次执行吗？
                <button @click="confirming = ''">返回</button>
                <button class="danger" @click="cancel(r)">确认取消</button>
              </div></td>
            </tr>
          </template>
        </tbody>
      </table>
      <div v-if="!rows.length" class="empty">
        <Inbox />{{ filtered ? "没有匹配的记录" : { all: "暂无任务记录", runs: "暂无运行中的任务", queue: "暂无排队任务", history: "暂无已结束任务" }[tab] }}
        <button v-if="!filtered && ['runs','queue'].includes(tab)" class="text" @click="switchTab('history')">查看已结束任务</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.run-list { container: tasklist / inline-size; background: white; border: 1px solid var(--line); border-radius: 10px; padding: 0 16px 16px; }
.switch { display: flex; flex-wrap: wrap; gap: 0 clamp(6px,2cqw,22px); margin-bottom: 18px; border-bottom: 1px solid var(--line); }
.switch button { border: none; border-bottom: 3px solid transparent; border-radius: 0; padding: 15px 4px 12px; font-size: 15px; }
.switch [aria-pressed=true] { color: var(--blue); border-color: currentColor; font-weight: 600; }
.switch span { font-size: 12px; padding: 1px 7px; border-radius: 6px; background: #eef3fb; }
.toolbar { gap: 8px; }
.toolbar label { flex: 2 1 210px; }
.toolbar input { width: 100%; }
select { flex: 1 1 116px; width: 116px; }
.tasks th, .tasks td { padding: 10px clamp(8px,1cqw,14px); }
.tasks th { background: #eff3f9; }
.tasks td:first-child { max-width: 20cqw; }
.tasks td:is(:nth-child(2),:nth-child(3)) { max-width: 14cqw; overflow: hidden; text-overflow: ellipsis; }
.tasks td:first-child button { max-width: 100%; justify-content: start; }
.tasks td span:not(.badge), td:first-child small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tasks td:nth-child(4) small { max-width: 15em; white-space: normal; overflow-wrap: anywhere; }
.reason { color: #aa3128; }
.stop { border: none; margin-left: 10px; padding: 0; color: #ae3026; }
.tasks .question td { max-width: none; padding: 0; white-space: normal; }
.confirm { margin: 0; border-radius: 0; }
@container tasklist (max-width: 950px) {
  .table { overflow: visible; }
  table, tbody { display: block; white-space: normal; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) minmax(0,1fr) auto; gap: 8px; padding: 12px; align-items: center; }
  tr + tr { border-top: 1px solid var(--line); }
  .tasks tr td { padding: 0; border: 0; min-width: 0; overflow-wrap: anywhere; }
  .tasks tr td:is(:first-child,:nth-child(2),:nth-child(3)) { max-width: none; grid-area: auto; }
  .tasks tr td:first-child { grid-column: 1/3; }
  .tasks td:nth-child(4) { grid-area: 1/3; text-align: right; }
  .tasks td:nth-child(4) small { max-width: 10em; }
  .tasks td:nth-child(5), .tasks td:nth-child(6) { font-size: 12px; color: var(--muted); }
  .tasks [data-label]::before { content: attr(data-label) " · "; }
  .tasks tr td:last-child { display: block; grid-area: 3/3; justify-self: end; }
  .tasks tr td.usage { grid-area: 3/2; font-size: 12px; color: var(--muted); }
  .usage::before { content: "Token · "; }
  .tasks .question { display: block; padding: 0; }
  .tasks .question td { width: 100%; }
}
@container tasklist (max-width: 550px) {
  .switch { gap: 0; justify-content: space-between; }
  .switch button { padding-inline: 0; font-size: 13px; gap: 4px; }
  .toolbar label { flex-basis: 100%; }
  select { flex-basis: 43%; font-size: 13px; }
  .tasks td:nth-child(4) small { max-width: 7em; }
  .tasks tr td:nth-child(5) { grid-column: 1/-1; }
  .tasks tr td:nth-child(6) { grid-area: 4/1; }
  .tasks tr td.usage { grid-area: 4/2; }
  .tasks tr td:last-child { grid-area: 4/3; }
}
</style>
