<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { FileUp, Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ request: Function, can: Function });
const emit = defineEmits(["refresh", "navigate"]);
const allowed = key => props.can("clusters." + key);
const catalog = shallowRef(null), query = ref(""), state = ref("");
const notice = ref(""), saved = ref(""), loading = ref(false), pending = ref("");
const testing = ref(""), testError = ref("");
const dialog = ref(null), action = ref(""), target = shallowRef(null), form = ref(null);
const fileInput = ref(null), yaml = ref(""), contexts = ref([]), parsing = ref(false), parseError = ref("");
const error = ref(""), result = shallowRef(null), conflict = ref(false);
const maxBytes = 256 * 1024;
let reader, operation, parser, timer, revision = 0;
const connection = row => row.connected === true ? "已连接" : row.connected === false ? "连接失败" : "未检测";
const time = at => at ? new Date(at).toLocaleString("zh-CN", { hour12: false }) : "—";
const rows = computed(() => (catalog.value?.clusters || []).filter(c => (!state.value || state.value === connection(c)) &&
  [c.name, c.context, c.namespace].some(s => s?.toLowerCase().includes(query.value.trim().toLowerCase()))));
const title = computed(() => ({ enable: "启用集群", disable: "停用集群", delete: "删除集群" })[action.value] ||
  (target.value ? "编辑集群" : "新增集群"));
const permission = computed(() => action.value === "delete" ? "delete" : target.value ? "edit" : "create");
const impact = computed(() => resourceImpact(catalog.value, target.value?.id));
const disabled = computed(() => !!pending.value || parsing.value || loading.value || !!notice.value || conflict.value || !allowed(permission.value));
const issue = computed(() => {
  const c = target.value;
  if (c && catalog.value.clusters.find(item => item.id === c.id)?.version !== c.version) return "集群版本已变化，请关闭后重新打开。";
  if (action.value === "delete") return impact.value.blocker;
  if (action.value !== "save") return "";
  if (parseError.value) return parseError.value;
  if (!c && !yaml.value.trim()) return "请填写或导入 kubeconfig。";
  if (!form.value.context || !contexts.value.includes(form.value.context)) return "请选择集群上下文。";
  return "";
});

async function reload() {
  if (!allowed("view") || pending.value) return;
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  try {
    const data = await props.request("/clusters", null, signal);
    if (signal.aborted) return;
    catalog.value = data;
    testError.value = "";
    notice.value = "";
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message || "无法读取集群。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
defineExpose({ reload });
function resetInput() {
  clearTimeout(timer);
  parser?.abort();
  parsing.value = false;
  parseError.value = yaml.value = error.value = "";
  result.value = null;
  contexts.value = [];
  if (form.value) form.value.context = "";
  return ++revision;
}
function close() {
  operation?.abort();
  if (dialog.value?.open) dialog.value.close();
  resetInput();
  action.value = pending.value = "";
  conflict.value = false;
  target.value = form.value = null;
}
function open(next, item = null) {
  saved.value = testError.value = "";
  action.value = next;
  target.value = item;
  if (next === "save") {
    form.value = { name: item?.name || "", context: item?.context || "", enabled: item?.enabled ?? true };
    contexts.value = item?.contexts || [];
  }
  nextTick(() => { if (action.value) dialog.value?.showModal(); });
}
async function parse() {
  parser = new AbortController();
  const { signal } = parser;
  try {
    const response = await props.request("/clusters/contexts", { kubeconfig: yaml.value }, signal);
    if (signal.aborted) return;
    const options = response.contexts;
    if (!options?.length) throw new Error("未找到可用的上下文。");
    contexts.value = options;
    form.value.context = options.length === 1 ? options[0] : options.includes(response.context) ? response.context : "";
  } catch (cause) {
    if (!signal.aborted) parseError.value = cause.message || "无法解析 kubeconfig。";
  } finally {
    if (!signal.aborted) parsing.value = false;
  }
}
function replaceInput(value, imported = false) {
  resetInput();
  yaml.value = value;
  if (!value.trim()) {
    if (imported) parseError.value = "文件为空，请重新选择。";
    else {
      contexts.value = target.value?.contexts || [];
      form.value.context = target.value?.context || "";
    }
    return;
  }
  if (new TextEncoder().encode(value).length > maxBytes) {
    parseError.value = "kubeconfig 不能超过 256 KiB。";
    return;
  }
  parsing.value = true;
  // Context discovery does not contact the cluster.
  if (imported) parse();
  else timer = setTimeout(parse, 400);
}
async function importFile() {
  const file = fileInput.value.files?.[0];
  if (!file) return;
  fileInput.value.value = "";
  const ticket = resetInput();
  if (file.size > maxBytes) {
    parseError.value = "文件不能超过 256 KiB。";
    return;
  }
  parsing.value = true;
  try {
    const text = await file.text();
    if (ticket === revision) replaceInput(text, true);
  } catch {
    if (ticket === revision) {
      parseError.value = "文件读取失败，请重新选择。";
      parsing.value = false;
    }
  }
}
const identity = item => ({ id: item?.id || "", version: item?.version || 0 });
function testPayload(item) {
  if (!form.value) return identity(item);
  const context = form.value.context;
  if (yaml.value.trim()) return { kubeconfig: yaml.value, context };
  return context === item.context ? identity(item) : { ...identity(item), context };
}
function changes() {
  const c = target.value;
  if (action.value === "delete") return identity(c);
  if (action.value !== "save") return { ...identity(c), name: c.name, enabled: action.value === "enable" };
  return { ...identity(c), ...form.value, name: form.value.name.trim(), ...(yaml.value.trim() && { kubeconfig: yaml.value }) };
}
async function submit(test = false, item = target.value) {
  if (!allowed("view") || pending.value || loading.value || notice.value || (test && !allowed("test"))) return;
  if (action.value && (disabled.value || issue.value || (!test && form.value && !form.value.name.trim()))) return;
  const path = test ? "/clusters/test" : action.value === "delete" ? "/clusters/delete" : "/clusters";
  const body = test ? testPayload(item) : changes();
  operation = new AbortController();
  const { signal } = operation;
  pending.value = test ? "test" : "save";
  error.value = saved.value = testError.value = "";
  testing.value = test ? item?.id : "";
  result.value = null;
  try {
    const reply = await props.request(path, body, signal);
    if (signal.aborted) return;
    if (test) {
      const { connected, serverVersion, checkedAt, message } = reply;
      const check = { connected, serverVersion, checkedAt, message };
      if (form.value) result.value = check;
      else catalog.value = { ...catalog.value, clusters: catalog.value.clusters.map(c => c.id === item.id ? { ...c, ...check } : c) };
      return;
    }
    saved.value = "已更新集群配置";
    close();
    await reload();
    emit("refresh");
  } catch (cause) {
    if (signal.aborted) return;
    if (!action.value) testError.value = cause.message || "检测失败，请重新加载。";
    else {
      error.value = cause.message || "操作失败，请检查配置。";
      conflict.value = !test && (!cause.status || cause.status >= 500);
      if (conflict.value) error.value += " 请关闭并刷新列表，核对保存结果。";
    }
  } finally {
    if (!signal.aborted) pending.value = testing.value = "";
  }
}
watch(() => allowed("view"), visible => {
  if (visible) reload();
  else { reader?.abort(); close(); catalog.value = null; }
}, { immediate: true });
watch(() => [allowed(permission.value), allowed("test")], ([canAct, canTest]) => {
  if ((action.value && !canAct) || (!canTest && pending.value === "test")) close();
});
onBeforeUnmount(() => { reader?.abort(); close(); });
</script>

<template>
  <section v-if="allowed('view')" class="clusters">
    <div class="toolbar">
      <label><Search /><input type="search" v-model="query" aria-label="搜索集群" placeholder="搜索集群、上下文或命名空间" /></label>
      <select v-model="state" aria-label="连接状态">
        <option value="">全部连接状态</option><option>已连接</option><option>连接失败</option><option>未检测</option>
      </select>
      <small>共 {{ rows.length }} 个集群</small>
      <button v-if="allowed('create')" class="primary" :disabled="!catalog || !!notice || !!pending || loading" @click="open('save')">
        <Plus />新增集群</button>
    </div>
    <p v-if="notice" role="alert">{{ notice }} <button @click="reload">重新加载</button></p>
    <p v-else-if="testError" role="alert">{{ testError }}</p>
    <p v-else-if="loading && !catalog" role="status">正在读取集群…</p>
    <p v-else-if="saved" role="status">{{ saved }}</p>
    <template v-if="catalog">
      <table v-if="rows.length" aria-label="集群管理">
        <thead><tr><th>集群名称</th><th>上下文 / 命名空间</th><th>状态</th><th>连接状态 / Kubernetes 版本</th><th>最近检测</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="c in rows" :key="c.id">
            <td><strong>{{ c.name }}</strong><small v-if="c.builtin">{{ c.name === "Server 所在集群" ? "内置" : "Server 所在集群" }}</small></td>
            <td>{{ c.context || "—" }}<small>{{ c.namespace || "—" }}</small></td>
            <td><span class="badge" :class="{green: c.enabled}">{{ c.enabled ? "已启用" : "已停用" }}</span></td>
            <td><span class="badge" :class="{green: c.connected === true, red: c.connected === false}">{{ connection(c) }}</span>
              <small v-if="c.serverVersion">{{ c.serverVersion }}</small>
              <small v-if="c.message && c.connected != null" :class="{reason:c.connected === false}">{{ c.message }}</small></td>
            <td>{{ time(c.checkedAt) }}</td>
            <td>
              <fieldset class="actions" :disabled="!!pending || loading || !!notice">
                <button v-if="allowed('edit') && !c.builtin" @click="open('save',c)">编辑</button>
                <button v-if="allowed('test')" @click="submit(true,c)">{{ !action && testing === c.id ? "正在检测…" : "测试连接" }}</button>
                <button v-if="allowed('edit')" @click="open(c.enabled ? 'disable' : 'enable',c)">{{ c.enabled ? '停用' : '启用' }}</button>
                <button v-if="allowed('delete') && !c.builtin" class="remove" @click="open('delete',c)">删除</button>
              </fieldset>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty"><Inbox />{{ catalog.clusters.length ? "没有匹配的集群" : "暂无集群" }}
        <button v-if="catalog.clusters.length" class="text" @click="query = state = ''">清除筛选</button>
      </div>
    </template>

    <dialog ref="dialog" :class="{ compact: !form }" aria-labelledby="cluster-title" @cancel.prevent="!pending && close()">
      <template v-if="action">
        <header><h2 id="cluster-title">{{ title }}</h2><button aria-label="关闭" :disabled="!!pending" @click="close"><X /></button></header>
        <form v-if="form" @submit.prevent="submit()" autocomplete="off">
          <fieldset :disabled="!!pending">
            <label>集群名称<input v-model="form.name" name="name" required maxlength="60" /></label>
            <div class="heading">
              <label for="cluster-yaml">kubeconfig</label>
              <button type="button" class="text" @click="fileInput.click()"><FileUp />导入文件</button>
              <input hidden ref="fileInput" name="file" type="file" @change="importFile" />
            </div>
            <textarea id="cluster-yaml" name="kubeconfig" class="mono" rows="10" :value="yaml" @input="replaceInput($event.target.value)"
                      :required="!target" spellcheck="false" autocapitalize="none"
                      :placeholder="target ? '已保存，留空保留原配置' : '输入或粘贴 kubeconfig YAML'" />
            <small>最多 256 KiB。仅支持内嵌证书或 Token。保存时会验证连接，已保存的凭证不会回显。</small>
            <p v-if="parsing" role="status">正在读取上下文…</p>
            <p v-else-if="parseError" role="alert">{{ parseError }}</p>
            <button v-if="target && (yaml || parseError)" type="button" class="text" @click="replaceInput('')">沿用已保存配置</button>
            <label v-if="contexts.length > 1">集群上下文
              <select name="context" v-model="form.context" required @change="result = null; error = ''">
                <option disabled value="">选择上下文</option>
                <option v-for="name in contexts" :key="name">{{ name }}</option>
              </select>
            </label>
            <p v-else-if="contexts.length === 1" class="single">上下文　{{ form.context }}</p>
            <label v-if="!target" class="check"><input type="checkbox" name="enabled" v-model="form.enabled" />保存后启用</label>
          </fieldset>
          <p v-if="!parsing && issue && !parseError" class="hint">{{ issue }}</p>
          <p v-if="result" :role="result.connected ? 'status' : 'alert'">
            {{ connection(result) }}　{{ result.serverVersion }}　{{ time(result.checkedAt) }}<br v-if="result.message" />{{ result.message }}
          </p>
          <footer>
            <button v-if="allowed('test')" type="button" :disabled="disabled || !!issue" @click="submit(true)">{{ pending === "test" ? "正在检测…" : "测试连接" }}</button>
            <button class="primary" :disabled="disabled || !!issue || !form.name.trim()">{{ pending === 'save' ? '正在保存…' : '保存' }}</button>
          </footer>
        </form>
        <template v-else>
          <h3>{{ target.name }}</h3>
          <p v-if="action === 'disable'">停用后，使用此集群的执行环境不再接受新任务。已受理的任务继续使用原配置。</p>
          <p v-else-if="action === 'enable'">启用后，已绑定的执行环境可以再次使用此集群。</p>
          <p v-else>删除后不可恢复。历史任务使用的版本会保留。</p>
          <KumoImpact :impact="impact" target="environments" :can="can" :busy="!!pending"
                      @navigate="emit('navigate', $event)" />
          <p v-if="issue" role="alert">{{ issue }}</p>
          <footer>
            <button :disabled="!!pending" @click="close">取消</button>
            <button :class="action === 'enable' ? 'primary' : 'danger'" :disabled="disabled || !!issue" @click="submit()">
              确认{{ { enable: "启用", disable: "停用", delete: "删除" }[action] }}</button>
          </footer>
        </template>
        <p v-if="error || notice" role="alert">{{ error || notice }}</p>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.clusters { container: clusters / inline-size; padding: 18px; background: white; border: 1px solid var(--line); border-radius: 10px; overflow-wrap: anywhere; }
.toolbar input { width: 100%; }
table { table-layout: fixed; white-space: normal; font-size: 14px; }
th { background: #eff3f9; }
th, td { padding: 13px clamp(8px,1cqw,16px); }
th:nth-child(3) { width: 11%; }
th:nth-child(4), th:last-child { width: 20%; }
.actions { flex-wrap: wrap; gap: 0 14px; }
.actions .remove, .reason { color: #a52c23; }
.compact { margin: auto; width: min(440px,96%); border-radius: 12px; height: fit-content; max-height: 90%; }
.heading { justify-content: space-between; }
.heading label { margin: 0; }
#cluster-yaml { width: 100%; line-height: 1.6; background: #f7f9fd; }
fieldset > small { display: block; margin-bottom: 16px; }
.single { background: var(--tint); border-radius: 6px; padding: 10px; }
p, ul { margin-block: 12px; }
.hint { color: var(--muted); }
[role=status] { color: var(--blue); }
@container clusters (max-width: 880px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) minmax(0,1fr); align-items: start; gap: 10px; padding: 14px 0; }
  tr + tr { border-top: 1px solid var(--line); }
  td { min-width: 0; border: 0; padding: 0; }
  td:first-child { grid-column: 1; }
  td:nth-child(3) { grid-area: 1/2; justify-self: end; }
  td:nth-child(4) { text-align: right; }
  td:nth-child(5), td:last-child { grid-column: 1/-1; }
  td:nth-child(5) { color: var(--muted); font-size: 13px; }
  td:nth-child(5)::before { content: "最近检测　"; }
}
@container clusters (max-width: 440px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar .primary { margin-left: auto; }
}
</style>
