<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ data: Object, can: Function, request: Function, allocationApp: String });
const emit = defineEmits(["refresh", "navigate"]);
const canAllocate = computed(() => props.can("environments.view") && props.can("environments.edit"));
function allocate(appId) {
  if (appId && canAllocate.value && !saving.value) {
    close();
    emit("navigate", "environments", appId);
  }
}
const allowed = key => props.can("bindings." + key);
const config = shallowRef(null), resources = shallowRef(null);
const loading = ref(false), notice = ref(""), query = ref(""), appFilter = ref(props.allocationApp || "");
const dialog = ref(null), mode = ref(""), form = ref(null), saving = ref(false);
const projects = shallowRef([]), reading = ref(false), directoryError = ref(""), error = ref("");
let reader, directoryReader, writer;
const titles = { create: "新增绑定", edit: "编辑绑定", delete: "移除绑定" };
const systems = computed(() => config.value?.systems || []);
const agents = computed(() => props.data.agents.filter(a => a.enabled && !a.deleted));
const system = id => systems.value.find(s => s.id === id);
const agentName = id => props.data.agents.find(a => a.id === id)?.name || "Agent 不可用";
const envName = id => resources.value?.environments.find(e => e.id === id)?.name || "环境不可用";
const environments = computed(() => (resources.value?.environments || []).filter(e =>
  e.enabled && e.allocations?.[form.value.appId] > 0 && (e.location === "local" ? resources.value.localAvailable !== false :
    !e.clusterId || !resources.value.clusters || resources.value.clusters.some(c => c.id === e.clusterId && c.enabled))));
const nodes = computed(() => projects.value.find(p => p.projectId === form.value.projectId)?.nodes || []);
const rows = computed(() => (config.value?.bindings || []).filter(b =>
  (!appFilter.value || appFilter.value === b.appId) &&
  [system(b.appId)?.name, b.projectName, b.nodeName, agentName(b.agentId), envName(b.environmentId)]
    .join(" ").toLowerCase().includes(query.value.trim().toLowerCase())));
const issue = computed(() => {
  const f = form.value;
  if (!f?.appId) return "";
  if (system(f.appId)?.version !== f.version) return "接入系统或节点绑定已更新，请重新打开。";
  if (mode.value === "delete") return "";
  if (mode.value === "create" && config.value.bindings.some(b =>
    b.appId === f.appId && b.projectId === f.projectId && b.node === f.node)) return "该节点已有绑定，请编辑现有配置。";
  if (!environments.value.length) return canAllocate.value
    ? "此系统没有可用环境，请先检查环境状态并分配额度。"
    : "此系统没有可用环境，请联系管理员检查环境状态和额度。";
  if (!agents.value.length) return "请先启用可用的 Agent。";
  if (f.agentId && !agents.value.some(a => a.id === f.agentId)) return "原 Agent 已不可用，请重新选择。";
  if (f.environmentId && !environments.value.some(e => e.id === f.environmentId)) return "原环境已不可用，请重新选择。";
  return "";
});
const blocked = computed(() => !allowed(mode.value) || !!notice.value || saving.value || loading.value || reading.value || !!issue.value ||
  !form.value.appId || (mode.value !== "delete" && (!form.value.agentId || !form.value.environmentId ||
    !nodes.value.some(n => n.id === form.value.node))));

async function reload() {
  if (!allowed("view") || saving.value) return;
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  try {
    const [bindings, env] = await Promise.all([
      props.request("/bindings", null, signal), props.request("/execution-environments", null, signal),
    ]);
    if (signal.aborted) return;
    config.value = bindings;
    resources.value = env;
    notice.value = "";
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message || "读取绑定失败。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
defineExpose({ reload });
async function directory() {
  directoryReader?.abort();
  const f = form.value;
  const appId = f.appId;
  const editing = mode.value === "edit";
  if (!editing) {
    f.projectId = f.node = f.environmentId = "";
    f.version = system(appId)?.version;
  }
  if (!f.environmentId && environments.value.length === 1) f.environmentId = environments.value[0].id;
  projects.value = [];
  reading.value = false;
  directoryError.value = error.value = "";
  if (!appId) return;
  directoryReader = new AbortController();
  const { signal } = directoryReader;
  reading.value = true;
  try {
    const result = await props.request("/systems/directory", { appId }, signal);
    if (signal.aborted) return;
    projects.value = result.projects;
    if (!projects.value.length) directoryError.value = "业务目录暂无项目。";
    if (editing && !nodes.value.some(n => n.id === f.node)) directoryError.value = "原节点已不在目录中，请核对后移除旧绑定。";
  } catch (cause) {
    if (signal.aborted) return;
    directoryError.value = cause.message || "业务目录读取失败。";
    if (editing && cause.status !== 403) {
      projects.value = [{ projectId: f.projectId, projectName: f.projectName, nodes: [{ id: f.node, name: f.nodeName }] }];
      directoryError.value += " 当前使用已保存的项目和节点。";
    }
  } finally {
    if (!signal.aborted) reading.value = false;
  }
}
function open(action, item) {
  if (!allowed(action)) return;
  mode.value = action;
  const appId = item?.appId || appFilter.value || (systems.value.length === 1 ? systems.value[0].id : "");
  form.value = { appId, projectId: "", node: "", agentId: "", environmentId: "", ...item, version: system(appId)?.version };
  if (action !== "delete" && appId) directory();
  nextTick(() => { if (mode.value) dialog.value?.showModal(); });
}
function close() {
  directoryReader?.abort();
  writer?.abort();
  if (dialog.value?.open) dialog.value.close();
  saving.value = reading.value = false;
  mode.value = error.value = directoryError.value = "";
  projects.value = [];
  form.value = null;
}
async function save() {
  if (!mode.value || !allowed("view") || blocked.value) return;
  const { appId, version, projectId, node, agentId, environmentId } = form.value;
  const body = { action: mode.value, appId, version, projectId, node };
  if (mode.value !== "delete") Object.assign(body, { agentId, environmentId });
  writer = new AbortController();
  const { signal } = writer;
  saving.value = true;
  error.value = "";
  try {
    await props.request("/bindings", body, signal);
    if (signal.aborted) return;
    writer = null;
    close();
    await reload();
    emit("refresh");
  } catch (cause) {
    if (!signal.aborted) {
      saving.value = false;
      error.value = cause.message || "保存失败，请核对绑定。";
      if (!cause.status || cause.status === 409) await reload();
    }
  }
}
watch(() => allowed("view"), visible => {
  if (visible) reload();
  else { reader?.abort(); close(); config.value = resources.value = null; }
}, { immediate: true });
watch(() => allowed(mode.value), access => { if (mode.value && !access) close(); });
onBeforeUnmount(() => { reader?.abort(); close(); });
</script>

<template>
  <section v-if="allowed('view')" class="nodes">
    <div class="toolbar">
      <label><Search /><input type="search" v-model="query" aria-label="搜索节点绑定" placeholder="搜索项目、节点、Agent 或环境" /></label>
      <select v-model="appFilter" aria-label="按系统筛选">
        <option value="">全部系统</option><option v-for="s in systems" :key="s.id" :value="s.id">{{ s.name }}</option>
      </select>
      <small>共 {{ rows.length }} 条</small>
      <button v-if="allowed('create')" class="primary" :disabled="!config || loading || !!notice" @click="open('create')"><Plus />新增绑定</button>
    </div>
    <p v-if="notice" role="alert">{{ notice }} <button @click="reload">重新加载</button></p>
    <p v-if="loading && !config" role="status">正在读取节点绑定…</p>
    <table v-else-if="rows.length" aria-label="节点绑定">
      <thead><tr><th>接入系统</th><th>所属项目</th><th>业务节点</th><th>执行 Agent</th><th>执行环境</th><th>操作</th></tr></thead>
      <tbody>
        <tr v-for="b in rows" :key="JSON.stringify([b.appId,b.projectId,b.node])">
          <td>{{ system(b.appId)?.name }}</td><td>{{ b.projectName }}</td><td>{{ b.nodeName }}</td>
          <td>{{ agentName(b.agentId) }}</td>
          <td>{{ envName(b.environmentId) }}
            <small v-if="b.unavailable" class="unavailable">不可用 · {{ b.unavailable }}</small>
          </td>
          <td><div class="actions">
            <button v-if="canAllocate && !resources?.environments.find(e => e.id === b.environmentId)?.allocations?.[b.appId]"
                    class="text" @click="allocate(b.appId)">去分配额度</button>
            <button v-if="allowed('edit')" :disabled="!!notice" @click="open('edit',b)">编辑</button>
            <button v-if="allowed('delete')" :disabled="!!notice" class="remove" @click="open('delete',b)">移除</button>
          </div></td>
        </tr>
      </tbody>
    </table>
    <div v-else-if="config" class="empty"><Inbox />暂无匹配的节点绑定</div>
    <dialog ref="dialog" :class="{ compact: mode === 'delete' }" aria-labelledby="binding-title" @cancel.prevent="!saving && close()">
      <form v-if="form" @submit.prevent="save">
        <header><h2 id="binding-title">{{ titles[mode] }}</h2><button type="button" aria-label="关闭" :disabled="saving" @click="close"><X /></button></header>
        <template v-if="mode === 'delete'">
          <h3>{{ system(form.appId)?.name }} / {{ form.projectName }} / {{ form.nodeName }}</h3>
          <p>移除后该节点无法继续使用此绑定，已撤销授权的任务将停止执行。</p>
        </template>
        <fieldset v-else :disabled="saving">
          <label>接入系统
            <select name="appId" required v-model="form.appId" :disabled="mode === 'edit'" @change="directory">
              <option value="" disabled>选择接入系统</option>
              <option v-for="s in systems" :key="s.id" :value="s.id">{{ s.name }}{{ s.enabled ? '' : '（已停用）' }}</option>
            </select>
          </label>
          <p v-if="reading" role="status">正在读取业务目录…</p>
          <p v-if="directoryError" role="alert">{{ directoryError }} <button type="button" @click="directory">重新读取</button></p>
          <label>所属项目
            <select name="projectId" required v-model="form.projectId" :disabled="mode === 'edit' || !projects.length" @change="form.node = ''">
              <option value="" disabled>选择所属项目</option>
              <option v-for="p in projects" :key="p.projectId" :value="p.projectId">{{ p.projectName }}</option>
            </select>
          </label>
          <label>业务节点
            <select name="node" required v-model="form.node" :disabled="mode === 'edit' || !nodes.length">
              <option value="" disabled>选择业务节点</option>
              <option v-for="n in nodes" :key="n.id" :value="n.id">{{ n.name }}</option>
            </select>
          </label>
          <label>执行 Agent
            <select name="agentId" required v-model="form.agentId">
              <option value="" disabled>选择已启用的 Agent</option>
              <option v-for="a in agents" :key="a.id" :value="a.id">{{ a.name }}</option>
            </select>
            <small>此绑定允许使用所选 Agent 已获授权的 Skill 和 MCP 工具。</small>
          </label>
          <label>执行环境
            <select name="environmentId" required v-model="form.environmentId" :disabled="!environments.length">
              <option value="" disabled>选择已分配额度的环境</option>
              <option v-for="e in environments" :key="e.id" :value="e.id">{{ e.name }} · 额度 {{ e.allocations[form.appId] }}</option>
            </select>
          </label>
        </fieldset>
        <p v-if="error || notice || issue" role="alert">{{ error || notice || issue }}
          <button v-if="mode !== 'delete' && canAllocate && form.appId && !environments.length"
                  type="button" class="text" :disabled="saving" @click="allocate(form.appId)">去分配额度</button>
        </p>
        <footer>
          <button type="button" :disabled="saving" @click="close">取消</button>
          <button :disabled="blocked" :class="mode === 'delete' ? 'danger' : 'primary'">{{ mode === 'delete' ? "确认移除" : "保存" }}</button>
        </footer>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.nodes { container: nodes / inline-size; padding: 18px; background: white; border: 1px solid var(--line); border-radius: 10px; overflow-wrap: anywhere; }
.toolbar input { width: 100%; }
.toolbar select { max-width: 220px; }
table { table-layout: fixed; font-size: 14px; white-space: normal; }
th { background: #eff3f9; }
th,td { padding: 13px clamp(8px,1cqw,16px); }
.actions .remove { color: #af3126; }
.unavailable { display: block; color: #af3126; margin-top: 4px; }
.compact { margin: auto; width: min(460px,96%); height: fit-content; max-height: 90%; border-radius: 12px; }
p { margin-block: 12px; }
@container nodes (max-width: 800px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto; padding: 14px 0; gap: 10px; }
  tr + tr { border-top: 1px solid var(--line); }
  td { padding: 0; border: 0; min-width: 0; }
  td:first-child { grid-column: 1; }
  td:last-child { grid-column: 1/-1; }
  td:nth-child(3)::before { content: "节点 · "; color: var(--muted); }
  td:nth-child(4)::before { content: "Agent · "; color: var(--muted); }
  td:nth-child(5)::before { content: "环境 · "; color: var(--muted); }
}
@container nodes (max-width: 450px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar .primary { margin-left: auto; }
}
</style>
