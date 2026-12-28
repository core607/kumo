<script setup>
import { computed, nextTick, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from "vue";
import { ArrowLeft, ChevronDown, Copy, Inbox, Maximize2, Plus, Search, X } from "@lucide/vue";
import KumoBindings, { agentRequest, capabilityIssue, effectiveModel, operator } from "./KumoBindings.vue";

const props = defineProps({ data: Object, request: Function, can: Function, stale: Boolean });
const emit = defineEmits(["refresh"]);
const page = ref("list"), menu = ref(""), target = shallowRef(null), form = ref(null);
const upward = ref(false);
const drafts = ref(new Map()), draftKey = ref(0);
let nextDraft = 1, reader;
const lifetime = new AbortController();
const full = ref(null), confirmation = ref(null), dialogAction = ref("");
const loading = ref(false), saving = ref(false), error = ref(""), note = ref(""), uncertain = ref(false);
const versions = shallowRef([]), affected = ref(null);
const query = ref(""), model = ref(""), status = ref("");
const agents = computed(() => props.data.agents.filter(a => !a.deleted));
const models = computed(() => [...new Set(agents.value.map(a => effectiveModel(props.data,a)).filter(Boolean))]);
const rows = computed(() => agents.value.filter(a =>
  a.name.toLowerCase().includes(query.value.trim().toLowerCase()) &&
  (!status.value || status.value === String(a.enabled)) &&
  (!model.value || (model.value === ":default" ? !a.model : effectiveModel(props.data,a) === model.value))));
const time = value => value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";
const permission = item => item?.id ? "agents.edit" : "agents.create";
const canCheck = computed(() => props.data.capabilities && (props.can("agents.edit") || props.can("agents.create")));
const canChange = computed(() => props.can(permission(form.value)));
const current = computed(() => agents.value.find(a => a.id === target.value?.id));
const promptRequired = computed(() => !form.value.id || !!current.value?.prompt?.trim());
const conflict = computed(() => target.value?.id && current.value?.version !== target.value.version
  ? "已发布版本有变化，请核对最新版本后重新编辑。" : "");
const modelName = id => props.data.modelNames?.[id] || id;
const engineName = id => props.data.engines?.find(e => e.id === (id || "builtin"))?.name || "内置 Worker";
const editIssue = computed(() => conflict.value ||
  (props.data.engines && !props.data.engines.some(e => e.id === form.value.engine && e.enabled) ? "请选择可用的执行引擎" : "") ||
  capabilityIssue(props.data,form.value));
const blocked = computed(() => saving.value || props.stale || uncertain.value || !canChange.value || !!editIssue.value ||
  !form.value.name.trim() || (promptRequired.value && !form.value.prompt.trim()));
const removing = computed(() => dialogAction.value === "删除");
const allowed = computed(() => props.can(removing.value ? "agents.delete" : "agents.edit"));
const canReadBindings = computed(() => props.can("bindings.view"));
const inFlight = computed(() => (props.data.runs || []).filter(r => (r.agentId || r.role) === target.value?.id &&
  ["queued","running","cancelling","cleanup_pending"].includes(r.status)).length);
const actionIssue = computed(() => {
  if (conflict.value) return conflict.value;
  if (removing.value && (affected.value?.length || inFlight.value)) return "请先移除相关绑定并等待未完成的任务结束。";
  return dialogAction.value === "启用" ? capabilityIssue(props.data,target.value) : "";
});

function config(item) {
  const { environment, ...fields } = agentRequest(item, true);
  if (props.data.engines) fields.engine = item.engine || "builtin";
  return fields;
}
function openMenu(event, id) {
  const bounds = event.currentTarget.getBoundingClientRect();
  upward.value = bounds.bottom + 210 > window.innerHeight && bounds.top >= 210;
  menu.value = menu.value === id ? "" : id;
}
function dismiss() {
  reader?.abort();
  menu.value = dialogAction.value = error.value = "";
  loading.value = false;
  if (confirmation.value?.open) confirmation.value.close();
  if (full.value?.open) full.value.close();
}
function show(next = "list", item = null) {
  dismiss();
  page.value = next;
  target.value = item ? { ...item } : null;
  note.value = "";
  uncertain.value = false;
  versions.value = [];
  form.value = null;
}
function edit(item, copy = false, key = 0) {
  const source = item || { id: "", name: "", version: 0, enabled: true };
  const fields = config(source);
  if (copy) Object.assign(fields, { id: "", version: 0 });
  if (!props.can(permission(fields))) return;
  show("edit", fields.id ? source : null);
  draftKey.value = key;
  form.value = fields;
}
function saveDraft() {
  if (!canChange.value || saving.value) return;
  const draft = config(form.value);
  if (!draftKey.value && draft.id && [...drafts.value.values()].some(d => d.id === draft.id)) {
    error.value = "该 Agent 已有未发布草稿，请先处理原草稿。";
    return;
  }
  drafts.value.set(draftKey.value || nextDraft++, draft);
  show();
}
async function read(path, receive) {
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  error.value = "";
  try {
    const result = await props.request(path, null, signal);
    if (!signal.aborted) receive(result);
  } catch (cause) {
    if (!signal.aborted) error.value = cause.message;
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
function history(item) {
  show("history", item);
  read("/agents/" + encodeURIComponent(item.id), result => {
    if (!result.versions?.length || result.versions.some(v => v.id !== item.id)) throw new Error("版本记录与当前 Agent 不符。");
    versions.value = result.versions.toReversed();
  });
}
function confirm(item, action) {
  dismiss();
  target.value = { ...item };
  dialogAction.value = action;
  affected.value = null;
  nextTick(() => { if (dialogAction.value) confirmation.value?.showModal(); });
  if (action === "启用" || !canReadBindings.value) return;
  read("/bindings", result => {
    const apps = new Map(result.systems.map(x => [x.id, x.name]));
    affected.value = result.bindings.filter(r => r.agentId === item.id)
      .map(r => [apps.get(r.appId) || r.appId, r.projectName || r.projectId, r.nodeName || r.node].join(" / "));
  });
}
async function submit() {
  const editing = page.value === "edit";
  if (!props.can("agents.view") || saving.value || props.stale || (editing ? blocked.value :
      !dialogAction.value || !allowed.value || loading.value || !!actionIssue.value || !!error.value)) return;
  const item = editing ? form.value : target.value;
  const body = removing.value ? { id: item.id, version: item.version } :
    config(editing ? item : { ...item, enabled: !item.enabled });
  const action = dialogAction.value || "发布";
  saving.value = true;
  error.value = "";
  try {
    await props.request(removing.value ? "/agents/delete" : "/agents", body, lifetime.signal);
    if (lifetime.signal.aborted) return;
    if (editing && draftKey.value) drafts.value.delete(draftKey.value);
    show();
    query.value = model.value = status.value = "";
    note.value = "已" + action + "「" + item.name.trim() + "」";
  } catch (cause) {
    if (lifetime.signal.aborted) return;
    uncertain.value = editing && !item.id && (!cause.status || cause.status >= 500);
    error.value = uncertain.value ? "发布结果未确认，请先返回列表核实，避免重复创建。" : cause.message;
  } finally {
    saving.value = false;
    if (!lifetime.signal.aborted) emit("refresh");
  }
}
async function copyId(id) {
  try {
    await navigator.clipboard.writeText(id);
    note.value = "已复制 Agent ID";
  } catch {
    error.value = "无法访问剪贴板，请手动复制。";
  }
}
watch(() => [props.can("agents.view"), props.can("agents.create"), props.can("agents.edit"), props.can("agents.delete")], () => {
  for (const [key, draft] of drafts.value) if (!props.can(permission(draft))) drafts.value.delete(key);
  if (!props.can("agents.view")) drafts.value.clear();
  if (!props.can("agents.view") || (form.value && !canChange.value) || (dialogAction.value && !allowed.value)) show();
});
watch(canReadBindings, () => { if (dialogAction.value && !saving.value) dismiss(); });
onDeactivated(() => { if (!saving.value) show(); });
onBeforeUnmount(() => { lifetime.abort(); reader?.abort(); });
</script>

<template>
  <div v-if="can('agents.view')" class="agents">
    <template v-if="page === 'list'">
      <div class="toolbar">
        <label><Search /><input id="k-search" type="search" v-model="query" aria-label="搜索 Agent 名称" placeholder="搜索 Agent 名称" /></label>
        <select id="agent-model" v-model="model" aria-label="按模型筛选">
          <option value="">全部模型</option><option value=":default">跟随平台默认</option>
          <option v-for="id in models" :key="id" :value="id">{{ modelName(id) }}</option>
        </select>
        <select id="k-filter" v-model="status" aria-label="状态筛选">
          <option value="">全部状态</option><option value="true">已启用</option><option value="false">已停用</option>
        </select>
        <small>共 {{ rows.length }} 条</small>
        <button v-if="can('agents.create')" id="k-new" class="primary" :disabled="stale" @click="edit()"><Plus />新增 Agent</button>
      </div>
      <section v-if="drafts.size" class="drafts">
        <h3>未发布草稿 <small>刷新或退出管理后台后清空</small></h3>
        <div v-for="[key, draft] in drafts" :key="key" class="actions">
          <b>{{ draft.name || "未命名 Agent" }}</b><small>{{ draft.id ? "基于 v" + draft.version : "新增" }}</small>
          <button @click="edit(draft,false,key)">继续编辑</button><button @click="drafts.delete(key)">丢弃草稿</button>
        </div>
      </section>
      <p v-if="note" role="status">{{ note }}</p>
      <table aria-label="Agent 列表">
        <thead><tr><th>Agent 名称</th><th>使用模型</th><th>当前版本</th><th>状态</th><th>更新时间</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="a in rows" :key="a.id">
            <td><button class="name text" :title="a.name" @click="show('detail',a)">{{ a.name }}</button></td>
            <td><span :title="effectiveModel(data,a)">{{ modelName(effectiveModel(data,a)) || '—' }}</span><small v-if="!a.model">平台默认</small></td>
            <td>v{{ a.version }}</td>
            <td><span class="badge" :class="{ green: a.enabled }">{{ a.enabled ? "已启用" : "已停用" }}</span>
              <small v-if="a.enabled && canCheck && capabilityIssue(data,a)" class="red" :title="capabilityIssue(data,a)">配置不可用</small></td>
            <td>{{ time(a.updatedAt) }}</td>
            <td>
              <div class="choices" @focusout="!$event.currentTarget.contains($event.relatedTarget) && (menu = '')"
                   @keydown.esc="menu = ''; $event.currentTarget.querySelector('button').focus()">
                <button class="more" :aria-expanded="menu === a.id" @click="openMenu($event,a.id)">操作<ChevronDown /></button>
                <div v-if="menu === a.id" class="menu" :class="{ upward }" role="group" :aria-label="a.name + ' 操作'">
                  <button v-if="can('agents.edit')" @click="edit(a)">编辑</button>
                  <button v-if="can('agents.create')" @click="edit(a,true)">复制</button>
                  <button @click="history(a)">版本历史</button>
                  <button v-if="can('agents.edit')" :disabled="stale" @click="confirm(a, a.enabled ? '停用' : '启用')">{{ a.enabled ? "停用" : "启用" }}</button>
                  <button v-if="can('agents.delete')" class="danger" :disabled="stale" @click="confirm(a,'删除')">删除</button>
                </div>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-if="!rows.length" class="empty"><Inbox />{{ agents.length ? "没有匹配的 Agent" : "暂无 Agent" }}
        <button v-if="agents.length" class="text" @click="query = model = status = ''">清除筛选</button>
      </div>
    </template>
    <template v-else>
      <div class="heading">
        <button class="text" :disabled="saving" @click="show()"><ArrowLeft />返回列表</button>
        <h2>{{ page === 'edit' ? (form.id ? '编辑 Agent' : '新增 Agent') : page === 'detail' ? 'Agent 详情' : '版本历史' }}</h2>
      </div>
      <p v-if="note" role="status">{{ note }}</p>
      <p v-if="error" role="alert">{{ error }} <button v-if="page === 'history'" @click="history(target)">重试</button></p>
      <form v-if="page === 'edit' && canChange" class="editor" @submit.prevent="submit">
        <fieldset :disabled="saving">
          <label>Agent 名称<input name="name" v-model="form.name" maxlength="60" required /></label>
          <label v-if="data.engines">执行引擎
            <select name="engine" v-model="form.engine" required>
              <option v-for="engine in data.engines" :key="engine.id" :disabled="!engine.enabled" :value="engine.id">
                {{ engine.name }}{{ engine.enabled ? "" : " · 已停用" }}
              </option>
            </select>
          </label>
          <div class="prompt-label"><label for="agent-prompt">系统提示词</label>
            <small>{{ form.prompt.length }} / 2000</small>
            <button type="button" class="text" @click="full.showModal()"><Maximize2 />全屏编辑</button>
          </div>
          <textarea id="agent-prompt" v-model="form.prompt" name="prompt" maxlength="2000" rows="9"
                    :required="promptRequired" placeholder="说明 Agent 的职责、输入和交付要求。请勿填写密钥。" />
          <KumoBindings v-model="form" editable :deployment="data" />
          <label v-if="!form.id" class="check"><input type="checkbox" name="enabled" v-model="form.enabled" />发布后启用</label>
        </fieldset>
        <p v-if="editIssue" role="alert">{{ editIssue }}</p>
        <footer><small>即将发布 v{{ form.version + 1 }}</small>
          <button type="button" :disabled="saving" @click="saveDraft">保存草稿</button>
          <button class="primary" :disabled="blocked">发布版本</button>
        </footer>
        <dialog ref="full" class="full" aria-label="全屏编辑系统提示词">
          <header><h2>系统提示词</h2><small>{{ form.prompt.length }} / 2000</small>
            <button type="button" class="primary" @click="full.close()">完成</button></header>
          <textarea autofocus v-model="form.prompt" name="fullPrompt" aria-label="系统提示词" maxlength="2000" />
        </dialog>
      </form>
      <section v-else-if="page === 'detail'" class="agent-detail">
        <div class="heading"><h3>{{ target.name }}</h3>
          <span class="badge" :class="{green:target.enabled}">{{ target.enabled ? "已启用" : "已停用" }}</span></div>
        <dl>
          <dt>Agent ID</dt><dd class="agent-id"><span class="mono">{{ target.id }}</span>
            <button class="text" aria-label="复制 Agent ID" @click="copyId(target.id)"><Copy /></button></dd>
          <dt>执行引擎</dt><dd>{{ engineName(target.engine) }}</dd>
          <dt>当前版本</dt><dd>v{{ target.version }}</dd>
          <dt>发布人</dt><dd>{{ operator(target.updatedBy) }}</dd>
          <dt>更新时间</dt><dd>{{ time(target.updatedAt) }}</dd>
          <template v-if="!target.model && effectiveModel(data,target)"><dt>当前默认模型</dt><dd>{{ modelName(effectiveModel(data,target)) }}</dd></template>
        </dl>
        <KumoBindings :model-value="target" :deployment="data" />
        <h3>系统提示词</h3><pre>{{ target.prompt || "未设置" }}</pre>
        <p v-if="canCheck && capabilityIssue(data,target)" role="alert">{{ capabilityIssue(data,target) }}</p>
        <footer><button @click="history(target)">版本历史</button>
          <button v-if="can('agents.edit')" class="primary" @click="edit(target)">编辑</button></footer>
      </section>
      <section v-else-if="page === 'history'" class="versions">
        <h3>{{ target.name }}</h3>
        <p v-if="loading" role="status">正在读取版本…</p>
        <details v-for="(v,i) in versions" :key="v.version" :open="!i">
          <summary>v{{ v.version }}　{{ v.name }}　{{ v.enabled ? "已启用" : "已停用" }}　{{ time(v.updatedAt) }}</summary>
          <p>发布人　{{ operator(v.updatedBy) }}　执行引擎　{{ engineName(v.engine) }}</p><KumoBindings :model-value="v" :deployment="data" />
          <h3>系统提示词</h3><pre>{{ v.prompt || "未设置" }}</pre>
        </details>
      </section>
    </template>
    <dialog ref="confirmation" class="confirmation" aria-labelledby="agent-operation" @cancel.prevent="!saving && dismiss()">
      <template v-if="dialogAction">
        <header><h2 id="agent-operation">{{ dialogAction }} Agent</h2>
          <button aria-label="关闭" :disabled="saving" @click="dismiss"><X /></button></header>
        <h3>{{ target.name }} · v{{ target.version }}</h3>
        <p v-if="removing">删除后不再出现在列表，历史任务使用的版本仍会保留。</p>
        <p v-else-if="target.enabled">停用后，绑定该 Agent 的节点无法发起新任务。已受理的任务继续使用原版本。</p>
        <p v-else>启用后，已有绑定可以再次使用该 Agent 发起任务。</p>
        <template v-if="dialogAction !== '启用'">
          <p v-if="loading" role="status">正在核对节点绑定…</p>
          <template v-else-if="affected">
            <h3>关联节点 · {{ affected.length }}</h3>
            <p v-for="item in affected" :key="item">{{ item }}</p>
          </template>
          <p v-else-if="!error">当前账号无法查看关联节点。</p>
          <p v-if="inFlight">{{ inFlight }} 个任务尚未结束或待回收。</p>
        </template>
        <p v-if="error || actionIssue" role="alert">{{ error || actionIssue }}</p>
        <footer><button :disabled="saving" @click="dismiss">取消</button>
          <button v-if="allowed" :class="dialogAction === '启用' ? 'primary' : 'danger'"
                  :disabled="loading || saving || stale || !!actionIssue || !!error" @click="submit">确认{{ dialogAction }}</button></footer>
      </template>
    </dialog>
  </div>
</template>

<style scoped>
.agents { container: agents / inline-size; padding: 18px; border: 1px solid #d9e3f1; border-radius: 10px; background: white; overflow-wrap: anywhere; }
.toolbar { gap: 9px; }
.toolbar select { max-width: 200px; }
.toolbar label { width: min(270px,100%); }
.toolbar input { width: 100%; }
table { font-size: 14px; }
th { background: #eff3f9; }
td, th { padding: 12px clamp(8px,1.3cqw,20px); }
td:nth-child(2) span, .name { display: block; overflow: hidden; text-overflow: ellipsis; text-align: left; max-width: 18cqw; }
.name { font-weight: 600; }
.choices { position: relative; width: fit-content; }
.more { border-color: transparent; color: var(--blue); }
.menu {
  display: grid; position: absolute; top: 100%; right: 0; z-index: 2; width: 135px; padding: 5px;
  background: white; border: 1px solid var(--line); border-radius: 8px; box-shadow: 0 6px 24px #243a621c;
}
.menu button { border: 0; justify-content: start; min-height: 37px; }
.menu.upward { top: auto; bottom: 100%; }
.heading, .prompt-label, .agent-id { display: flex; gap: 12px; align-items: center; }
.agents > .heading { border-bottom: 1px solid var(--line); padding-bottom: 14px; margin-bottom: 18px; }
.editor, .versions, .agent-detail { max-width: 940px; margin-inline: auto; }
.prompt-label label { font-weight: 550; margin: 0 auto 0 0; }
#agent-prompt { margin: 6px 0 18px; line-height: 1.7; }
.editor textarea { width: 100%; min-width: 0; }
.editor :deep(.binding-options) { padding: 14px; background: #f5f8fc; border-radius: 8px; border: none; margin-bottom: 16px; }
.editor :deep(.binding-options .check) { font-weight: 400; }
.editor :deep(.binding-options span) { min-width: 0; }
.full { width: 100%; padding: 0 4vw 4vh; }
.full[open] { display: flex; flex-direction: column; }
.full textarea { flex: 1; width: 100%; resize: none; padding: 18px; font-size: 16px; line-height: 1.75; }
pre { margin: 10px 0; }
.confirmation { width: min(460px,96%); height: fit-content; max-height: 86%; margin: auto; border-radius: 12px; }
.confirmation p { margin-block: 10px; }
[role=status] { color: #1459bc; margin: 12px 0; }
@container agents (max-width: 820px) {
  table, tbody { display: block; white-space: normal; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto auto; gap: 6px 12px; padding: 12px 0; align-items: center; }
  tr + tr { border-top: 1px solid var(--line); }
  td { border: 0; padding: 0; min-width: 0; }
  td:first-child { grid-column: 1; }
  td:nth-child(2) span, .name { max-width: 100%; }
  td:nth-child(4) { grid-area: 1/2; }
  td:nth-child(5) { grid-area: 2/3; color: var(--muted); font-size: 12px; }
  td:last-child { grid-area: 1/3; justify-self: end; }
}
@container agents (max-width: 520px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar select { flex: 1 1 40%; max-width: none; }
  .toolbar .primary { margin-left: auto; }
  .prompt-label { flex-wrap: wrap; gap: 6px; }
  .prompt-label label { font-size: 13px; }
  .prompt-label button { font-size: 13px; }
  .editor footer small { flex-basis: 100%; }
  td:nth-child(5) { grid-area: 3/1/4/-1; }
  td:nth-child(2) { grid-column: 1/3; }
  td:nth-child(3) { justify-self: end; }
}
</style>
