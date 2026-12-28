<script>
import { tokens } from "./KumoOverview.vue";

export const trialRun = r => !r.appId && r.action === "invoke";
export const businessName = r => r.businessTitle || r.requirementId || (trialRun(r) ? "历史直接调用" : "固定示例");
export const businessCode = r => {
  const code = r.businessCode || r.requirementId;
  return code && code !== businessName(r) && code.length <= 24 ? code : "";
};
export const appName = r => r.appName || (r.appId === "sample" ? "Demo" : r.appCode || r.appId || "—");
export const projectName = r => r.projectName || r.projectId || "—";
export const nodeKey = r => r.node || r.agentId || r.role || "";
export const nodeName = r => r.nodeName || (r.node === "analysis" ? "需求分析" : r.node === "design" ? "技术设计" : r.node || "—");
export const runKey = r => JSON.stringify([r.caseId, r.id]);
export const objectId = r => r.requirementId || (trialRun(r) ? r.sessionId : r.sourceId) || r.caseId;
export const objectKey = r => JSON.stringify([r.appId || null, r.projectId || null, objectId(r), trialRun(r)]);
export const conversationKey = r => JSON.stringify([nodeKey(r), r.sessionId]);

// Summaries arrive newest first. An application, project and business ID scope every conversation and artifact.
export function groupObjects(runs) {
  const objects = new Map();
  for (const run of runs) {
    const key = objectKey(run);
    if (!objects.has(key)) objects.set(key, { key, latest: run, runs: [], conversations: new Set() });
    const group = objects.get(key);
    group.runs.push(run);
    if (run.sessionId) group.conversations.add(conversationKey(run));
  }
  return objects;
}

export function usageOf(runs) {
  let input = 0, output = 0, count = 0;
  for (const run of runs) {
    if (tokens(run) == null) continue;
    count++;
    input += run.usage.inputTokens;
    output += run.usage.outputTokens;
  }
  return { count, input, output, total: count ? (input + output).toLocaleString() : "—" };
}
</script>

<script setup>
import { computed, ref } from "vue";
import { Inbox, Search } from "@lucide/vue";

const props = defineProps({ objects: Map, format: Object });
const emit = defineEmits(["select"]);
const query = ref("");
const filters = ref({});
const facets = [
  ["app", "全部系统", r => r.appId, appName], ["project", "全部项目", r => r.projectId, projectName],
  ["node", "全部节点", nodeKey, nodeName],
  ["status", "最近状态", r => props.format.label(r)],
];
const groups = computed(() => [...props.objects.values()]);
const choices = computed(() => facets.map(([key, name, field, label = field]) => {
  const values = new Map();
  for (const group of groups.value) for (const run of key === "status" ? [group.latest] : group.runs) {
    const value = field(run);
    if (value && (!values.has(value) || values.get(value) === "—")) values.set(value, label(run));
  }
  return { key, name, values };
}));
const rows = computed(() => {
  const search = query.value.trim().toLowerCase();
  return groups.value.filter(group => group.runs.some(run =>
    facets.every(([key, , field]) => !filters.value[key] || filters.value[key] === field(key === "status" ? group.latest : run)) &&
    [businessName(run), businessCode(run), run.requirementId, appName(run), projectName(run), nodeName(run), run.agentName]
      .join(" ").toLowerCase().includes(search)
  )).map(group => ({ ...group, usage: usageOf(group.runs) }));
});
</script>

<template>
  <div class="toolbar">
    <label><Search /><input id="k-search" v-model="query" type="search" aria-label="搜索会话" placeholder="搜索业务名称或编号" /></label>
    <select v-for="f in choices" :key="f.key" :aria-label="f.name" :name="f.key" :value="filters[f.key] || ''"
            @change="filters[f.key] = $event.target.value">
      <option value="">{{ f.name }}</option>
      <option v-for="[value, label] in f.values" :key="value" :value="value">{{ label }}</option>
    </select>
  </div>
  <div class="table">
    <table class="sessions">
      <thead><tr><th>业务名称</th><th>接入系统</th><th>所属项目</th><th>最近执行节点</th><th>最近状态</th>
        <th>Token</th><th>最近任务</th></tr></thead>
      <tbody>
        <tr v-for="{ key, latest: r, usage } in rows" :key="key" class="link" @click="emit('select',r)">
          <td><button class="text" :title="businessName(r)">{{ businessName(r) }}</button>
            <small v-if="businessCode(r)">{{ businessCode(r) }}</small>
          </td>
          <td>{{ appName(r) }}</td><td>{{ projectName(r) }}</td><td>{{ nodeName(r) }}</td>
          <td><span class="badge" :class="format.tone(r)">{{ format.label(r) }}</span></td>
          <td>{{ usage.total }}</td><td>{{ format.time(r.startedAt || r.createdAt) }}</td>
        </tr>
      </tbody>
    </table>
    <div v-if="!rows.length" class="empty"><Inbox />{{ groups.length ? "没有匹配的会话" : "暂无会话" }}
      <button v-if="groups.length" class="text" @click="query = ''; filters = {}">清除筛选</button>
    </div>
  </div>
</template>

<style scoped>
.toolbar label { width: min(250px,100%); }
select { max-width: min(185px,100%); }
td { max-width: 26ch; overflow: hidden; text-overflow: ellipsis; }
td button { max-width: 100%; display: block; overflow: hidden; text-overflow: ellipsis; min-height: 22px; }
@container kumo (max-width: 1090px) {
  .toolbar label { flex-basis: 100%; }
  select { flex: 1 1 110px; }
  table, tbody { display: block; white-space: normal; }
  thead { position: absolute; clip-path: inset(50%); }
  tr { display: grid; grid-template-columns: minmax(0,1fr) minmax(0,1fr) auto; gap: 8px; align-items: center; padding: 12px; }
  tr + tr { border-top: 1px solid var(--line); }
  td { padding: 0; border: 0; overflow-wrap: anywhere; max-width: none; }
  td:first-child { grid-column: 1/3; }
  td:nth-child(5) { grid-area: 1/3; justify-self: end; }
  td:nth-child(6)::before { content: "Token "; }
  td:last-child { grid-column: 2/-1; text-align: right; color: var(--muted); }
}
</style>
