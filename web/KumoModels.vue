<script setup>
import KumoImpact, { resourceImpact } from "./KumoImpact.vue";
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { Inbox, Plus, Search, X } from "@lucide/vue";

const props = defineProps({ request: Function, can: Function });
const emit = defineEmits(["refresh", "navigate"]);
const allowed = key => props.can("models." + key);
const catalog = shallowRef(null), search = ref(""), status = ref("");
const loading = ref(false), notice = ref(""), saved = ref("");
const dialog = ref(null), action = ref(""), target = shallowRef(null), form = ref(null);
const pending = ref(""), error = ref(""), askTest = ref(false), tested = ref(false), conflict = ref(false);
let reader, operation;
const actions = { activateDefault: "启用并设为默认", pauseDefault: "暂停默认模型", test: "测试连接", default: "设为默认", enable: "启用", disable: "停用", delete: "删除" };
const thinking = { auto: "自动", off: "关闭", low: "开启 · 低", high: "开启 · 高", max: "开启 · 最高" };
const lengths = [
  { field: "contextLength", title: "上下文长度", max: 2000000 },
  { field: "maxOutputTokens", title: "最大输出长度", max: 262144 },
];
const rows = computed(() => (catalog.value?.items || []).filter(m =>
  (!status.value || String(m.enabled) === status.value) &&
  [m.name, m.modelId, m.url].some(s => s?.toLowerCase().includes(search.value.trim().toLowerCase()))));
const title = computed(() => action.value === "save" ? (target.value ? "编辑模型" : "新增模型") : actions[action.value]);
const permission = computed(() => action.value === "save" ? (target.value ? "edit" : "create") :
  ["test","delete"].includes(action.value) ? action.value : "edit");
const disabled = computed(() => !!pending.value || loading.value || !!notice.value || conflict.value || !allowed(permission.value));
const impact = computed(() => resourceImpact(catalog.value, target.value?.id));
const isDefault = item => item.id === catalog.value?.defaultModel;
const needsKey = computed(() => !target.value?.hasKey || target.value.url !== form.value.url.trim());
const issue = computed(() => {
  const m = target.value;
  if (m && catalog.value.items.find(item => item.id === m.id)?.version !== m.version) return "模型版本已变化，请关闭后重新打开。";
  if ((action.value === "activateDefault" && catalog.value.defaultModel) ||
      (action.value === "pauseDefault" && !isDefault(m))) return "默认模型已变化，请刷新列表后确认。";
  if (["delete","disable"].includes(action.value) && isDefault(m)) return "请先设置其他默认模型。";
  if (action.value === "delete") return impact.value.blocker;
  if (action.value !== "save") return "";
  const f = form.value;
  if (!f.name.trim() || !f.url.trim() || !f.modelId.trim()) return "请填写模型名称、服务地址和模型 ID。";
  let url;
  try { url = new URL(f.url.trim()); } catch { return "服务地址无效。"; }
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password || /[\s$?#\\]/.test(f.url.trim()) ||
      (url.protocol === "http:" && !(url.hostname === "127.0.0.1" && url.port)))
    return "请填写 HTTPS 服务地址，不要包含凭证、查询参数或片段。";
  if (!/^[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}$/.test(f.modelId.trim())) return "模型 ID 格式无效。";
  if (needsKey.value && !f.apiKey.trim()) return m?.hasKey ? "更换服务地址后请重新填写 API Key。" : "请填写 API Key。";
  if (f.apiKey && !/^[!-~]{1,4096}$/.test(f.apiKey)) return "请检查 API Key 中的空格和非英文字符。";
  for (const { field, title, max } of lengths) {
    if (f[field] !== "" && (!Number.isInteger(f[field]) || f[field] < 1 || f[field] > max)) return title + "应为 1 至 " + max + " 的整数。";
  }
  return "";
});

async function reload() {
  if (!allowed("view") || pending.value) return;
  reader?.abort();
  reader = new AbortController();
  const { signal } = reader;
  loading.value = true;
  try {
    const result = await props.request("/models", null, signal);
    if (signal.aborted) return;
    catalog.value = result;
    notice.value = "";
  } catch (cause) {
    if (!signal.aborted) notice.value = cause.message || "无法读取模型服务。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
defineExpose({ reload });
function close() {
  operation?.abort();
  if (dialog.value?.open) dialog.value.close();
  if (form.value) form.value.apiKey = "";
  action.value = pending.value = error.value = "";
  askTest.value = tested.value = conflict.value = false;
  target.value = form.value = null;
}
function open(next, item = null) {
  saved.value = "";
  action.value = next;
  target.value = item;
  if (next === "save") {
    form.value = {
      name: item?.name || "", url: item?.url || "", modelId: item?.modelId || "", apiKey: "",
      thinking: item?.thinking || "auto", contextLength: item?.contextLength || "", maxOutputTokens: item?.maxOutputTokens || "",
      supportsToolCall: item?.supportsToolCall ?? true, enabled: item?.enabled ?? !!catalog.value.defaultModel,
    };
  }
  nextTick(() => { if (action.value) dialog.value?.showModal(); });
}
function payload() {
  const ref = { id: target.value?.id || "", version: target.value?.version || 0 };
  if (action.value === "test") return ref;
  if (action.value !== "save") return { ...ref, action: action.value };
  const f = form.value;
  return { ...ref, action: "save", name: f.name.trim(), url: f.url.trim(), modelId: f.modelId.trim(),
    apiKey: f.apiKey, thinking: f.thinking, contextLength: f.contextLength || 0, maxOutputTokens: f.maxOutputTokens || 0,
    supportsToolCall: f.supportsToolCall, enabled: f.enabled };
}
async function submit(test = false) {
  if (!action.value || !allowed("view") || disabled.value || issue.value ||
      (test && (!allowed("test") || (!askTest.value && action.value !== "test")))) return;
  const body = payload();
  operation = new AbortController();
  const { signal } = operation;
  pending.value = test ? "test" : "save";
  error.value = "";
  tested.value = false;
  try {
    const response = await props.request(test ? "/models/test" : "/models", body, signal);
    if (signal.aborted) return;
    if (test) {
      if (!response?.ok) throw new Error(response?.message || "模型连接测试未通过。");
      tested.value = true;
      return;
    }
    saved.value = action.value === "save" && !target.value && !catalog.value.defaultModel
      ? "模型已保存，尚未启用。请测试连接后确认是否设为默认。" : "已更新模型服务";
    close();
    await reload();
    emit("refresh");
  } catch (cause) {
    if (signal.aborted) return;
    const message = cause.message || "操作失败，请重新核对配置。";
    error.value = body.apiKey ? message.replaceAll(body.apiKey, "••••••") : message;
    conflict.value = !test && (!cause.status || cause.status >= 500);
    if (conflict.value) error.value += " 请关闭并刷新列表，核对保存结果。";
  } finally {
    if (!signal.aborted) {
      pending.value = "";
      askTest.value = false;
    }
  }
}
watch(form, () => { tested.value = askTest.value = false; if (!conflict.value) error.value = ""; }, { deep: true });
watch(() => allowed("view"), visible => {
  if (visible) reload();
  else { reader?.abort(); close(); catalog.value = null; }
}, { immediate: true });
watch(() => [allowed(permission.value), allowed("test")], ([canAct, canTest]) => {
  if (action.value && (!canAct || (!canTest && pending.value === "test"))) close();
  if (!canTest) askTest.value = false;
});
onBeforeUnmount(() => { reader?.abort(); close(); });
</script>

<template>
  <section v-if="allowed('view')" class="models">
    <div class="toolbar">
      <label><Search /><input v-model="search" type="search" aria-label="搜索模型" placeholder="搜索名称、模型 ID 或地址" /></label>
      <select v-model="status" aria-label="启用状态">
        <option value="">全部状态</option><option value="true">已启用</option><option value="false">已停用</option>
      </select>
      <small>共 {{ rows.length }} 个模型</small>
      <button v-if="allowed('create')" class="primary" :disabled="!catalog || !!notice || loading" @click="open('save')"><Plus />新增模型</button>
    </div>
    <p v-if="notice" role="alert">{{ notice }} <button @click="reload">重新加载</button></p>
    <p v-else-if="loading && !catalog" role="status">正在读取模型服务…</p>
    <p v-else-if="saved" role="status">{{ saved }}</p>
    <template v-if="catalog">
      <table v-if="rows.length" aria-label="模型服务">
        <thead><tr><th>模型名称 / 服务地址</th><th>模型 ID</th><th>模型能力</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="m in rows" :key="m.id">
            <td><strong>{{ m.name }}</strong> <span v-if="isDefault(m)" class="badge blue">默认</span>
              <small :title="m.url">{{ m.url }}</small></td>
            <td class="mono">{{ m.modelId }}</td>
            <td>思考 {{ thinking[m.thinking] }}<small>工具调用{{ m.supportsToolCall ? '已开启' : '已关闭' }}</small></td>
            <td><span class="badge" :class="{green:m.enabled}">{{ m.enabled ? "已启用" : "已停用" }}</span></td>
            <td><div class="actions">
              <button v-if="allowed('edit')" @click="open('save',m)">编辑</button>
              <button v-if="allowed('test')" @click="open('test',m)">测试连接</button>
              <template v-if="allowed('edit')">
                <button v-if="isDefault(m) && m.enabled" class="remove" @click="open('pauseDefault',m)">暂停默认模型</button>
                <button v-else-if="!catalog.defaultModel && !m.enabled" @click="open('activateDefault',m)">启用并设为默认</button>
                <template v-else>
                  <button v-if="m.enabled" @click="open('default',m)">设为默认</button>
                  <button @click="open(m.enabled ? 'disable' : 'enable',m)">{{ m.enabled ? '停用' : '启用' }}</button>
                </template>
              </template>
              <button v-if="!isDefault(m) && allowed('delete')" class="remove" @click="open('delete',m)">删除</button>
            </div></td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty"><Inbox />{{ catalog.items.length ? "没有匹配的模型" : "未配置模型服务" }}
        <button v-if="catalog.items.length" class="text" @click="search = status = ''">清除筛选</button></div>
    </template>

    <dialog ref="dialog" :class="{ compact: action !== 'save' }" aria-labelledby="model-title" @cancel.prevent="!pending && close()">
      <template v-if="action">
        <header><h2 id="model-title">{{ title }}</h2><button aria-label="关闭" :disabled="!!pending" @click="close"><X /></button></header>
        <form v-if="form" @submit.prevent="!askTest && submit()" autocomplete="off">
          <fieldset :disabled="!!pending">
            <label>模型名称<input name="name" v-model="form.name" required maxlength="60" /></label>
            <label>服务地址<input name="url" type="url" v-model="form.url" @input="form.apiKey = ''" required maxlength="2048" placeholder="HTTPS 基础地址或 /chat/completions 地址" /></label>
            <label>模型 ID<input name="modelId" v-model="form.modelId" required maxlength="128" /></label>
            <label>API Key<input name="apiKey" type="password" autocomplete="new-password" v-model="form.apiKey" maxlength="4096"
                  :required="needsKey" :placeholder="needsKey ? '填写 API Key' : '已配置，留空保留原密钥'" /></label>
            <p v-if="target?.hasKey && form.apiKey" class="cost">保存后旧密钥失效，已排队的任务将无法再用旧密钥执行。</p>
            <label>思考模式与强度<select name="thinking" v-model="form.thinking">
              <option v-for="(label, value) in thinking" :key="value" :value="value">{{ label }}</option>
            </select></label>
            <div class="limits">
              <label v-for="l in lengths" :key="l.field">{{ l.title }}
                <input :name="l.field" type="number" min="1" :max="l.max" v-model.number="form[l.field]" placeholder="自动" />
                <small>留空自动，最多 {{ l.max.toLocaleString() }} Token</small>
              </label>
            </div>
            <label class="check"><input type="checkbox" name="supportsToolCall" v-model="form.supportsToolCall" />支持工具调用</label>
            <p v-if="!target && !catalog.defaultModel">首次保存不会切换模型。保存后可测试连接，再由有编辑权限的管理员启用并设为默认。</p>
            <label v-else-if="!target" class="check"><input type="checkbox" name="enabled" v-model="form.enabled" />保存后启用</label>
          </fieldset>
          <p v-if="issue" class="hint">{{ issue }}</p>
          <footer v-if="!askTest">
            <button v-if="allowed('test')" type="button" :disabled="disabled || !!issue" @click="askTest = true; tested = false; error = ''">测试连接</button>
            <button class="primary" :disabled="disabled || !!issue">{{ pending === "save" ? "正在保存…" : "保存" }}</button>
          </footer>
        </form>
        <template v-else>
          <h3>{{ target.name }}</h3>
          <p class="mono">{{ target.modelId }}</p>
          <template v-if="['default','activateDefault'].includes(action) || (action === 'enable' && isDefault(target))">
            <p>跟随平台默认的 Agent 将在后续任务中使用此模型。已受理任务不受影响。</p>
            <p v-if="catalog.defaultAgents?.length">受影响的 Agent　{{ catalog.defaultAgents.join('、') }}</p>
          </template>
          <p v-if="action === 'pauseDefault'">跟随平台默认或指定此模型的 Agent 将无法接收新任务。已受理任务不受影响。重新启用可恢复服务。切换默认模型只会恢复跟随默认的 Agent。</p>
          <p v-if="action === 'disable'">停用后，使用该模型的 Agent 无法发起新任务。已受理任务继续使用原配置。</p>
          <p v-if="action === 'enable'">启用后，已有配置可以再次使用此模型。</p>
          <p v-if="action === 'delete'">删除后不可恢复。历史任务使用的版本会保留。</p>
          <KumoImpact v-if="['disable','delete','pauseDefault'].includes(action)" :impact="impact" target="agents"
                      :can="can" :busy="!!pending" @navigate="emit('navigate', $event)" />
          <p v-if="issue" role="alert">{{ issue }}</p>
        </template>
        <p v-if="error || notice" role="alert">{{ error || notice }}</p>
        <p v-if="tested" role="status">连接测试通过</p>
        <template v-if="action === 'test' || askTest">
          <p class="cost">测试会向模型发送一次简短请求，可能产生费用。</p>
          <footer>
            <button :disabled="!!pending" @click="askTest ? askTest = false : close()">{{ tested ? "完成" : "取消" }}</button>
            <button v-if="!tested && allowed('test')" class="primary" :disabled="disabled || !!issue" @click="submit(true)">
              {{ pending ? "正在测试…" : "确认测试" }}</button>
          </footer>
        </template>
        <footer v-else-if="!form">
          <button :disabled="!!pending" @click="close">取消</button>
          <button :class="['delete','disable','pauseDefault'].includes(action) ? 'danger' : 'primary'"
                  :disabled="disabled || !!issue" @click="submit()">确认{{ title }}</button>
        </footer>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.models { container: models / inline-size; padding: 18px; background: white; border: 1px solid var(--line); border-radius: 10px; overflow-wrap: anywhere; }
.toolbar input { width: 100%; }
table { table-layout: fixed; font-size: 14px; white-space: normal; }
th { background: #eff3f9; }
td, th { padding: 13px clamp(8px,1cqw,16px); }
th:first-child { width: 25%; }
th:nth-child(4) { width: 12%; }
th:last-child { width: 24%; }
td:first-child small { text-overflow: ellipsis; overflow: hidden; white-space: nowrap; }
.actions { flex-wrap: wrap; gap: 0 14px; }
.actions .remove { color: #a52c23; }
.compact { margin: auto; width: min(440px,96%); border-radius: 12px; height: fit-content; max-height: 90%; }
.limits { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 10px; }
.hint { color: var(--muted); }
p, ul { margin-block: 12px; }
.cost { border-radius: 6px; padding: 12px; color: #87500e; background: #fff6df; }
[role=status] { color: #10734c; }
@container models (max-width: 820px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; }
  tr { display: grid; grid-template-columns: minmax(0,1fr) auto; align-items: start; gap: 10px; padding: 14px 0; }
  tr + tr { border-top: 1px solid var(--line); }
  td { min-width: 0; border: 0; padding: 0; }
  td:first-child { grid-column: 1; }
  td:nth-child(4) { grid-area: 1/2; justify-self: end; }
  td:last-child { grid-column: 1/-1; }
}
@container models (max-width: 440px) {
  .toolbar label { flex-basis: 100%; }
  .toolbar .primary { margin-left: auto; }
  .limits { grid-template-columns: 100%; gap: 0; }
}
</style>
