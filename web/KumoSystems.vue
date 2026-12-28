<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { Copy, Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ data: Object, can: Function, request: Function });
const emit = defineEmits(["refresh"]);
const allowed = key => props.can("applications." + key);
const systems = shallowRef(null), search = ref(""), loading = ref(false), notice = ref("");
const dialog = ref(null), action = ref(""), original = shallowRef(null), form = ref(null);
const key = ref(""), copied = ref(false), pending = ref(""), error = ref(""), uncertain = ref(false);
const projectId = ref(""), requirementId = ref(""), checks = ref({});
const projects = computed(() => checks.value.directory?.projects || []);
function resetTest(kind) {
  if (kind === "directory") {
    projectId.value = "";
    delete checks.value.directory;
  }
  delete checks.value.detail;
}
let reader, operation;
const actions = { test: "接口测试", rotate: "生成新 API Key", revoke: "吊销 API Key", enable: "启用", disable: "停用" };
const title = computed(() => key.value ? "保存 API Key" : actions[action.value] || (original.value ? "编辑接入系统" : "新增接入系统"));
const permission = computed(() => action.value === "test" ? "test" : original.value ? "edit" : "create");
const rows = computed(() => (systems.value || []).filter(s =>
  [s.name,s.code,s.description].join(" ").toLowerCase().includes(search.value.trim().toLowerCase())));
const changed = computed(() => original.value && systems.value?.find(s => s.id === original.value.id)?.version !== original.value.version);
const blocked = computed(() => loading.value || !!pending.value || !!notice.value || changed.value || uncertain.value || !allowed(permission.value));
const endpoints = [
  { field: "directoryUrl", kind: "directory", title: "业务目录", button: "测试目录",
    help: "GET 直接读取全部项目。每个项目返回项目编号、名称和可选节点。",
    example: { projects: [{ projectId: "book", projectName: "图书借阅", nodes: [{ id: "draft", name: "起草" }] }] } },
  { field: "detailUrl", kind: "detail", title: "业务详情", button: "测试详情",
    help: "GET 使用 projectId 和 requirementId 查询。可在 URL 中写 {projectId} 和 {requirementId}，未写入的参数会追加到查询中。title 可省略。授权材料可选 content 或 artifactId，二者不能同时提供。",
    example: { projectId: "book", requirementId: "R42", nodes: ["draft"], title: "借阅提醒", content: "归还前一天提醒" } },
];

async function reload() {
  if (!allowed("view") || pending.value) return;
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  try {
    const data = await props.request("/systems", null, signal);
    if (signal.aborted) return;
    systems.value = data.systems;
    notice.value = "";
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message || "读取接入系统失败。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
defineExpose({ reload });
function close() {
  operation?.abort();
  if (dialog.value?.open) dialog.value.close();
  action.value = key.value = pending.value = error.value = projectId.value = requirementId.value = "";
  original.value = form.value = null;
  copied.value = uncertain.value = false;
  checks.value = {};
}
function open(mode, system = null) {
  action.value = mode;
  original.value = system;
  if (mode === "save" || mode === "test") {
    const { code = "", name = "", description = "", enabled = true, directoryUrl = "", detailUrl = "" } = system || {};
    form.value = { code, name, description, enabled, directoryUrl, detailUrl };
  }
  nextTick(() => { if (action.value) dialog.value?.showModal(); });
}
async function copy() {
  try {
    await navigator.clipboard.writeText(key.value);
    if (key.value) copied.value = true;
  } catch {
    if (key.value) error.value = "剪贴板不可用，请选中密钥手动复制。";
  }
}
async function test({ kind, field }) {
  if (pending.value || !allowed("test") || !allowed("view") || !form.value?.[field]?.trim()) return;
  operation = new AbortController();
  const { signal } = operation;
  pending.value = kind;
  resetTest(kind);
  const body = { kind, url: form.value[field].trim() };
  if (kind === "detail") Object.assign(body, { projectId: projectId.value.trim(), requirementId: requirementId.value.trim() });
  try {
    const result = await props.request("/systems/test",body,signal);
    if (signal.aborted) return;
    if (kind === "directory") {
      checks.value.directory = { status: "status", projects: result.projects, text: "读取到 " + result.projects.length + " 个项目" };
      if (result.projects.length === 1) projectId.value = result.projects[0].projectId;
    } else {
      const project = projects.value.find(p => p.projectId === body.projectId);
      const names = result.nodes.map(id => project?.nodes.find(n => n.id === id)?.name || id);
      checks.value.detail = { status: "status", text: result.title + " · " + (names.join("、") || "暂无可执行节点") };
    }
  } catch (cause) {
    if (!signal.aborted) checks.value[kind] = { status: "alert", text: cause.message || "连接失败。" };
  } finally {
    if (!signal.aborted) pending.value = "";
  }
}
async function submit() {
  if (!action.value || action.value === "test" || key.value || blocked.value || !allowed("view")) return;
  const body = { action: action.value, id: original.value?.id || "", version: original.value?.version || 0 };
  if (form.value) Object.assign(body, form.value);
  operation = new AbortController();
  const { signal } = operation;
  pending.value = "save";
  error.value = "";
  try {
    const response = await props.request("/systems",body,signal);
    if (signal.aborted) return;
    pending.value = "";
    operation = null;
    if (!body.id || body.action === "rotate") {
      if (!response?.apiKey) throw new Error("没有收到新密钥。");
      key.value = response.apiKey;
      form.value = null;
    } else close();
    await reload();
    emit("refresh");
  } catch (cause) {
    if (signal.aborted) return;
    pending.value = "";
    uncertain.value = !cause.status || cause.status >= 500;
    error.value = uncertain.value ? "操作结果未确认，请刷新列表核对。若新密钥未送达，请轮换密钥。" : cause.message;
  }
}
watch(() => allowed("view"), visible => {
  if (visible) reload();
  else { reader?.abort(); close(); systems.value = null; }
}, { immediate: true });
watch(() => [allowed(permission.value),allowed("test")], ([canAct,canTest]) => {
  if (action.value && (!canAct || (!canTest && ["directory","detail"].includes(pending.value)))) close();
  if (!canTest) checks.value = {};
});
onBeforeUnmount(() => { reader?.abort(); close(); });
</script>

<template>
  <section v-if="allowed('view')" class="systems">
    <div class="toolbar">
      <label><Search /><input type="search" v-model="search" aria-label="搜索接入系统" placeholder="搜索系统名称或编码" /></label>
      <small>共 {{ rows.length }} 个系统</small>
      <button v-if="allowed('create')" class="primary" :disabled="!systems || !!notice" @click="open('save')"><Plus />新增接入系统</button>
    </div>
    <p v-if="notice" role="alert">{{ notice }} <button @click="reload">重新加载</button></p>
    <p v-else-if="loading && !systems" role="status">正在读取接入系统…</p>
    <table v-if="rows.length" aria-label="接入系统">
      <thead><tr><th>系统名称</th><th>系统编码</th><th>业务接口</th><th>API Key</th><th>状态</th><th>操作</th></tr></thead>
      <tbody>
        <tr v-for="s in rows" :key="s.id">
          <td><strong>{{ s.name }}</strong><small v-if="s.description">{{ s.description }}</small></td>
          <td class="mono">{{ s.code }}</td>
          <td v-if="s.builtin || s.legacy">{{ s.builtin ? "内建" : "旧版接入" }}</td>
          <td v-else>目录{{ s.directoryUrl ? "已配置" : "未配置" }}<small>详情{{ s.detailUrl ? "已配置" : "未配置" }}</small></td>
          <td>{{ s.builtin || s.legacy ? "—" : s.hasKey ? "已生成" : "已吊销" }}</td>
          <td><span class="badge" :class="{green:s.enabled}">{{ s.enabled ? "已启用" : "已停用" }}</span></td>
          <td><div v-if="!s.builtin && !s.legacy" class="actions">
            <button v-if="allowed('edit')" @click="open('save',s)">编辑</button>
            <button v-if="allowed('test')" @click="open('test',s)">接口测试</button>
            <template v-if="allowed('edit')">
              <button @click="open(s.enabled ? 'disable':'enable',s)">{{ s.enabled ? '停用' : '启用' }}</button>
              <button @click="open('rotate',s)">{{ s.hasKey ? "轮换密钥" : "生成密钥" }}</button>
              <button v-if="s.hasKey" class="remove" @click="open('revoke',s)">吊销密钥</button>
            </template>
          </div></td>
        </tr>
      </tbody>
    </table>
    <div v-else-if="systems" class="empty"><Inbox />暂无匹配的系统</div>
    <dialog ref="dialog" aria-labelledby="system-title" :class="{ compact: !form }" @cancel.prevent="!pending && close()">
      <template v-if="action">
        <header><h2 id="system-title">{{ title }}</h2><button aria-label="关闭" :disabled="!!pending" @click="close"><X /></button></header>
        <template v-if="key">
          <p>密钥只完整显示这一次。请立即保存到安全位置，关闭后只能重新生成。</p>
          <code class="secret">{{ key }}</code>
          <button @click="copy"><Copy />{{ copied ? '已复制' : '复制密钥' }}</button>
          <p v-if="error" role="alert">{{ error }}</p>
          <footer><button class="primary" @click="close">完成</button></footer>
        </template>
        <form v-else @submit.prevent="submit" autocomplete="off">
          <fieldset v-if="form" :disabled="!!pending">
            <template v-if="action === 'save'">
              <label>系统名称<input name="name" v-model.trim="form.name" maxlength="60" required /></label>
              <label>系统编码<input name="code" v-model.trim="form.code" required maxlength="40" pattern="[a-zA-Z][a-zA-Z0-9_\-]{0,39}" />
                <small>唯一编码，以英文字母开头，可含数字、下划线和短横线。</small></label>
              <label>描述（可选）<input name="description" v-model.trim="form.description" maxlength="500" /></label>
            </template>
            <h3 v-else>{{ form.name }}</h3>
            <section v-for="e in endpoints" :key="e.kind" class="endpoint">
              <label>{{ e.title }} URL<input type="text" :name="e.field" v-model.trim="form[e.field]" maxlength="2048"
                :readonly="action === 'test'" placeholder="填写完整 URL" @input="resetTest(e.kind)" /></label>
              <details><summary>参数说明与接口示例</summary><p>{{ e.help }}</p>
                <pre>{{ JSON.stringify(e.example,null,2) }}</pre></details>
              <template v-if="allowed('test')">
                <div v-if="e.kind === 'detail'" class="fields" @input="delete checks.detail">
                  <select v-if="projects.length" name="projectId" aria-label="测试项目" v-model="projectId" @change="delete checks.detail">
                    <option value="" disabled>选择测试项目</option>
                    <option v-for="p in projects" :key="p.projectId" :value="p.projectId">{{ p.projectName }} · {{ p.projectId }}</option>
                  </select>
                  <input v-else name="projectId" aria-label="测试项目编号" placeholder="项目编号" v-model="projectId" maxlength="120" />
                  <input name="requirementId" aria-label="测试业务编号" placeholder="业务编号" v-model="requirementId" maxlength="120" />
                </div>
                <button type="button" :disabled="!form[e.field] || (e.kind === 'detail' && (!projectId.trim() || !requirementId.trim()))"
                        @click="test(e)">{{ pending === e.kind ? '正在测试…' : e.button }}</button>
                <p v-if="checks[e.kind]" :role="checks[e.kind].status">{{ checks[e.kind].text }}</p>
              </template>
            </section>
            <p>新增节点绑定前请配置业务目录。未配置详情时，调用方须指定节点。</p>
            <label v-if="!original" class="check"><input type="checkbox" v-model="form.enabled" name="enabled" />保存后启用</label>
          </fieldset>
          <template v-else>
            <h3>{{ original.name }}</h3>
            <p v-if="action === 'rotate'">保存后旧密钥立即失效，请同步更新调用方配置。</p>
            <p v-if="action === 'revoke'">吊销后当前密钥立即失效。恢复调用需要生成新密钥。</p>
            <p v-if="action === 'disable'">此系统将无法再提交或查询任务，现有绑定会保留。</p>
            <p v-if="action === 'enable'">启用后，系统可以使用有效密钥和已有绑定发起任务。</p>
          </template>
          <p v-if="notice || error || changed" role="alert">{{ notice || error || '系统已更新，请重新打开。' }}</p>
          <footer>
            <button type="button" :disabled="!!pending" @click="close">取消</button>
            <button v-if="action !== 'test'" :class="['disable','revoke'].includes(action) ? 'danger' : 'primary'"
                    :disabled="blocked || (form && (!form.name || !form.code))">{{ form ? "保存" : "确认" + title }}</button>
          </footer>
        </form>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.systems { container: systems / inline-size; background: white; padding: 18px; border: 1px solid var(--line); border-radius: 10px; overflow-wrap: anywhere; }
.toolbar input { width: 100%; }
table { table-layout: fixed; white-space: normal; font-size: 14px; }
th { background: #eff3f9; }
th,td { padding: 13px clamp(8px,1cqw,16px); }
th:first-child { width: 20%; }
th:nth-child(4), th:nth-child(5) { width: 11%; }
th:last-child { width: 25%; }
.actions { flex-wrap: wrap; gap: 0 15px; }
.actions .remove { color: #af3126; }
.compact { margin: auto; width: min(460px,96%); height: fit-content; max-height: 90%; border-radius: 12px; }
.secret { display: block; margin: 14px 0; padding: 12px; background: var(--tint); border-radius: 6px; user-select: all; }
.endpoint { padding: 14px; border: 1px solid var(--line); border-radius: 8px; margin-bottom: 16px; }
.endpoint label { margin-bottom: 0; }
.endpoint details { border: 0; }
.endpoint summary { font-size: 13px; color: var(--blue); }
.fields { display: flex; gap: 8px; margin-bottom: 12px; }
.fields input, .fields select { flex: 1 1 160px; width: 100%; min-width: 0; }
p { margin-block: 12px; }
[role=status] { color: var(--blue); }
@container systems (max-width: 850px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto; padding: 14px 0; gap: 10px; align-items: start; }
  tr + tr { border-top: 1px solid var(--line); }
  td { padding: 0; border: 0; min-width: 0; }
  td:first-child { grid-column: 1; }
  td:nth-child(5) { grid-area: 1/2; justify-self: end; }
  td:nth-child(4)::before { content: "API Key · "; }
  td:last-child { grid-column: 1/-1; }
}
@container systems (max-width: 450px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar .primary { margin-left: auto; }
  .fields { flex-wrap: wrap; }
}
</style>
