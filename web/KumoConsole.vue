<script setup>
import { executionSource } from "./executionSource.js";
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from "vue";
import { Bot, Boxes, ChevronRight, Cloud, Cpu, FlaskConical, Inbox, LayoutDashboard, ListOrdered, MessagesSquare,
  Network, Play, Plug, Puzzle, RefreshCw, ScrollText, Search, Server, ServerCog, UserCog, Users, Waypoints, X } from "@lucide/vue";
import KumoOverview from "./KumoOverview.vue";
import KumoSessionList, { groupObjects, objectKey, trialRun } from "./KumoSessionList.vue";
import KumoSession from "./KumoSession.vue";
import KumoTasks from "./KumoTasks.vue";
import KumoRun from "./KumoRun.vue";
import KumoSystems from "./KumoSystems.vue";
import KumoNodes from "./KumoNodes.vue";
import KumoModels from "./KumoModels.vue";
import KumoClusters from "./KumoClusters.vue";
import KumoEnvironments from "./KumoEnvironments.vue";
import KumoMcp from "./KumoMcp.vue";
import KumoSkills from "./KumoSkills.vue";
import KumoBindings, { bindingIssue, effectiveModel } from "./KumoBindings.vue";
import KumoAgents from "./KumoAgents.vue";
import KumoEngines from "./KumoEngines.vue";
import KumoPeople from "./KumoPeople.vue";
import KumoAudit from "./KumoAudit.vue";

const props = defineProps({ base: { type: String, required: true }, embedded: Boolean, identity: Object });
const emit = defineEmits(["expired"]);
const permitted = action => !!props.identity?.permissions?.some(key => key === "*" || key === action);
const panel = ref(null), main = ref(null);
const pages = {
  overview: ["运行概览", LayoutDashboard], agents: ["Agent 管理", Bot],
  applications: ["接入系统", Plug, KumoSystems], bindings: ["节点绑定", Network, KumoNodes],
  sessions: ["会话管理", MessagesSquare], tasks: ["任务管理", ListOrdered],
  models: ["模型服务", Cpu, KumoModels], clusters: ["集群管理", Server, KumoClusters],
  engines: ["执行引擎", ServerCog, KumoEngines], environments: ["执行环境", Boxes, KumoEnvironments],
  skills: ["Skill 管理", Puzzle, KumoSkills], mcp: ["MCP 服务", Waypoints, KumoMcp],
  users: ["用户管理", Users], roles: ["角色管理", UserCog], audit: ["操作审计", ScrollText],
  debug: ["调试与试运行", FlaskConical],
};
const visible = key => {
  if (key === "debug") return permitted("*") && !props.embedded && data.value?.localDebug === true &&
    new URLSearchParams(location.search).has("debug");
  return permitted((["runs","queue","history"].includes(key) ? "tasks" : key) + ".view");
};
const navigation = computed(() => [
  ["", ["overview","agents","debug"]], ["业务接入", ["applications","bindings"]], ["", ["sessions","tasks"]],
  ["平台配置", ["models","clusters","engines","environments","skills","mcp","users","roles","audit"]],
].map(([label, items]) => [label, items.filter(visible)]).filter(([, items]) => items.length));
const statuses = { queued: "排队中", running: "运行中", cancelling: "取消中", succeeded: "已完成",
  failed: "失败", timeout: "超时", cancelled: "已取消", cleanup_pending: "待回收" };
const locationName = name => ({ local: "本机进程", kubernetes: "Kubernetes Job" })[name] || name || "—";
const source = item => [locationName(item.location), executionSource(item).name, item.model].filter(Boolean).join(" · ");
const displayStatus = r => r.status === "failed" && r.diagnostic?.code === "timeout" ? "timeout" : r.status;
const label = r => statuses[displayStatus(r)] || r.status;
const busyRun = r => ["running", "queued", "cancelling"].includes(r.status);
const tone = r => ({ succeeded: "green", failed: "red", timeout: "red", cleanup_pending: "orange", queued: "orange", running: "blue" })[r.status];
const agent = r => r.agentId || r.role || "—";
const operation = r => ({ invoke: "直接调用", draft: "起草", ask: "提问", revise: "修订", design: "设计" })[r.action] || r.action;
const agentName = r => {
  if (r.agentName) return r.agentName;
  const definition = data.value?.agents.find(a => a.id === agent(r) && a.version === r.agentVersion);
  return definition?.name || agent(r);
};
const agentLabel = r => versioned(agentName(r), r.agentVersion);
const versioned = (name, version) => (name || "—") + (version ? " · v" + version : "");
const clock = new Intl.DateTimeFormat("sv-SE", { dateStyle: "short", timeStyle: "medium" });
const time = t => t && Number.isFinite(new Date(t).getTime()) ? clock.format(new Date(t)) : "—";
const short = id => id?.length > 20 ? id.slice(0, 8) + "…" + id.slice(-6) : id || "—";

const data = shallowRef(null), updated = ref(0), stale = ref(""), loading = ref(false), saving = ref(false);
const page = ref(navigation.value[0]?.[1][0] || ""), query = ref(""), filter = ref(""), day = ref("");
const overview = computed(() => page.value === "overview");
const modal = ref(null), mode = ref(""), title = ref(""), target = shallowRef(null), detail = shallowRef(null);
const form = ref({}), error = ref(""), retry = shallowRef(null);
const isAgent = computed(() => page.value === "agents");
const debug = computed(() => page.value === "debug" && visible("debug"));
const debugAgent = ref("");
const taskTab = ref("runs"), allocationApp = ref("");
const runs = computed(() => [...(data.value?.runs || [])].sort((a,b) => Date.parse(b.createdAt || b.startedAt) - Date.parse(a.createdAt || a.startedAt)));
const active = computed(() => runs.value.filter(r => r.status === "running" || r.status === "cancelling"));
const queue = computed(() => runs.value.filter(r => r.status === "queued").reverse());
const history = computed(() => runs.value.filter(r => !busyRun(r))
  .sort((a,b) => Date.parse(b.finishedAt || b.startedAt || b.createdAt) - Date.parse(a.finishedAt || a.startedAt || a.createdAt)));
const format = { environmentLabel: r => data.value?.environments?.find(e => e.id === r.environmentId &&
  e.version === r.environmentVersion)?.name, label, agentLabel, agentName, duration, operation, short, statuses, time, tone };
const objects = computed(() => groupObjects(runs.value));
const sessionKey = ref("");
const session = computed(() => objects.value.get(sessionKey.value));
const focus = shallowRef(null);
const choices = shallowRef(null);
const enabled = computed(() => data.value?.agents.filter(a => a.enabled) || []);
const canResume = computed(() => debug.value && session.value && trialRun(session.value.latest) &&
  enabled.value.some(a => a.id === agent(session.value.latest)) &&
  !session.value.runs.some(busyRun) && session.value.latest.status !== "cleanup_pending" && !stale.value);
const current = computed(() => choices.value?.agents.find(a => a.id === form.value.agentId && a.enabled));
const environment = computed(() => choices.value?.environments.find(e => e.id === current.value?.environment));
const trialIssue = computed(() => {
  if (!choices.value || retry.value) return "";
  if (choices.value.instanceId !== data.value.instanceId) return "部署或策略已更新，请重新打开试运行。";
  return bindingIssue(choices.value, current.value);
});
const direct = computed(() => {
  const search = query.value.trim().toLowerCase();
  return runs.value.filter(r => trialRun(r) && (!debugAgent.value || agent(r) === debugAgent.value) &&
    (!filter.value || displayStatus(r) === filter.value) &&
    [r.id, agent(r), r.sessionId, r.attemptId, agentLabel(r)].join(" ").toLowerCase().includes(search));
});
function duration(r) {
  const end = r.finishedAt ? Date.parse(r.finishedAt) : busyRun(r) ? updated.value : NaN;
  const ms = end - Date.parse(r.startedAt);
  return ms >= 0 ? ms < 1000 ? ms + " ms" : (ms / 1000).toFixed(1) + " 秒" : "—";
}

const lifetime = new AbortController();
let reader, timer;
async function request(path, body, signal) {
  signal ??= lifetime.signal;
  const timeout = path === "/execution-environments/test" ? 3660000 : path.endsWith("/test") ? 180000 : 15000;
  const response = await fetch(props.base + "api/kumo" + path, {
    cache: "no-store", mode: "same-origin", redirect: "error",
    signal: AbortSignal.any([signal, lifetime.signal, AbortSignal.timeout(timeout)]),
    ...(body && { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }),
  });
  if (response.status === 401 && !signal.aborted && !lifetime.signal.aborted) emit("expired");
  const value = await response.json();
  if (!response.ok) throw Object.assign(new Error(value.error || "操作失败"), { status: response.status });
  return value;
}
function stopReading() {
  clearTimeout(timer);
  reader?.abort();
  loading.value = false;
}
async function refresh() {
  if (saving.value || lifetime.signal.aborted) return;
  stopReading();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  const item = target.value;
  const path = mode.value === "run" ? "/runs/" + encodeURIComponent(item.caseId) + "/" + encodeURIComponent(item.id) : "";
  try {
    const [snapshot, record] = await Promise.all([request("", null, signal), path && request(path, null, signal)]);
    if (signal.aborted) return;
    if (mode.value === "run" && (record.id !== item.id || record.caseId !== item.caseId)) throw new Error("任务标识不匹配");
    data.value = snapshot;
    detail.value = record;
    updated.value = Date.now();
    stale.value = "";
  } catch (cause) {
    if (!signal.aborted) stale.value = cause.message + "。数据可能已过期。";
  } finally {
    if (!signal.aborted) {
      loading.value = false;
      timer = setTimeout(poll, !stale.value && runs.value.some(busyRun) ? 1800 : 15000);
    }
  }
}
function reloadPage() {
  panel.value?.reload();
  refresh();
}
function poll() {
  // Refresh status and capacity without reloading an editor or replacing its pinned version.
  if (["clusters","environments"].includes(page.value)) panel.value?.reload();
  refresh();
}
watch(navigation, groups => {
  if (groups.some(([, keys]) => keys.includes(page.value))) return;
  if (modal.value?.open) modal.value.close();
  page.value = groups[0]?.[1][0] || "";
  mode.value = sessionKey.value = error.value = "";
  detail.value = target.value = choices.value = retry.value = null;
  form.value = {};
});
onMounted(refresh);
onUnmounted(() => { lifetime.abort(); stopReading(); });
function navigate(key, application = "") {
  change(key);
  if (page.value === key && ["bindings","environments"].includes(key)) allocationApp.value = application;
}
function change(key, status = "", date = "") {
  if (!visible(key)) return;
  allocationApp.value = "";
  sessionKey.value = "";
  if (mode.value === "run") backRun();
  if (["runs", "queue", "history"].includes(key)) {
    taskTab.value = key;
    key = "tasks";
  } else taskTab.value = "runs";
  page.value = key;
  nextTick(() => { if (main.value) main.value.scrollTop = 0; });
  debugAgent.value = "";
  query.value = "";
  filter.value = status;
  day.value = date;
}
function trial(agentId, sessionId) {
  if (!debug.value) return;
  choices.value = data.value;
  form.value = { agentId, sessionId, instruction: "" };
  mode.value = "trial";
  title.value = sessionId ? "继续会话" : "试运行";
  retry.value = null;
  error.value = "";
  refresh();
  nextTick(() => {
    if (!modal.value || !debug.value) return;
    modal.value.showModal();
    modal.value.querySelector("textarea")?.focus();
  });
}
function close() {
  if (saving.value) return;
  modal.value.close();
  mode.value = "";
  form.value = {};
  detail.value = target.value = retry.value = null;
  refresh();
}
function backRun() {
  mode.value = "";
  detail.value = target.value = null;
  error.value = "";
  refresh();
}
function showRun(r) {
  if (!permitted("tasks.view") && !permitted("sessions.view")) return;
  if (modal.value?.open) modal.value.close();
  mode.value = "run";
  target.value = r;
  detail.value = null;
  error.value = "";
  refresh();
}
function cancelTask(run) {
  if (permitted("tasks.cancel")) write("/cancel", { caseId: run.caseId, id: run.id });
}
function showSession(r) {
  if (!visible("sessions")) return;
  focus.value = mode.value === "run" ? r : null;
  sessionKey.value = objectKey(r);
  if (mode.value === "run") backRun();
}
function backSession() {
  sessionKey.value = "";
  focus.value = null;
}

function invoke() {
  if (!debug.value || trialIssue.value || !current.value || !environment.value || !form.value.instruction.trim()) return;
  write("/runs", retry.value || { ...form.value, instanceId: choices.value.instanceId, agentVersion: current.value.version,
    environmentVersion: environment.value.version, requestId: crypto.randomUUID() });
}
async function write(path, body) {
  if (saving.value || stale.value) return;
  stopReading();
  saving.value = true;
  error.value = "";
  try {
    const result = await request(path, body, lifetime.signal);
    if (lifetime.signal.aborted) return;
    saving.value = false;
    if (path === "/runs") {
      backSession();
      form.value = {};
      change(result.status === "queued" ? "queue" : busyRun(result) ? "runs" : "history");
      showRun(result);
    } else refresh();
  } catch (cause) {
    if (lifetime.signal.aborted) return;
    saving.value = false;
    if (path === "/runs" && (!cause.status || cause.status >= 500)) retry.value = body;
    error.value = cause.message + (retry.value ? "。请核对任务列表，或重试原请求。" : "");
    refresh();
  }
}
</script>

<template>
  <div class="console" :class="{ embedded }">
    <aside>
      <div class="brand" v-if="!embedded"><Cloud /> Kumo <small>Agent Runtime</small></div>
      <nav aria-label="Kumo 管理导航">
        <section v-for="[label, keys] in navigation" :key="keys[0]" :class="{ selected: keys.includes(page) }">
          <template v-if="label">
            <h3>{{ label }}</h3>
            <button class="group" :aria-expanded="keys.includes(page)" @click="change(keys[0])">{{ label }}</button>
          </template>
          <div :class="{ children: label }">
            <button v-for="key in keys" :key="key" :data-page="key" :aria-current="page === key ? 'page' : null"
                    @click="change(key)"><component :is="pages[key][1]" />{{ pages[key][0] }}</button>
          </div>
        </section>
      </nav>
    </aside>
    <header>
      <h1>{{ mode === "run" ? "任务详情" : session ? "会话详情" : embedded || !page ? "Kumo 管理后台" : pages[page][0] }}</h1>
      <small v-if="['overview','tasks','sessions'].includes(page)">全部项目</small>
      <small v-if="updated" class="sync">{{ time(updated).slice(-8) }} 更新</small>
      <button aria-label="刷新" title="刷新" :disabled="loading || saving" @click="reloadPage"><RefreshCw :class="{ spinning: loading }" /></button>
      <button v-if="debug && !mode && !session" class="primary"
              :disabled="!enabled.length || !!stale || (!!debugAgent && !enabled.some(a => a.id === debugAgent))"
              @click="trial(debugAgent || enabled[0].id)"><Play />试运行</button>
      <slot name="account" />
    </header>
    <main ref="main" :class="{ 'overview-page': overview, 'management-page': pages[page]?.[2] || isAgent || page === 'tasks' }">
      <p v-if="stale && (!mode || mode === 'run')" role="alert">{{ stale }} <button @click="refresh">重新加载</button></p>
      <p v-if="!data && !stale" role="status">正在读取数据…</p>
      <p v-if="error && (!mode || mode === 'run')" role="alert">{{ error }}</p>
      <p v-if="!page && data" role="status">当前账号没有可访问的管理页面。</p>
      <template v-if="mode === 'run'">
        <KumoRun v-if="detail" :key="detail.id" :run="detail" :format="format"
                 :can-cancel="!stale && !saving && permitted('tasks.cancel')" :can-session="visible('sessions')"
                 @back="backRun" @cancel="cancelTask" @session="showSession" />
        <p v-else><button @click="backRun">返回</button> {{ stale ? "无法显示任务" : "正在读取详情…" }}</p>
      </template>
      <div v-if="session" v-show="mode !== 'run'">
        <button v-if="canResume" @click="trial(agent(session.latest),session.latest.sessionId)">继续会话</button>
        <KumoSession :group="session" :focus="focus" :base="base" :format="format" :request="request"
                     :back-label="page === 'tasks' ? '返回任务列表' : '返回' + pages[page][0]"
                     :can-run="permitted('tasks.view')" @run="showRun" @back="backSession" />
      </div>
      <KeepAlive>
        <KumoAgents v-if="data && isAgent" :data="data" :can="permitted" :stale="!!stale" :request="request" @refresh="refresh" />
      </KeepAlive>
      <KumoTasks v-if="data && page === 'tasks'" v-show="mode !== 'run' && !session" :data="data" :runs="runs" :format="format"
                 :initial-tab="taskTab" :initial-filter="filter" :initial-day="day"
                 :can-cancel="!stale && !saving && permitted('tasks.cancel')" @open="showRun" @cancel="cancelTask" />
      <div v-else-if="data && page === 'sessions'" v-show="!session && mode !== 'run'">
        <KumoSessionList :objects="objects" :format="format" @select="showSession" />
      </div>
      <template v-else-if="mode === 'run' || session || isAgent"></template>
      <KumoAudit v-else-if="data && page === 'audit'" ref="panel" :request="request" />
      <KumoPeople v-else-if="data && ['users','roles'].includes(page)" ref="panel" :page="page"
                  :identity="identity" :request="request" />
      <component v-else-if="data && pages[page]?.[2]" :is="pages[page][2]" :key="page" ref="panel"
                 v-bind="{ ...(['applications','bindings'].includes(page) ? { data } : {}),
                   ...(['bindings','environments'].includes(page) ? { allocationApp } : {}) }"
                 :request="request" :can="permitted" @refresh="refresh" @navigate="navigate" />
      <KumoOverview v-else-if="data && overview" :active="active" :queue="queue" :history="history" :now="updated"
                    :recent="runs.slice(0, 5)" :format="format" :read-only="!visible('tasks')"
                    @open="change" @all="change('tasks'); taskTab = 'all'" @select="showRun" />
      <template v-else-if="data && debug">
        <div class="deployment">
          <b>直接调用记录</b>
          <select v-model="debugAgent" aria-label="按 Agent 筛选" name="debugAgent">
            <option value="">全部 Agent</option>
            <option v-for="a in data.agents" :key="a.id" :value="a.id">{{ a.name }} · {{ a.id }}{{ a.enabled ? "" : " · 已停用" }}</option>
          </select>
          <small>{{ enabled.length ? "试运行仅使用已启用的发布版本，确认后才会执行。" : "请先发布并启用 Agent。" }}</small>
        </div>
        <div class="toolbar">
          <label><Search /><input id="k-search" v-model="query" type="search" aria-label="搜索" placeholder="搜索 Agent 或 ID" /></label>
          <select id="k-filter" aria-label="状态筛选" v-model="filter">
            <option value="">全部状态</option>
            <option v-for="(text, key) in statuses" :key="key" :value="key">{{ text }}</option>
          </select>
          <small>共 {{ direct.length }} 条</small>
        </div>
        <div class="table">
          <table class="tasks">
            <thead><tr><th>任务 ID</th><th>Agent</th><th>状态</th><th>耗时</th><th>开始时间</th><th></th></tr></thead>
            <tbody><tr v-for="r in direct" :key="r.caseId + ':' + r.id" class="link" @click="showRun(r)">
              <td><button class="text mono" :title="r.id">{{ short(r.id) }}</button>
                <button v-if="debug && r.sessionId" class="text" @click.stop="showSession(r)">查看会话</button></td>
              <td><span :title="agent(r)">{{ agentLabel(r) }}</span> <span class="op">{{ operation(r) }}</span></td>
              <td><span class="badge" :class="tone(r)">{{ label(r) }}</span></td>
              <td>{{ duration(r) }}</td>
              <td>{{ time(r.startedAt || r.createdAt) }}</td><td><ChevronRight /></td>
            </tr></tbody>
          </table>
          <div v-if="!direct.length" class="empty"><Inbox />暂无记录</div>
        </div>
      </template>
    </main>
    <dialog ref="modal" aria-labelledby="k-title" @cancel.prevent="close" @keydown.enter.capture="$event.repeat && $event.preventDefault()">
      <template v-if="mode === 'trial' && debug">
        <header>
          <h2 id="k-title">{{ title }}</h2>
          <button aria-label="关闭" :disabled="saving" @click="close"><X /></button>
        </header>
        <p v-if="stale" role="alert">{{ stale }} <button @click="refresh">重新加载</button></p>
        <p v-if="error" role="alert">{{ error }}</p>
        <form @submit.prevent="invoke">
          <fieldset :disabled="saving || !!retry">
            <label>Agent<select v-model="form.agentId" name="agentId" :disabled="!!form.sessionId" required>
              <option v-for="a in choices.agents.filter(a => a.enabled)" :key="a.id" :value="a.id">{{ a.name }} · {{ a.id }} · v{{ a.version }}</option>
            </select></label>
            <div v-if="environment" class="summary"><b>{{ environment.name }} · v{{ environment.version }} · {{ Math.min(environment.timeoutSeconds, choices.maxTimeoutSeconds) }} 秒</b>
              <p>{{ source({ ...choices, model: effectiveModel(choices,current) }) }}</p>
              <KumoBindings :model-value="current" compact />
            </div>
            <p v-if="trialIssue" role="alert">{{ trialIssue }}</p>
            <p v-if="form.sessionId">按上述版本发起新一轮，带入最近成功的对话，最多 12 轮、24,000 个字符。</p>
            <label>输入内容<textarea name="instruction" v-model="form.instruction" maxlength="2000" rows="6" required placeholder="输入要交给 Agent 的任务"></textarea></label>
          </fieldset>
          <footer><small v-if="executionSource(choices).mayBill">将调用外部模型，可能产生费用。</small>
            <button class="primary" :disabled="saving || !!stale || !!trialIssue || !environment || !form.instruction.trim()">
              {{ retry ? "重试原请求" : form.sessionId ? "确认发送" : "确认试运行" }}</button></footer>
        </form>
      </template>
    </dialog>
  </div>
</template>

<style scoped>
.management-page { background: #f4f7fc; }
.management-page > section:not(.environments,.clusters,.models,.systems,.nodes) {
  border: 1px solid var(--line); border-radius: 10px; padding: 18px; background: white;
}
</style>
